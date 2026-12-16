package dev.comfyfluffy.caustica.rt.pipeline;

import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtDebugLabels;
import dev.comfyfluffy.caustica.rt.accel.RtImage;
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
import java.nio.ByteOrder;
import java.nio.LongBuffer;

import static dev.comfyfluffy.caustica.rt.RtContext.check;

/**
 * Compute pass that lights and composites the rasterized first-person hand into the pre-exposed
 * scene-linear ACEScg HDR image before Bloom and ACES display mapping.
 */
public final class RtHandCompositePipeline {
    private static final String SHADER = "/caustica/shaders/pipelines/hand_composite/main.comp.spv";
    private static final int BINDING_SCENE = 0;
    private static final int BINDING_HAND_COLOR = 1;
    private static final int BINDING_HAND_DEPTH = 2;
    private static final int BINDING_SKY_LUT = 3;
    private static final int BINDING_TRANSMITTANCE_LUT = 4;
    private static final int BINDING_EXPOSURE = 5;
    private static final int BINDING_COUNT = 6;
    private static final int PUSH_BYTES = 112;

    public static final int FLAG_SKY_LUT = 1 << 0;
    public static final int FLAG_TRANSMITTANCE_LUT = 1 << 1;

    private final RtContext ctx;
    private final long descriptorSetLayout;
    private final long descriptorPool;
    private final long descriptorSet;
    private final long pipelineLayout;
    private final long pipeline;

    private long boundSceneView;
    private long boundHandColorView;
    private long boundHandDepthView;
    private long boundSkyView;
    private long boundTransmittanceView;
    private long boundSkySampler;
    private long boundExposureView;
    private boolean destroyed;

    private RtHandCompositePipeline(RtContext ctx, long descriptorSetLayout, long descriptorPool,
                                    long descriptorSet, long pipelineLayout, long pipeline) {
        this.ctx = ctx;
        this.descriptorSetLayout = descriptorSetLayout;
        this.descriptorPool = descriptorPool;
        this.descriptorSet = descriptorSet;
        this.pipelineLayout = pipelineLayout;
        this.pipeline = pipeline;
    }

    public static RtHandCompositePipeline create(RtContext ctx) {
        VkDevice vk = ctx.vk();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer p = stack.mallocLong(1);

            VkDescriptorSetLayoutBinding.Buffer binds = VkDescriptorSetLayoutBinding.calloc(BINDING_COUNT, stack);
            binds.get(BINDING_SCENE).binding(BINDING_SCENE)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            binds.get(BINDING_HAND_COLOR).binding(BINDING_HAND_COLOR)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            binds.get(BINDING_HAND_DEPTH).binding(BINDING_HAND_DEPTH)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            binds.get(BINDING_SKY_LUT).binding(BINDING_SKY_LUT)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            binds.get(BINDING_TRANSMITTANCE_LUT).binding(BINDING_TRANSMITTANCE_LUT)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            binds.get(BINDING_EXPOSURE).binding(BINDING_EXPOSURE)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);

            VkDescriptorSetLayoutCreateInfo dslci = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType$Default().pBindings(binds);
            check(VK10.vkCreateDescriptorSetLayout(vk, dslci, null, p),
                    "vkCreateDescriptorSetLayout(hand composite)");
            long dsl = p.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_SET_LAYOUT, dsl, "hand composite dsl");

            VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(3, stack);
            poolSizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1);
            poolSizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE).descriptorCount(3);
            poolSizes.get(2).type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(2);
            VkDescriptorPoolCreateInfo dpci = VkDescriptorPoolCreateInfo.calloc(stack).sType$Default()
                    .maxSets(1).pPoolSizes(poolSizes);
            check(VK10.vkCreateDescriptorPool(vk, dpci, null, p),
                    "vkCreateDescriptorPool(hand composite)");
            long pool = p.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_POOL, pool, "hand composite pool");

            VkDescriptorSetAllocateInfo dsai = VkDescriptorSetAllocateInfo.calloc(stack)
                    .sType$Default().descriptorPool(pool).pSetLayouts(stack.longs(dsl));
            check(VK10.vkAllocateDescriptorSets(vk, dsai, p),
                    "vkAllocateDescriptorSets(hand composite)");
            long set = p.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_SET, set, "hand composite set");

            VkPushConstantRange.Buffer pushRange = VkPushConstantRange.calloc(1, stack);
            pushRange.get(0).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(PUSH_BYTES);
            VkPipelineLayoutCreateInfo plci = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                    .pSetLayouts(stack.longs(dsl)).pPushConstantRanges(pushRange);
            check(VK10.vkCreatePipelineLayout(vk, plci, null, p),
                    "vkCreatePipelineLayout(hand composite)");
            long layout = p.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_PIPELINE_LAYOUT, layout, "hand composite layout");

            long module = loadModule(vk, stack, SHADER);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_SHADER_MODULE, module, "hand composite shader");
            VkPipelineShaderStageCreateInfo stage = VkPipelineShaderStageCreateInfo.calloc(stack)
                    .sType$Default().stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
                    .module(module).pName(stack.UTF8("main"));
            VkComputePipelineCreateInfo.Buffer cpci = VkComputePipelineCreateInfo.calloc(1, stack);
            cpci.get(0).sType$Default().stage(stage).layout(layout);
            check(VK10.vkCreateComputePipelines(vk, VK10.VK_NULL_HANDLE, cpci, null, p),
                    "vkCreateComputePipelines(hand composite)");
            long pipeline = p.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_PIPELINE, pipeline, "hand composite pipeline");
            VK10.vkDestroyShaderModule(vk, module, null);

            return new RtHandCompositePipeline(ctx, dsl, pool, set, layout, pipeline);
        }
    }

    public void invalidateBindings() {
        boundSceneView = 0L;
        boundHandColorView = 0L;
        boundHandDepthView = 0L;
        boundSkyView = 0L;
        boundTransmittanceView = 0L;
        boundSkySampler = 0L;
        boundExposureView = 0L;
    }

    public void dispatch(VkCommandBuffer cmd, RtImage sceneImage,
                         long handColorView, long handDepthView,
                         long skyLutView, long transmittanceLutView, long skySampler,
                         long exposureView,
                         long worldPushAddr, long dynamicLightAddr,
                         long lightBufAddr, long lightGridCellAddr, long lightGridSpanAddr,
                         float skyOpen, float blockLightFloor,
                         float rightEmissiveCd, float rightR, float rightG, float rightB, float rightThreshold,
                         float leftEmissiveCd, float leftR, float leftG, float leftB, float leftThreshold,
                         int flags, int handWidth, int handHeight) {
        if (destroyed || sceneImage == null || handColorView == 0L || handDepthView == 0L
                || exposureView == 0L || skyLutView == 0L || transmittanceLutView == 0L || skySampler == 0L) {
            return;
        }
        bind(sceneImage.view, handColorView, handDepthView, skyLutView, transmittanceLutView,
                skySampler, exposureView);
        try (MemoryStack stack = MemoryStack.stackPush();
             RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "hand HDR composite")) {
            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
            VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipelineLayout, 0,
                    stack.longs(descriptorSet), null);
            ByteBuffer push = stack.malloc(PUSH_BYTES).order(ByteOrder.LITTLE_ENDIAN);
            push.putLong(0, worldPushAddr);
            push.putLong(8, dynamicLightAddr);
            push.putLong(16, lightBufAddr);
            push.putLong(24, lightGridCellAddr);
            push.putLong(32, lightGridSpanAddr);
            push.putLong(40, 0L);
            push.putFloat(48, skyOpen);
            push.putFloat(52, blockLightFloor);
            push.putFloat(56, rightEmissiveCd);
            push.putFloat(60, leftEmissiveCd);
            push.putFloat(64, rightR);
            push.putFloat(68, rightG);
            push.putFloat(72, rightB);
            push.putFloat(76, rightThreshold);
            push.putFloat(80, leftR);
            push.putFloat(84, leftG);
            push.putFloat(88, leftB);
            push.putFloat(92, leftThreshold);
            push.putInt(96, flags);
            push.putInt(100, handWidth);
            push.putInt(104, handHeight);
            push.putInt(108, 0);
            VK10.vkCmdPushConstants(cmd, pipelineLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, push);
            VK10.vkCmdDispatch(cmd, (sceneImage.width + 7) / 8, (sceneImage.height + 7) / 8, 1);
        }
    }

    private void bind(long sceneView, long handColorView, long handDepthView,
                      long skyView, long transmittanceView, long skySampler, long exposureView) {
        if (boundSceneView == sceneView
                && boundHandColorView == handColorView
                && boundHandDepthView == handDepthView
                && boundSkyView == skyView
                && boundTransmittanceView == transmittanceView
                && boundSkySampler == skySampler
                && boundExposureView == exposureView) {
            return;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorImageInfo.Buffer infos = VkDescriptorImageInfo.calloc(BINDING_COUNT, stack);
            infos.get(BINDING_SCENE).imageView(sceneView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            infos.get(BINDING_HAND_COLOR).imageView(handColorView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            infos.get(BINDING_HAND_DEPTH).imageView(handDepthView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            infos.get(BINDING_SKY_LUT).imageView(skyView).sampler(skySampler)
                    .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            infos.get(BINDING_TRANSMITTANCE_LUT).imageView(transmittanceView).sampler(skySampler)
                    .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            infos.get(BINDING_EXPOSURE).imageView(exposureView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);

            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(BINDING_COUNT, stack);
            writes.get(BINDING_SCENE).sType$Default().dstSet(descriptorSet).dstBinding(BINDING_SCENE)
                    .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .pImageInfo(VkDescriptorImageInfo.create(infos.get(BINDING_SCENE).address(), 1));
            writes.get(BINDING_HAND_COLOR).sType$Default().dstSet(descriptorSet).dstBinding(BINDING_HAND_COLOR)
                    .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE)
                    .pImageInfo(VkDescriptorImageInfo.create(infos.get(BINDING_HAND_COLOR).address(), 1));
            writes.get(BINDING_HAND_DEPTH).sType$Default().dstSet(descriptorSet).dstBinding(BINDING_HAND_DEPTH)
                    .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE)
                    .pImageInfo(VkDescriptorImageInfo.create(infos.get(BINDING_HAND_DEPTH).address(), 1));
            writes.get(BINDING_SKY_LUT).sType$Default().dstSet(descriptorSet).dstBinding(BINDING_SKY_LUT)
                    .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .pImageInfo(VkDescriptorImageInfo.create(infos.get(BINDING_SKY_LUT).address(), 1));
            writes.get(BINDING_TRANSMITTANCE_LUT).sType$Default().dstSet(descriptorSet)
                    .dstBinding(BINDING_TRANSMITTANCE_LUT)
                    .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .pImageInfo(VkDescriptorImageInfo.create(infos.get(BINDING_TRANSMITTANCE_LUT).address(), 1));
            writes.get(BINDING_EXPOSURE).sType$Default().dstSet(descriptorSet).dstBinding(BINDING_EXPOSURE)
                    .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE)
                    .pImageInfo(VkDescriptorImageInfo.create(infos.get(BINDING_EXPOSURE).address(), 1));
            VK10.vkUpdateDescriptorSets(ctx.vk(), writes, null);
        }
        boundSceneView = sceneView;
        boundHandColorView = handColorView;
        boundHandDepthView = handDepthView;
        boundSkyView = skyView;
        boundTransmittanceView = transmittanceView;
        boundSkySampler = skySampler;
        boundExposureView = exposureView;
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
        destroyed = true;
    }

    private static long loadModule(VkDevice vk, MemoryStack stack, String resource) {
        byte[] bytes;
        try (InputStream in = RtHandCompositePipeline.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("missing SPIR-V resource: " + resource);
            }
            bytes = in.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException("failed to read SPIR-V resource: " + resource, e);
        }
        ByteBuffer code = MemoryUtil.memAlloc(bytes.length).put(bytes);
        code.flip();
        try {
            VkShaderModuleCreateInfo smci = VkShaderModuleCreateInfo.calloc(stack)
                    .sType$Default().pCode(code);
            LongBuffer pModule = stack.mallocLong(1);
            check(VK10.vkCreateShaderModule(vk, smci, null, pModule),
                    "vkCreateShaderModule(hand composite)");
            return pModule.get(0);
        } finally {
            MemoryUtil.memFree(code);
        }
    }
}
