package dev.comfyfluffy.caustica.rt.pipeline;

import com.mojang.blaze3d.vulkan.VulkanCommandEncoder;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtDebugLabels;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import dev.comfyfluffy.caustica.rt.accel.RtImage;
import dev.comfyfluffy.caustica.rt.gen.RainPushData;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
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
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.LongBuffer;

import static dev.comfyfluffy.caustica.rt.RtContext.check;

/**
 * Post-reconstruction rain streaks, splash rings, and snow particles.
 *
 * <p>The pass runs at display resolution after DLSS-RR and before bloom/exposure. It samples the
 * denoised scene with normalized display UVs, remaps the same UV to the render-resolution depth and
 * normal guides, and writes {@code scene + pre-exposed precipitation radiance}. Rain and snow never
 * enter the TLAS: streak positions, flakes, and splash rings are procedural functions of world
 * position and frame time.
 *
 * <p>The output is a single-buffered display-sized RGBA16F storage image. The caller must bind this
 * frame's images and record the dispatch before reading {@link #outputImage()} downstream. The
 * descriptor set is cached by view and sky-LUT mode; {@link #invalidateImageBindings()} must be
 * called after any bound image is recreated because Vulkan may recycle the same handle for a new
 * resource at the same extent.
 */
public final class RtRainPipeline {
    private static final String SHADER = "/caustica/shaders/pipelines/rain/main.comp.spv";
    private static final int SET = 0;
    private static final int OUTPUT_BINDING = 0;
    private static final int SCENE_BINDING = 1;
    private static final int DEPTH_BINDING = 2;
    private static final int NORMAL_BINDING = 3;
    private static final int SKY_VIEW_BINDING = 4;
    private static final int TRANSMITTANCE_BINDING = 5;
    private static final int BINDING_COUNT = 6;
    private static final int GROUP_SIZE = 8;
    /** Matches {@code RAIN_FLAG_SKY_LUT} in shaders/pipelines/rain/main.comp.slang. */
    private static final int FLAG_SKY_LUT = 1 << 31;
    /** Matches {@code RAIN_FLAG_TRANSMITTANCE_LUT} in shaders/pipelines/rain/main.comp.slang. */
    private static final int FLAG_TRANSMITTANCE_LUT = 1 << 30;

    private final RtContext ctx;
    private final long descriptorSetLayout;
    private final long descriptorPool;
    private final long descriptorSet;
    private final long pipelineLayout;
    private final long pipeline;
    private final long sampler;

    private RtImage output;
    private long boundOutputView;
    private long boundSceneView;
    private long boundDepthView;
    private long boundNormalView;
    private long boundSkyView;
    private long boundTransmittanceView;
    private long boundSampler;
    private long heightmapAddress;
    private boolean boundSkyLut;
    private boolean boundTransmittanceLut;
    private boolean destroyed;

    private RtRainPipeline(RtContext ctx, long descriptorSetLayout, long descriptorPool,
                           long descriptorSet, long pipelineLayout, long pipeline, long sampler) {
        this.ctx = ctx;
        this.descriptorSetLayout = descriptorSetLayout;
        this.descriptorPool = descriptorPool;
        this.descriptorSet = descriptorSet;
        this.pipelineLayout = pipelineLayout;
        this.pipeline = pipeline;
        this.sampler = sampler;
    }

    public static RtRainPipeline create(RtContext ctx) {
        VkDevice vk = ctx.vk();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorSetLayoutBinding.Buffer bindings =
                    VkDescriptorSetLayoutBinding.calloc(BINDING_COUNT, stack);
            bindings.get(OUTPUT_BINDING).binding(OUTPUT_BINDING)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(1)
                    .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            for (int binding = SCENE_BINDING; binding < BINDING_COUNT; binding++) {
                bindings.get(binding).binding(binding)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                        .descriptorCount(1)
                        .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            }
            LongBuffer handle = stack.mallocLong(1);
            VkDescriptorSetLayoutCreateInfo layoutInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType$Default().pBindings(bindings);
            check(VK10.vkCreateDescriptorSetLayout(vk, layoutInfo, null, handle),
                    "vkCreateDescriptorSetLayout(rt rain)");
            long descriptorSetLayout = handle.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_SET_LAYOUT,
                    descriptorSetLayout, "rain descriptor set layout");

            VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(2, stack);
            poolSizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1);
            poolSizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(BINDING_COUNT - SCENE_BINDING);
            VkDescriptorPoolCreateInfo poolInfo = VkDescriptorPoolCreateInfo.calloc(stack)
                    .sType$Default().maxSets(1).pPoolSizes(poolSizes);
            check(VK10.vkCreateDescriptorPool(vk, poolInfo, null, handle),
                    "vkCreateDescriptorPool(rt rain)");
            long descriptorPool = handle.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_POOL,
                    descriptorPool, "rain descriptor pool");

            VkDescriptorSetAllocateInfo allocateInfo = VkDescriptorSetAllocateInfo.calloc(stack)
                    .sType$Default().descriptorPool(descriptorPool)
                    .pSetLayouts(stack.longs(descriptorSetLayout));
            LongBuffer setHandle = stack.mallocLong(1);
            check(VK10.vkAllocateDescriptorSets(vk, allocateInfo, setHandle),
                    "vkAllocateDescriptorSets(rt rain)");
            long descriptorSet = setHandle.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_SET,
                    descriptorSet, "rain descriptor set");

            VkPushConstantRange.Buffer pushRange = VkPushConstantRange.calloc(1, stack);
            pushRange.get(0).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
                    .offset(0).size(RainPushData.BYTE_SIZE);
            VkPipelineLayoutCreateInfo pipelineLayoutInfo = VkPipelineLayoutCreateInfo.calloc(stack)
                    .sType$Default().pSetLayouts(stack.longs(descriptorSetLayout))
                    .pPushConstantRanges(pushRange);
            check(VK10.vkCreatePipelineLayout(vk, pipelineLayoutInfo, null, handle),
                    "vkCreatePipelineLayout(rt rain)");
            long pipelineLayout = handle.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_PIPELINE_LAYOUT,
                    pipelineLayout, "rain pipeline layout");

            long module = loadModule(vk, stack);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_SHADER_MODULE, module, "rain shader module");
            VkPipelineShaderStageCreateInfo stage = VkPipelineShaderStageCreateInfo.calloc(stack)
                    .sType$Default().stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
                    .module(module).pName(stack.UTF8("main"));
            VkComputePipelineCreateInfo.Buffer pipelineInfo =
                    VkComputePipelineCreateInfo.calloc(1, stack);
            pipelineInfo.get(0).sType$Default().stage(stage).layout(pipelineLayout);
            LongBuffer pipelineHandle = stack.mallocLong(1);
            check(VK10.vkCreateComputePipelines(vk, VK10.VK_NULL_HANDLE,
                    pipelineInfo, null, pipelineHandle), "vkCreateComputePipelines(rt rain)");
            VK10.vkDestroyShaderModule(vk, module, null);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_PIPELINE,
                    pipelineHandle.get(0), "rain compute pipeline");

            VkSamplerCreateInfo samplerInfo = VkSamplerCreateInfo.calloc(stack).sType$Default()
                    .magFilter(VK10.VK_FILTER_LINEAR)
                    .minFilter(VK10.VK_FILTER_LINEAR)
                    .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
                    .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .minLod(0.0f)
                    .maxLod(0.0f);
            check(VK10.vkCreateSampler(vk, samplerInfo, null, handle),
                    "vkCreateSampler(rt rain)");
            long sampler = handle.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_SAMPLER, sampler, "rain linear sampler");

            return new RtRainPipeline(ctx, descriptorSetLayout, descriptorPool, descriptorSet,
                    pipelineLayout, pipelineHandle.get(0), sampler);
        }
    }

    /**
     * Reallocates the display-resolution output when its extent changes. This submits its own image
     * initialization work, so call it outside an active render pass and before recording this frame.
     * Replacing the output invalidates the cached descriptor bindings, even if the new allocation
     * happens to reuse the old handles.
     */
    public void ensureResources(RtContext context, int displayWidth, int displayHeight) {
        if (context != ctx) {
            throw new IllegalArgumentException("RtRainPipeline belongs to a different RtContext");
        }
        if (displayWidth <= 0 || displayHeight <= 0) {
            throw new IllegalArgumentException("rain output extent must be positive: "
                    + displayWidth + "x" + displayHeight);
        }
        if (output != null && output.width == displayWidth && output.height == displayHeight) {
            return;
        }
        if (output != null) {
            // The rain image is read by the display/bloom stages of an already submitted frame.
            // A resize is rare, so drain that use before replacing the single-buffered output.
            context.waitIdle();
            output.destroy();
            output = null;
            invalidateImageBindings();
        }
        output = ctx.createStorageImage(displayWidth, displayHeight,
                VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                "rain output " + displayWidth + "x" + displayHeight);
    }

    /**
     * Bind the post-RR scene, render-resolution depth/normal guides, and a shared sampler. The scene
     * image also serves as the fallback for unbound LUTs, so the pass does not require them.
     *
     * <p>Binding is idempotent for an unchanged image set. A real change first drains the device
     * because this single descriptor set may still be referenced by an in-flight frame; callers must
     * invalidate the cache after recreating any bound image, since handle equality alone cannot
     * distinguish a new resource from a recycled one.
     */
    public void setImages(long sceneView, long depthView, long normalView, long sampler) {
        setImages(sceneView, depthView, normalView, sampler, 0L, 0L);
    }

    /**
     * Bind an optional sky-view LUT. Passing zero selects the scene-image fallback used by the four
     * argument overload. All sampled images must be in {@code VK_IMAGE_LAYOUT_GENERAL}.
     */
    public void setImages(long sceneView, long depthView, long normalView, long sampler,
                          long skyView) {
        setImages(sceneView, depthView, normalView, sampler, skyView, 0L);
    }

    /**
     * Bind optional sky-view and transmittance LUTs. Passing zero for either selects the
     * scene-image fallback and clears that LUT's flag in the dispatch push constants.
     */
    public void setImages(long sceneView, long depthView, long normalView, long sampler,
                          long skyView, long transmittanceView) {
        if (output == null) {
            throw new IllegalStateException("ensureResources must allocate the rain output first");
        }
        long skyBindingView = skyView != 0L ? skyView : sceneView;
        long transmittanceBindingView = transmittanceView != 0L ? transmittanceView : sceneView;
        boolean skyLut = skyView != 0L;
        boolean transmittanceLut = transmittanceView != 0L;
        if (boundOutputView == output.view
                && boundSceneView == sceneView
                && boundDepthView == depthView
                && boundNormalView == normalView
                && boundSkyView == skyBindingView
                && boundTransmittanceView == transmittanceBindingView
                && boundSampler == sampler
                && boundSkyLut == skyLut
                && boundTransmittanceLut == transmittanceLut) {
            return;
        }
        // The descriptor set is single-buffered and is rewritten from the render thread while
        // previously submitted frames may still be executing. Drain before mutating it.
        ctx.waitIdle();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorImageInfo.Buffer images =
                    VkDescriptorImageInfo.calloc(BINDING_COUNT, stack);
            VkWriteDescriptorSet.Buffer writes =
                    VkWriteDescriptorSet.calloc(BINDING_COUNT, stack);

            images.get(OUTPUT_BINDING).imageView(output.view)
                    .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            writes.get(OUTPUT_BINDING).sType$Default().dstSet(descriptorSet)
                    .dstBinding(OUTPUT_BINDING).descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .pImageInfo(VkDescriptorImageInfo.create(images.address(OUTPUT_BINDING), 1));

            long[] views = {sceneView, depthView, normalView, skyBindingView,
                    transmittanceBindingView};
            int[] bindings = {SCENE_BINDING, DEPTH_BINDING, NORMAL_BINDING, SKY_VIEW_BINDING,
                    TRANSMITTANCE_BINDING};
            for (int index = 0; index < views.length; index++) {
                int binding = bindings[index];
                images.get(binding).imageView(views[index]).sampler(sampler)
                        .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                writes.get(binding).sType$Default().dstSet(descriptorSet)
                        .dstBinding(binding).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                        .pImageInfo(VkDescriptorImageInfo.create(images.address(binding), 1));
            }
            VK10.vkUpdateDescriptorSets(ctx.vk(), writes, null);
        }
        boundOutputView = output.view;
        boundSceneView = sceneView;
        boundDepthView = depthView;
        boundNormalView = normalView;
        boundSkyView = skyBindingView;
        boundTransmittanceView = transmittanceBindingView;
        boundSampler = sampler;
        boundSkyLut = skyLut;
        boundTransmittanceLut = transmittanceLut;
    }

    /** Bind the current frame's column-height table by its device address. */
    public void setHeightmap(RtBuffer heightmap) {
        heightmapAddress = heightmap != null ? heightmap.deviceAddress : 0L;
    }

    /**
     * Record the rain composite. The caller supplies the already-filled world/dynamic-light addresses
     * and the light-grid addresses produced by the world pass.
     */
    public void dispatch(VkCommandBuffer cmd, long worldPushAddr, long dynamicLightAddr,
                         long lightBufAddr, long lightGridCellAddr, long lightGridSpanAddr,
                         long lightLocalAliasAddr,
                         int renderWidth, int renderHeight, int displayWidth, int displayHeight,
                         int flags, int frameIndex) {
        dispatch(cmd, new RainPushData(worldPushAddr, dynamicLightAddr, lightBufAddr,
                lightGridCellAddr, lightGridSpanAddr, lightLocalAliasAddr, heightmapAddress,
                renderWidth, renderHeight,
                displayWidth, displayHeight, flags, frameIndex));
    }

    /**
     * Record the rain composite from a prebuilt push record. Bit 31 of {@code flags} is owned by this
     * pass and is set exactly when a real sky-view LUT was bound; bit 30 is set exactly when a real
     * transmittance LUT was bound.
     */
    public void dispatch(VkCommandBuffer cmd, RainPushData push) {
        if (output == null) {
            throw new IllegalStateException("ensureResources must allocate the rain output first");
        }
        if (boundOutputView == 0L || boundSceneView == 0L) {
            throw new IllegalStateException("setImages must bind the rain inputs first");
        }
        if (heightmapAddress == 0L) {
            throw new IllegalStateException("setHeightmap must bind the rain heightmap first");
        }
        if (push.displayWidth() != output.width || push.displayHeight() != output.height) {
            throw new IllegalStateException("rain push extent " + push.displayWidth() + "x"
                    + push.displayHeight() + " does not match output " + output.width + "x"
                    + output.height);
        }
        if (push.renderWidth() <= 0 || push.renderHeight() <= 0) {
            throw new IllegalArgumentException("render extent must be positive: "
                    + push.renderWidth() + "x" + push.renderHeight());
        }
        int flags = boundSkyLut ? push.flags() | FLAG_SKY_LUT : push.flags() & ~FLAG_SKY_LUT;
        flags = boundTransmittanceLut ? flags | FLAG_TRANSMITTANCE_LUT
                : flags & ~FLAG_TRANSMITTANCE_LUT;
        RainPushData effective = new RainPushData(push.worldPushAddr(), push.dynamicLightAddr(),
                push.lightBufAddr(), push.lightGridCellAddr(), push.lightGridSpanAddr(),
                push.lightLocalAliasAddr(),
                push.heightmapAddr(), push.renderWidth(), push.renderHeight(),
                push.displayWidth(), push.displayHeight(), flags, push.frameIndex());
        try (MemoryStack stack = MemoryStack.stackPush();
             RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "rain composite")) {
            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
            VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE,
                    pipelineLayout, 0, stack.longs(descriptorSet), null);
            ByteBuffer pushBytes = stack.malloc(RainPushData.BYTE_SIZE);
            effective.write(pushBytes);
            VK10.vkCmdPushConstants(cmd, pipelineLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT,
                    0, pushBytes);
            VK10.vkCmdDispatch(cmd, (output.width + GROUP_SIZE - 1) / GROUP_SIZE,
                    (output.height + GROUP_SIZE - 1) / GROUP_SIZE, 1);
            VulkanCommandEncoder.memoryBarrier(cmd, stack);
        }
    }

    /** Display-resolution RGBA16F result, or {@code null} before {@link #ensureResources}. */
    public RtImage outputImage() {
        return output;
    }

    /** Sampler created for the combined image sampler bindings. */
    public long sampler() {
        return sampler;
    }

    public void destroy() {
        if (destroyed) {
            return;
        }
        VkDevice vk = ctx.vk();
        VK10.vkDestroyPipeline(vk, pipeline, null);
        VK10.vkDestroyPipelineLayout(vk, pipelineLayout, null);
        VK10.vkDestroyDescriptorPool(vk, descriptorPool, null);
        VK10.vkDestroyDescriptorSetLayout(vk, descriptorSetLayout, null);
        VK10.vkDestroySampler(vk, sampler, null);
        if (output != null) {
            output.destroy();
            output = null;
        }
        invalidateImageBindings();
        heightmapAddress = 0L;
        destroyed = true;
    }

    /**
     * Clear the cached descriptor bindings after the output or any sampled image is recreated.
     * Vulkan handles are not resource generations: a new allocation can receive the same handle at
     * the same extent, so callers must invalidate explicitly rather than relying on equality. The
     * next {@link #setImages} rewrites the descriptor set after draining in-flight work.
     */
    public void invalidateImageBindings() {
        boundOutputView = 0L;
        boundSceneView = 0L;
        boundDepthView = 0L;
        boundNormalView = 0L;
        boundSkyView = 0L;
        boundTransmittanceView = 0L;
        boundSampler = 0L;
        boundSkyLut = false;
        boundTransmittanceLut = false;
    }

    private static long loadModule(VkDevice vk, MemoryStack stack) {
        byte[] bytes;
        try (InputStream input = RtRainPipeline.class.getResourceAsStream(SHADER)) {
            if (input == null) {
                throw new IllegalStateException("missing SPIR-V resource: " + SHADER);
            }
            bytes = input.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException("failed to read SPIR-V resource: " + SHADER, e);
        }
        ByteBuffer code = MemoryUtil.memAlloc(bytes.length).put(bytes);
        code.flip();
        try {
            VkShaderModuleCreateInfo moduleInfo = VkShaderModuleCreateInfo.calloc(stack)
                    .sType$Default().pCode(code);
            LongBuffer module = stack.mallocLong(1);
            check(VK10.vkCreateShaderModule(vk, moduleInfo, null, module),
                    "vkCreateShaderModule(rain)");
            return module.get(0);
        } finally {
            MemoryUtil.memFree(code);
        }
    }
}
