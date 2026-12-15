package dev.comfyfluffy.caustica.rt.pipeline;

import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtDebugLabels;
import dev.comfyfluffy.caustica.rt.RtGpuExecutor;
import dev.comfyfluffy.caustica.rt.accel.RtImage;
import dev.comfyfluffy.caustica.rt.gen.WorldPushConstantsData;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkMemoryBarrier2;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;
import org.lwjgl.vulkan.VkWriteDescriptorSetAccelerationStructureKHR;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.List;

import static dev.comfyfluffy.caustica.rt.RtContext.check;
import static dev.comfyfluffy.caustica.rt.pipeline.RtBindings.*;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET_ACCELERATION_STRUCTURE_KHR;

/**
 * Render-resolution camera-segment participating media compute pass.
 *
 * <p>Dispatched after the primary trace, cloud transmittance map, and half-resolution fog pass,
 * and before the indirect ray-tracing pass. Combines half-resolution fog upsampling (with
 * depth/normal silhouette fallback), full-resolution fog/god-ray/local-light-cone evaluation when
 * half-resolution fog is disabled, and camera-segment volumetric cloud marching into a single
 * render-resolution {@code RGBA16F} buffer ({@code rgb} = pre-exposed ACEScg in-scatter,
 * {@code a} = combined transmittance) read by {@code indirect.rgen}.
 */
public final class RtCameraMediaPipeline {
    private static final String SHADER = "/caustica/shaders/pipelines/camera_media/main.comp.spv";
    private static final int GROUP_SIZE = 8;
    private static final int RING = 6;

    private final RtContext ctx;
    private final long descriptorSetLayout;
    private final long descriptorPool;
    private final long[] descriptorSets;
    private final RtGpuExecutor.TrackedGraphicsUse[] descriptorSetUses;
    private int currentSet;
    private final long pipelineLayout;
    private final long pipeline;

    private RtImage image;
    private long boundOutputView;
    private long boundFogHalfResView;
    private long boundFogHalfResDepthView;
    private long boundFogHalfResNormalView;
    private long boundGDepthView;
    private long boundGNormalView;
    private long boundAtlasView;
    private long boundAtlasSampler;
    private long boundSkyViewLutView;
    private long boundTransmittanceView;
    private long boundCloudTransmittanceView;
    private long boundLutSampler;
    private long boundCloudMapSampler;
    private boolean destroyed;

    private RtCameraMediaPipeline(RtContext ctx, long descriptorSetLayout, long descriptorPool,
                                  long[] descriptorSets, long pipelineLayout, long pipeline) {
        this.ctx = ctx;
        this.descriptorSetLayout = descriptorSetLayout;
        this.descriptorPool = descriptorPool;
        this.descriptorSets = descriptorSets;
        this.descriptorSetUses = new RtGpuExecutor.TrackedGraphicsUse[descriptorSets.length];
        for (int i = 0; i < descriptorSetUses.length; i++) {
            descriptorSetUses[i] = new RtGpuExecutor.TrackedGraphicsUse();
        }
        this.currentSet = 0;
        this.pipelineLayout = pipelineLayout;
        this.pipeline = pipeline;
    }

    public static RtCameraMediaPipeline create(RtContext ctx) {
        VkDevice vk = ctx.vk();
        byte[] shaderBytes = RtPipelineCache.readShaderResource(RtCameraMediaPipeline.class, SHADER);
        byte[] cacheKey = RtPipelineCache.computeKeyHash(
                "camera_media:pc=" + WorldPushConstantsData.BYTE_SIZE,
                List.of(new RtPipelineCache.ShaderInput(SHADER, shaderBytes)));
        try (MemoryStack stack = MemoryStack.stackPush();
             RtPipelineCache.Session cache = RtPipelineCache.open(ctx, "camera-media-compute", cacheKey)) {
            VkDescriptorSetLayoutBinding.Buffer bindings =
                    VkDescriptorSetLayoutBinding.calloc(CAMERA_MEDIA_BINDING_COUNT, stack);
            bindings.get(CAMERA_MEDIA_TLAS).binding(CAMERA_MEDIA_TLAS)
                    .descriptorType(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            int[] storageBindings = {
                    CAMERA_MEDIA_CAMERA_MEDIA, CAMERA_MEDIA_FOG_HALF_RES,
                    CAMERA_MEDIA_FOG_HALF_RES_DEPTH, CAMERA_MEDIA_FOG_HALF_RES_NORMAL,
                    CAMERA_MEDIA_DEPTH, CAMERA_MEDIA_G_NORMAL
            };
            for (int binding : storageBindings) {
                bindings.get(binding).binding(binding)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                        .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            }
            int[] samplerBindings = {
                    CAMERA_MEDIA_BLOCK_ALBEDO, CAMERA_MEDIA_SKY_VIEW,
                    CAMERA_MEDIA_TRANSMITTANCE, CAMERA_MEDIA_CLOUD_TRANSMITTANCE
            };
            for (int binding : samplerBindings) {
                bindings.get(binding).binding(binding)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                        .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            }
            LongBuffer handle = stack.mallocLong(1);
            VkDescriptorSetLayoutCreateInfo layoutInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType$Default().pBindings(bindings);
            check(VK10.vkCreateDescriptorSetLayout(vk, layoutInfo, null, handle),
                    "vkCreateDescriptorSetLayout(rt camera media)");
            long descriptorSetLayout = handle.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_SET_LAYOUT, descriptorSetLayout,
                    "camera media descriptor set layout");

            VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(3, stack);
            poolSizes.get(0).type(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR)
                    .descriptorCount(RING);
            poolSizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(RING * storageBindings.length);
            poolSizes.get(2).type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(RING * samplerBindings.length);
            VkDescriptorPoolCreateInfo poolInfo = VkDescriptorPoolCreateInfo.calloc(stack)
                    .sType$Default().maxSets(RING).pPoolSizes(poolSizes);
            check(VK10.vkCreateDescriptorPool(vk, poolInfo, null, handle),
                    "vkCreateDescriptorPool(rt camera media)");
            long descriptorPool = handle.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_POOL, descriptorPool,
                    "camera media descriptor pool");

            LongBuffer layouts = stack.mallocLong(RING);
            for (int i = 0; i < RING; i++) {
                layouts.put(i, descriptorSetLayout);
            }
            VkDescriptorSetAllocateInfo allocateInfo = VkDescriptorSetAllocateInfo.calloc(stack)
                    .sType$Default().descriptorPool(descriptorPool).pSetLayouts(layouts);
            LongBuffer setHandles = stack.mallocLong(RING);
            check(VK10.vkAllocateDescriptorSets(vk, allocateInfo, setHandles),
                    "vkAllocateDescriptorSets(rt camera media)");
            long[] descriptorSets = new long[RING];
            setHandles.get(descriptorSets);
            for (int i = 0; i < RING; i++) {
                RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_SET, descriptorSets[i],
                        "camera media descriptor set " + i);
            }

            VkPushConstantRange.Buffer pushRange = VkPushConstantRange.calloc(1, stack);
            pushRange.get(0).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
                    .offset(0).size(WorldPushConstantsData.BYTE_SIZE);
            VkPipelineLayoutCreateInfo pipelineLayoutInfo = VkPipelineLayoutCreateInfo.calloc(stack)
                    .sType$Default().pSetLayouts(stack.longs(descriptorSetLayout))
                    .pPushConstantRanges(pushRange);
            check(VK10.vkCreatePipelineLayout(vk, pipelineLayoutInfo, null, handle),
                    "vkCreatePipelineLayout(rt camera media)");
            long pipelineLayout = handle.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_PIPELINE_LAYOUT, pipelineLayout,
                    "camera media pipeline layout");

            long module = createShaderModule(vk, stack, shaderBytes);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_SHADER_MODULE, module,
                    "camera media shader module");
            VkPipelineShaderStageCreateInfo stage = VkPipelineShaderStageCreateInfo.calloc(stack)
                    .sType$Default().stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
                    .module(module).pName(stack.UTF8("main"));
            VkComputePipelineCreateInfo.Buffer pipelineInfo =
                    VkComputePipelineCreateInfo.calloc(1, stack);
            pipelineInfo.get(0).sType$Default().stage(stage).layout(pipelineLayout);
            LongBuffer pipelineHandle = stack.mallocLong(1);
            check(VK10.vkCreateComputePipelines(vk, cache.handle(), pipelineInfo, null,
                    pipelineHandle), "vkCreateComputePipelines(rt camera media)");
            VK10.vkDestroyShaderModule(vk, module, null);
            cache.save();
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_PIPELINE, pipelineHandle.get(0),
                    "camera media compute pipeline");

            return new RtCameraMediaPipeline(ctx, descriptorSetLayout, descriptorPool, descriptorSets,
                    pipelineLayout, pipelineHandle.get(0));
        }
    }

    /** Allocate or resize the render-resolution camera media output image. */
    public void ensureResources(RtContext context, int renderWidth, int renderHeight) {
        if (context != ctx) {
            throw new IllegalArgumentException("RtCameraMediaPipeline belongs to a different RtContext");
        }
        if (renderWidth <= 0 || renderHeight <= 0) {
            throw new IllegalArgumentException("render extent must be positive: "
                    + renderWidth + "x" + renderHeight);
        }
        if (image != null && image.width == renderWidth && image.height == renderHeight) {
            return;
        }
        if (image != null) {
            context.waitIdle();
            image.destroy();
            image = null;
        }
        invalidateImageBindings();
        image = ctx.createStorageImage(renderWidth, renderHeight, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                "camera media " + renderWidth + "x" + renderHeight);
    }

    /** Bind all non-TLAS images and samplers across every ring slot when any handle changes. */
    public void setImages(long fogHalfResView, long fogHalfResDepthView, long fogHalfResNormalView,
                          long gDepthView, long gNormalView, long atlasView, long atlasSampler,
                          long skyViewLutView, long transmittanceView, long lutSampler,
                          long cloudMapView, long cloudMapSampler) {
        if (image == null) {
            throw new IllegalStateException("ensureResources must allocate the camera media image first");
        }
        if (fogHalfResView == 0L || fogHalfResDepthView == 0L || fogHalfResNormalView == 0L
                || gDepthView == 0L || gNormalView == 0L || atlasView == 0L || skyViewLutView == 0L
                || transmittanceView == 0L || atlasSampler == 0L || lutSampler == 0L
                || cloudMapView == 0L || cloudMapSampler == 0L) {
            invalidateImageBindings();
            return;
        }
        if (boundOutputView == image.view
                && boundFogHalfResView == fogHalfResView
                && boundFogHalfResDepthView == fogHalfResDepthView
                && boundFogHalfResNormalView == fogHalfResNormalView
                && boundGDepthView == gDepthView && boundGNormalView == gNormalView
                && boundAtlasView == atlasView && boundAtlasSampler == atlasSampler
                && boundSkyViewLutView == skyViewLutView
                && boundTransmittanceView == transmittanceView && boundLutSampler == lutSampler
                && boundCloudTransmittanceView == cloudMapView
                && boundCloudMapSampler == cloudMapSampler) {
            return;
        }
        ctx.waitIdle();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorImageInfo.Buffer images =
                    VkDescriptorImageInfo.calloc(CAMERA_MEDIA_BINDING_COUNT, stack);
            int perSetWrites = (CAMERA_MEDIA_BINDING_COUNT - 1) * RING;
            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(perSetWrites, stack);
            int writeIndex = 0;
            int[] storageBindings = {
                    CAMERA_MEDIA_CAMERA_MEDIA, CAMERA_MEDIA_FOG_HALF_RES,
                    CAMERA_MEDIA_FOG_HALF_RES_DEPTH, CAMERA_MEDIA_FOG_HALF_RES_NORMAL,
                    CAMERA_MEDIA_DEPTH, CAMERA_MEDIA_G_NORMAL
            };
            long[] storageViews = {
                    image.view, fogHalfResView, fogHalfResDepthView, fogHalfResNormalView,
                    gDepthView, gNormalView
            };
            int[] samplerBindings = {
                    CAMERA_MEDIA_BLOCK_ALBEDO, CAMERA_MEDIA_SKY_VIEW,
                    CAMERA_MEDIA_TRANSMITTANCE, CAMERA_MEDIA_CLOUD_TRANSMITTANCE
            };
            long[] samplerViews = {atlasView, skyViewLutView, transmittanceView, cloudMapView};
            long[] samplers = {atlasSampler, lutSampler, lutSampler, cloudMapSampler};

            for (int ring = 0; ring < RING; ring++) {
                long dstSet = descriptorSets[ring];
                for (int i = 0; i < storageBindings.length; i++) {
                    int binding = storageBindings[i];
                    images.get(binding).imageView(storageViews[i])
                            .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    writes.get(writeIndex).sType$Default().dstSet(dstSet)
                            .dstBinding(binding).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                            .pImageInfo(VkDescriptorImageInfo.create(images.address(binding), 1));
                    writeIndex++;
                }
                for (int i = 0; i < samplerBindings.length; i++) {
                    int binding = samplerBindings[i];
                    images.get(binding).imageView(samplerViews[i]).sampler(samplers[i])
                            .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    writes.get(writeIndex).sType$Default().dstSet(dstSet)
                            .dstBinding(binding).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                            .pImageInfo(VkDescriptorImageInfo.create(images.address(binding), 1));
                    writeIndex++;
                }
            }
            VK10.vkUpdateDescriptorSets(ctx.vk(), writes, null);
        }
        boundOutputView = image.view;
        boundFogHalfResView = fogHalfResView;
        boundFogHalfResDepthView = fogHalfResDepthView;
        boundFogHalfResNormalView = fogHalfResNormalView;
        boundGDepthView = gDepthView;
        boundGNormalView = gNormalView;
        boundAtlasView = atlasView;
        boundAtlasSampler = atlasSampler;
        boundSkyViewLutView = skyViewLutView;
        boundTransmittanceView = transmittanceView;
        boundCloudTransmittanceView = cloudMapView;
        boundLutSampler = lutSampler;
        boundCloudMapSampler = cloudMapSampler;
    }

    /** Select the next descriptor ring slot and bind this frame's TLAS after its prior use completes. */
    public void setTlas(long tlas, RtGpuExecutor.GraphicsUse graphicsUse,
                        RtGpuExecutor.GraphicsUseWaiter graphicsUseWaiter) {
        currentSet = (currentSet + 1) % RING;
        RtGpuExecutor.TrackedGraphicsUse slotUse = descriptorSetUses[currentSet];
        graphicsUseWaiter.await(slotUse);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkWriteDescriptorSetAccelerationStructureKHR asWrite =
                    VkWriteDescriptorSetAccelerationStructureKHR.calloc(stack)
                            .sType$Default().pAccelerationStructures(stack.longs(tlas));
            VkWriteDescriptorSet.Buffer write = VkWriteDescriptorSet.calloc(1, stack);
            write.get(0).sType$Default().pNext(asWrite.address()).dstSet(descriptorSets[currentSet])
                    .dstBinding(CAMERA_MEDIA_TLAS).descriptorCount(1)
                    .descriptorType(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR);
            VK10.vkUpdateDescriptorSets(ctx.vk(), write, null);
        }
        slotUse.mark(graphicsUse);
    }

    /** Record the render-resolution camera media dispatch and ray-tracing visibility barrier. */
    public void dispatch(VkCommandBuffer cmd, ByteBuffer pushConstants, int renderWidth, int renderHeight) {
        if (destroyed || image == null || renderWidth <= 0 || renderHeight <= 0) {
            return;
        }
        if (boundOutputView == 0L || boundGDepthView == 0L || boundGNormalView == 0L) {
            return;
        }
        if (pushConstants == null || pushConstants.capacity() < WorldPushConstantsData.BYTE_SIZE) {
            throw new IllegalArgumentException("camera media push constants are missing");
        }
        try (MemoryStack stack = MemoryStack.stackPush();
             RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "camera media")) {
            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
            VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE,
                    pipelineLayout, 0, stack.longs(descriptorSets[currentSet]), null);
            VK10.vkCmdPushConstants(cmd, pipelineLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0,
                    pushConstants);
            VK10.vkCmdDispatch(cmd, (renderWidth + GROUP_SIZE - 1) / GROUP_SIZE,
                    (renderHeight + GROUP_SIZE - 1) / GROUP_SIZE, 1);
            VkMemoryBarrier2.Buffer barrier = VkMemoryBarrier2.calloc(1, stack).sType$Default();
            barrier.get(0)
                    .srcStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR)
                    .srcAccessMask(KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR)
                    .dstStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_RAY_TRACING_SHADER_BIT_KHR)
                    .dstAccessMask(KHRSynchronization2.VK_ACCESS_2_SHADER_READ_BIT_KHR);
            VkDependencyInfo dependency = VkDependencyInfo.calloc(stack).sType$Default()
                    .pMemoryBarriers(barrier);
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dependency);
        }
    }

    public RtImage image() {
        return image;
    }

    /** True when the output image exists and all descriptor bindings are populated. */
    public boolean ready() {
        return !destroyed && image != null && boundOutputView == image.view
                && boundGDepthView != 0L && boundGNormalView != 0L;
    }

    public void invalidateImageBindings() {
        boundOutputView = 0L;
        boundFogHalfResView = 0L;
        boundFogHalfResDepthView = 0L;
        boundFogHalfResNormalView = 0L;
        boundGDepthView = 0L;
        boundGNormalView = 0L;
        boundAtlasView = 0L;
        boundAtlasSampler = 0L;
        boundSkyViewLutView = 0L;
        boundTransmittanceView = 0L;
        boundCloudTransmittanceView = 0L;
        boundLutSampler = 0L;
        boundCloudMapSampler = 0L;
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
        if (image != null) {
            image.destroy();
            image = null;
        }
        invalidateImageBindings();
        destroyed = true;
    }

    private static long createShaderModule(VkDevice vk, MemoryStack stack, byte[] bytes) {
        ByteBuffer code = MemoryUtil.memAlloc(bytes.length).put(bytes);
        code.flip();
        try {
            VkShaderModuleCreateInfo moduleInfo = VkShaderModuleCreateInfo.calloc(stack)
                    .sType$Default().pCode(code);
            LongBuffer module = stack.mallocLong(1);
            check(VK10.vkCreateShaderModule(vk, moduleInfo, null, module),
                    "vkCreateShaderModule(camera media)");
            return module.get(0);
        } finally {
            MemoryUtil.memFree(code);
        }
    }
}
