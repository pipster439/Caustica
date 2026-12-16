package dev.comfyfluffy.caustica.rt.pipeline;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.LongBuffer;

import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtDebugLabels;

import static dev.comfyfluffy.caustica.rt.RtContext.check;
import static dev.comfyfluffy.caustica.rt.pipeline.RtBindings.*;

/**
 * Compute pass that composites the vanilla UI overlay (premultiplied sRGB rgba8, sampled) over a
 * display backbuffer in place: decode-blend-reencode in linear BT.2020 nits for PQ HDR images
 * ({@code rgba16f}), or premultiplied sRGB alpha-over for SDR images ({@code rgba8}).
 *
 * <p>Allocates separate descriptor sets for the real HDR frame (slot 0) and up to
 * {@link RtDlssFg#MAX_MULTI_FRAME_COUNT} DLSS-FG generated frames (slots 1..N) so all dispatches
 * can be recorded into the same frame submission without mutating an in-flight descriptor set.
 */
public final class RtHdrCompositePipeline {
    private static final String HDR_SHADER_DIR = "/caustica/shaders/pipelines/hdr_composite/";
    private static final String SDR_SHADER_DIR = "/caustica/shaders/pipelines/sdr_ui_composite/";
    private static final int PUSH_BYTES = Float.BYTES; // float uiNits
    /** Dedicated descriptor slot for compositing the first-person hand into the HDR world before FG hudless capture. */
    public static final int SLOT_HAND = 1 + RtDlssFg.MAX_MULTI_FRAME_COUNT;
    public static final int SLOT_COUNT = SLOT_HAND + 1;

    private final RtContext ctx;
    private final long descriptorSetLayout;
    private final long descriptorPool;
    private final long[] descriptorSets;
    private final long pipelineLayout;
    private final long hdrPipeline;
    private final long sdrPipeline;
    private final long[] boundOutViews = new long[SLOT_COUNT];
    private final long[] boundOverlayViews = new long[SLOT_COUNT];
    private final long[] boundSamplers = new long[SLOT_COUNT];
    private boolean destroyed;

    private RtHdrCompositePipeline(RtContext ctx, long dsl, long pool, long[] sets, long layout,
                                   long hdrPipeline, long sdrPipeline) {
        this.ctx = ctx;
        this.descriptorSetLayout = dsl;
        this.descriptorPool = pool;
        this.descriptorSets = sets;
        this.pipelineLayout = layout;
        this.hdrPipeline = hdrPipeline;
        this.sdrPipeline = sdrPipeline;
    }

    public static RtHdrCompositePipeline create(RtContext ctx) {
        VkDevice vk = ctx.vk();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorSetLayoutBinding.Buffer binds = VkDescriptorSetLayoutBinding.calloc(PRESENT_BINDING_COUNT, stack);
            binds.get(PRESENT_OUTPUT).binding(PRESENT_OUTPUT).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            binds.get(PRESENT_SOURCE).binding(PRESENT_SOURCE).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);

            VkDescriptorSetLayoutCreateInfo dslci = VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(binds);
            LongBuffer p = stack.mallocLong(1);
            check(VK10.vkCreateDescriptorSetLayout(vk, dslci, null, p), "vkCreateDescriptorSetLayout(ui composite)");
            long dsl = p.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_SET_LAYOUT, dsl, "ui composite descriptor set layout");

            VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(2, stack);
            poolSizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(SLOT_COUNT);
            poolSizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(SLOT_COUNT);
            VkDescriptorPoolCreateInfo dpci = VkDescriptorPoolCreateInfo.calloc(stack).sType$Default()
                    .maxSets(SLOT_COUNT).pPoolSizes(poolSizes);
            check(VK10.vkCreateDescriptorPool(vk, dpci, null, p), "vkCreateDescriptorPool(ui composite)");
            long pool = p.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_POOL, pool, "ui composite descriptor pool");

            LongBuffer layouts = stack.mallocLong(SLOT_COUNT);
            for (int i = 0; i < SLOT_COUNT; i++) {
                layouts.put(i, dsl);
            }
            VkDescriptorSetAllocateInfo dsai = VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
                    .descriptorPool(pool).pSetLayouts(layouts);
            LongBuffer pSets = stack.mallocLong(SLOT_COUNT);
            check(VK10.vkAllocateDescriptorSets(vk, dsai, pSets), "vkAllocateDescriptorSets(ui composite)");
            long[] sets = new long[SLOT_COUNT];
            for (int i = 0; i < SLOT_COUNT; i++) {
                sets[i] = pSets.get(i);
                RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_SET, sets[i], "ui composite descriptor set " + i);
            }

            VkPushConstantRange.Buffer pushRange = VkPushConstantRange.calloc(1, stack);
            pushRange.get(0).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(PUSH_BYTES);
            VkPipelineLayoutCreateInfo plci = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                    .pSetLayouts(stack.longs(dsl)).pPushConstantRanges(pushRange);
            check(VK10.vkCreatePipelineLayout(vk, plci, null, p), "vkCreatePipelineLayout(ui composite)");
            long layout = p.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_PIPELINE_LAYOUT, layout, "ui composite pipeline layout");

            long hdrPipeline = createComputePipeline(ctx, vk, stack, layout, HDR_SHADER_DIR, "main.comp.spv",
                    "hdr ui composite");
            long sdrPipeline = createComputePipeline(ctx, vk, stack, layout, SDR_SHADER_DIR, "main.comp.spv",
                    "sdr ui composite");

            return new RtHdrCompositePipeline(ctx, dsl, pool, sets, layout, hdrPipeline, sdrPipeline);
        }
    }

    private static long createComputePipeline(RtContext ctx, VkDevice vk, MemoryStack stack,
                                              long layout, String shaderDir, String spvName, String label) {
        long module = loadModule(vk, stack, shaderDir, spvName);
        RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_SHADER_MODULE, module, label + " shader module");
        VkPipelineShaderStageCreateInfo stage = VkPipelineShaderStageCreateInfo.calloc(stack).sType$Default()
                .stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main"));
        VkComputePipelineCreateInfo.Buffer cpci = VkComputePipelineCreateInfo.calloc(1, stack);
        cpci.get(0).sType$Default().stage(stage).layout(layout);
        LongBuffer pPipeline = stack.mallocLong(1);
        check(VK10.vkCreateComputePipelines(vk, VK10.VK_NULL_HANDLE, cpci, null, pPipeline),
                "vkCreateComputePipelines(" + label + ")");
        RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_PIPELINE, pPipeline.get(0), label + " compute pipeline");
        VK10.vkDestroyShaderModule(vk, module, null);
        return pPipeline.get(0);
    }

    /** Bind slot 0 (real HDR frame): in-place destination (storage) and overlay (combined image sampler). */
    public void setImages(long hdrImageView, long overlayImageView, long sampler) {
        setImages(0, hdrImageView, overlayImageView, sampler);
    }

    /** Bind a specific descriptor slot (0 = real HDR frame, 1..N = DLSS-FG generated frames). */
    public void setImages(int slot, long outImageView, long overlayImageView, long sampler) {
        if (slot < 0 || slot >= SLOT_COUNT) {
            throw new IllegalArgumentException("UI composite slot out of range: " + slot);
        }
        if (boundOutViews[slot] == outImageView
                && boundOverlayViews[slot] == overlayImageView
                && boundSamplers[slot] == sampler) {
            return;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorImageInfo.Buffer outInfo = VkDescriptorImageInfo.calloc(1, stack);
            outInfo.get(0).imageView(outImageView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            VkDescriptorImageInfo.Buffer overlayInfo = VkDescriptorImageInfo.calloc(1, stack);
            overlayInfo.get(0).imageView(overlayImageView).sampler(sampler).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);

            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(PRESENT_BINDING_COUNT, stack);
            writes.get(PRESENT_OUTPUT).sType$Default().dstSet(descriptorSets[slot]).dstBinding(PRESENT_OUTPUT)
                    .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).pImageInfo(outInfo);
            writes.get(PRESENT_SOURCE).sType$Default().dstSet(descriptorSets[slot]).dstBinding(PRESENT_SOURCE)
                    .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(overlayInfo);
            VK10.vkUpdateDescriptorSets(ctx.vk(), writes, null);
        }
        boundOutViews[slot] = outImageView;
        boundOverlayViews[slot] = overlayImageView;
        boundSamplers[slot] = sampler;
    }

    public void dispatch(VkCommandBuffer cmd, int width, int height, float uiNits) {
        dispatch(cmd, 0, width, height, true, uiNits);
    }

    public void dispatch(VkCommandBuffer cmd, int slot, int width, int height, boolean hdr, float uiNits) {
        if (slot < 0 || slot >= SLOT_COUNT) {
            throw new IllegalArgumentException("UI composite slot out of range: " + slot);
        }
        long targetPipeline = hdr ? hdrPipeline : sdrPipeline;
        String label = hdr ? "hdr ui composite" : "sdr ui composite";
        try (MemoryStack stack = MemoryStack.stackPush(); RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, label)) {
            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, targetPipeline);
            VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipelineLayout, 0,
                    stack.longs(descriptorSets[slot]), null);
            if (hdr) {
                ByteBuffer push = stack.malloc(PUSH_BYTES);
                push.putFloat(0, uiNits);
                VK10.vkCmdPushConstants(cmd, pipelineLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, push);
            }
            VK10.vkCmdDispatch(cmd, (width + 15) / 16, (height + 15) / 16, 1);
        }
    }

    public void destroy() {
        if (destroyed) {
            return;
        }
        VkDevice vk = ctx.vk();
        VK10.vkDestroyPipeline(vk, hdrPipeline, null);
        VK10.vkDestroyPipeline(vk, sdrPipeline, null);
        VK10.vkDestroyPipelineLayout(vk, pipelineLayout, null);
        VK10.vkDestroyDescriptorPool(vk, descriptorPool, null);
        VK10.vkDestroyDescriptorSetLayout(vk, descriptorSetLayout, null);
        destroyed = true;
    }

    private static long loadModule(VkDevice vk, MemoryStack stack, String shaderDir, String name) {
        byte[] bytes;
        try (InputStream in = RtHdrCompositePipeline.class.getResourceAsStream(shaderDir + name)) {
            if (in == null) {
                throw new IllegalStateException("missing SPIR-V resource: " + shaderDir + name);
            }
            bytes = in.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException("failed to read SPIR-V resource: " + shaderDir + name, e);
        }
        ByteBuffer code = MemoryUtil.memAlloc(bytes.length).put(bytes);
        code.flip();
        try {
            VkShaderModuleCreateInfo smci = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(code);
            LongBuffer pModule = stack.mallocLong(1);
            check(VK10.vkCreateShaderModule(vk, smci, null, pModule), "vkCreateShaderModule(" + name + ")");
            return pModule.get(0);
        } finally {
            MemoryUtil.memFree(code);
        }
    }
}
