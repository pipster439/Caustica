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
import org.lwjgl.vulkan.VkImageCopy;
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
 * Half-resolution camera fog and god-ray compute pass.
 *
 * <p>Dispatched after the primary trace (whose depth and normal guides supply the camera-to-scene
 * distance and representative surface orientation) and before the indirect trace. Each
 * half-resolution texel evaluates height fog, cave dust, roof shelter, lightning, and shadow-traced
 * shafts with inline RayQuery shadows that mirror the world pipeline's terrain any-hit contract.
 * The output is a single-buffered RGBA16F media image (pre-exposed ACEScg radiance, fog
 * transmittance), an R32F representative scene-distance image, and an RGBA16F representative normal
 * image; all three are bound into the world pipeline and sampled by the indirect raygen for
 * depth- and normal-aware bilateral upsampling at render resolution.
 *
 * <p>The pass keeps a small descriptor-set ring for its per-frame TLAS binding so recording a new
 * frame never stalls on the previous frame's compute dispatch.
 */
public final class RtFogHalfResPipeline {
    private static final String SHADER = "/caustica/shaders/pipelines/fog_half_res/main.comp.spv";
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

    private RtImage color;
    private RtImage depth;
    private RtImage normal;
    private RtImage historyColor;
    private RtImage historyDepth;
    private RtImage historyNormal;
    private long boundColorView;
    private long boundDepthView;
    private long boundNormalView;
    private long boundHistoryColorView;
    private long boundHistoryDepthView;
    private long boundHistoryNormalView;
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

    private RtFogHalfResPipeline(RtContext ctx, long descriptorSetLayout, long descriptorPool,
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

    public static RtFogHalfResPipeline create(RtContext ctx) {
        VkDevice vk = ctx.vk();
        byte[] shaderBytes = RtPipelineCache.readShaderResource(RtFogHalfResPipeline.class, SHADER);
        byte[] cacheKey = RtPipelineCache.computeKeyHash(
                "fog_half_res:pc=" + WorldPushConstantsData.BYTE_SIZE,
                List.of(new RtPipelineCache.ShaderInput(SHADER, shaderBytes)));
        try (MemoryStack stack = MemoryStack.stackPush();
             RtPipelineCache.Session cache = RtPipelineCache.open(ctx, "fog-half-res-compute", cacheKey)) {
            VkDescriptorSetLayoutBinding.Buffer bindings =
                    VkDescriptorSetLayoutBinding.calloc(FOG_HALF_RES_BINDING_COUNT, stack);
            bindings.get(FOG_HALF_RES_TLAS).binding(FOG_HALF_RES_TLAS)
                    .descriptorType(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            int[] storageBindings = {FOG_HALF_RES_FOG_OUTPUT, FOG_HALF_RES_FOG_DEPTH,
                    FOG_HALF_RES_DEPTH, FOG_HALF_RES_NORMAL, FOG_HALF_RES_G_NORMAL,
                    FOG_HALF_RES_FOG_HISTORY, FOG_HALF_RES_FOG_HISTORY_DEPTH,
                    FOG_HALF_RES_FOG_HISTORY_NORMAL};
            for (int binding : storageBindings) {
                bindings.get(binding).binding(binding)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                        .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            }
            int[] samplerBindings = {FOG_HALF_RES_BLOCK_ALBEDO, FOG_HALF_RES_SKY_VIEW,
                    FOG_HALF_RES_TRANSMITTANCE, FOG_HALF_RES_CLOUD_TRANSMITTANCE};
            for (int binding : samplerBindings) {
                bindings.get(binding).binding(binding)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                        .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            }
            LongBuffer handle = stack.mallocLong(1);
            VkDescriptorSetLayoutCreateInfo layoutInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType$Default().pBindings(bindings);
            check(VK10.vkCreateDescriptorSetLayout(vk, layoutInfo, null, handle),
                    "vkCreateDescriptorSetLayout(rt fog half-res)");
            long descriptorSetLayout = handle.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_SET_LAYOUT, descriptorSetLayout,
                    "fog half-res descriptor set layout");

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
                    "vkCreateDescriptorPool(rt fog half-res)");
            long descriptorPool = handle.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_POOL, descriptorPool,
                    "fog half-res descriptor pool");

            LongBuffer layouts = stack.mallocLong(RING);
            for (int i = 0; i < RING; i++) {
                layouts.put(i, descriptorSetLayout);
            }
            VkDescriptorSetAllocateInfo allocateInfo = VkDescriptorSetAllocateInfo.calloc(stack)
                    .sType$Default().descriptorPool(descriptorPool).pSetLayouts(layouts);
            LongBuffer setHandles = stack.mallocLong(RING);
            check(VK10.vkAllocateDescriptorSets(vk, allocateInfo, setHandles),
                    "vkAllocateDescriptorSets(rt fog half-res)");
            long[] descriptorSets = new long[RING];
            setHandles.get(descriptorSets);
            for (int i = 0; i < RING; i++) {
                RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_SET, descriptorSets[i],
                        "fog half-res descriptor set " + i);
            }

            VkPushConstantRange.Buffer pushRange = VkPushConstantRange.calloc(1, stack);
            pushRange.get(0).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
                    .offset(0).size(WorldPushConstantsData.BYTE_SIZE);
            VkPipelineLayoutCreateInfo pipelineLayoutInfo = VkPipelineLayoutCreateInfo.calloc(stack)
                    .sType$Default().pSetLayouts(stack.longs(descriptorSetLayout))
                    .pPushConstantRanges(pushRange);
            check(VK10.vkCreatePipelineLayout(vk, pipelineLayoutInfo, null, handle),
                    "vkCreatePipelineLayout(rt fog half-res)");
            long pipelineLayout = handle.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_PIPELINE_LAYOUT, pipelineLayout,
                    "fog half-res pipeline layout");

            long module = createShaderModule(vk, stack, shaderBytes);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_SHADER_MODULE, module,
                    "fog half-res shader module");
            VkPipelineShaderStageCreateInfo stage = VkPipelineShaderStageCreateInfo.calloc(stack)
                    .sType$Default().stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
                    .module(module).pName(stack.UTF8("main"));
            VkComputePipelineCreateInfo.Buffer pipelineInfo =
                    VkComputePipelineCreateInfo.calloc(1, stack);
            pipelineInfo.get(0).sType$Default().stage(stage).layout(pipelineLayout);
            LongBuffer pipelineHandle = stack.mallocLong(1);
            check(VK10.vkCreateComputePipelines(vk, cache.handle(), pipelineInfo, null,
                    pipelineHandle), "vkCreateComputePipelines(rt fog half-res)");
            VK10.vkDestroyShaderModule(vk, module, null);
            cache.save();
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_PIPELINE, pipelineHandle.get(0),
                    "fog half-res compute pipeline");

            return new RtFogHalfResPipeline(ctx, descriptorSetLayout, descriptorPool, descriptorSets,
                    pipelineLayout, pipelineHandle.get(0));
        }
    }

    /** Allocate or resize the half-resolution color, depth, and normal media images. */
    public void ensureResources(RtContext context, int renderWidth, int renderHeight) {
        if (context != ctx) {
            throw new IllegalArgumentException("RtFogHalfResPipeline belongs to a different RtContext");
        }
        if (renderWidth <= 0 || renderHeight <= 0) {
            throw new IllegalArgumentException("render extent must be positive: "
                    + renderWidth + "x" + renderHeight);
        }
        int halfWidth = Math.max(1, (renderWidth + 1) / 2);
        int halfHeight = Math.max(1, (renderHeight + 1) / 2);
        if (color != null && depth != null && normal != null
                && historyColor != null && historyDepth != null && historyNormal != null
                && color.width == halfWidth && color.height == halfHeight) {
            return;
        }
        if (color != null) {
            context.waitIdle();
            color.destroy();
            color = null;
        }
        if (depth != null) {
            depth.destroy();
            depth = null;
        }
        if (normal != null) {
            normal.destroy();
            normal = null;
        }
        if (historyColor != null) {
            historyColor.destroy();
            historyColor = null;
        }
        if (historyDepth != null) {
            historyDepth.destroy();
            historyDepth = null;
        }
        if (historyNormal != null) {
            historyNormal.destroy();
            historyNormal = null;
        }
        invalidateImageBindings();
        color = ctx.createStorageImage(halfWidth, halfHeight, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                "fog half-res color " + halfWidth + "x" + halfHeight);
        depth = ctx.createStorageImage(halfWidth, halfHeight, VK10.VK_FORMAT_R32_SFLOAT,
                "fog half-res depth " + halfWidth + "x" + halfHeight);
        normal = ctx.createStorageImage(halfWidth, halfHeight, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                "fog half-res normal " + halfWidth + "x" + halfHeight);
        historyColor = ctx.createStorageImage(halfWidth, halfHeight, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                "fog half-res history color " + halfWidth + "x" + halfHeight);
        historyDepth = ctx.createStorageImage(halfWidth, halfHeight, VK10.VK_FORMAT_R32_SFLOAT,
                "fog half-res history depth " + halfWidth + "x" + halfHeight);
        historyNormal = ctx.createStorageImage(halfWidth, halfHeight, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                "fog half-res history normal " + halfWidth + "x" + halfHeight);
    }

    /**
     * Bind the render-resolution depth and normal guides, block atlas, sky LUTs, cloud transmittance
     * map, and samplers into every ring slot. Images only change on resize, quality change, or
     * resource reload, so this drains the device when a handle actually changes.
     */
    public void setImages(long gDepthView, long gNormalView, long atlasView, long atlasSampler,
                          long skyViewLutView, long transmittanceView, long lutSampler,
                          long cloudMapView, long cloudMapSampler) {
        if (color == null || depth == null || normal == null
                || historyColor == null || historyDepth == null || historyNormal == null) {
            throw new IllegalStateException("ensureResources must allocate the fog half-res images first");
        }
        if (gDepthView == 0L || gNormalView == 0L || atlasView == 0L || skyViewLutView == 0L
                || transmittanceView == 0L || atlasSampler == 0L || lutSampler == 0L
                || cloudMapView == 0L || cloudMapSampler == 0L) {
            invalidateImageBindings();
            return;
        }
        if (boundColorView == color.view && boundDepthView == depth.view
                && boundNormalView == normal.view
                && boundHistoryColorView == historyColor.view
                && boundHistoryDepthView == historyDepth.view
                && boundHistoryNormalView == historyNormal.view
                && boundGDepthView == gDepthView && boundGNormalView == gNormalView
                && boundAtlasView == atlasView
                && boundAtlasSampler == atlasSampler && boundSkyViewLutView == skyViewLutView
                && boundTransmittanceView == transmittanceView && boundLutSampler == lutSampler
                && boundCloudTransmittanceView == cloudMapView
                && boundCloudMapSampler == cloudMapSampler) {
            return;
        }
        ctx.waitIdle();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorImageInfo.Buffer images =
                    VkDescriptorImageInfo.calloc(FOG_HALF_RES_BINDING_COUNT, stack);
            int perSetWrites = (FOG_HALF_RES_BINDING_COUNT - 1) * RING;
            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(perSetWrites, stack);
            int writeIndex = 0;
            for (int ring = 0; ring < RING; ring++) {
                long dstSet = descriptorSets[ring];
                int[] storageBindings = {FOG_HALF_RES_FOG_OUTPUT, FOG_HALF_RES_FOG_DEPTH,
                        FOG_HALF_RES_DEPTH, FOG_HALF_RES_NORMAL, FOG_HALF_RES_G_NORMAL,
                        FOG_HALF_RES_FOG_HISTORY, FOG_HALF_RES_FOG_HISTORY_DEPTH,
                        FOG_HALF_RES_FOG_HISTORY_NORMAL};
                long[] storageViews = {color.view, depth.view, gDepthView, normal.view, gNormalView,
                        historyColor.view, historyDepth.view, historyNormal.view};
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
                int[] samplerBindings = {FOG_HALF_RES_BLOCK_ALBEDO, FOG_HALF_RES_SKY_VIEW,
                        FOG_HALF_RES_TRANSMITTANCE, FOG_HALF_RES_CLOUD_TRANSMITTANCE};
                long[] samplerViews = {atlasView, skyViewLutView, transmittanceView, cloudMapView};
                long[] samplers = {atlasSampler, lutSampler, lutSampler, cloudMapSampler};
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
        boundColorView = color.view;
        boundDepthView = depth.view;
        boundNormalView = normal.view;
        boundHistoryColorView = historyColor.view;
        boundHistoryDepthView = historyDepth.view;
        boundHistoryNormalView = historyNormal.view;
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
                    .dstBinding(FOG_HALF_RES_TLAS).descriptorCount(1)
                    .descriptorType(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR);
            VK10.vkUpdateDescriptorSets(ctx.vk(), write, null);
        }
        slotUse.mark(graphicsUse);
    }

    /** Record the half-resolution fog/god-ray dispatch. */
    public void dispatch(VkCommandBuffer cmd, ByteBuffer pushConstants, int halfWidth, int halfHeight) {
        if (destroyed || color == null || depth == null || normal == null
                || halfWidth <= 0 || halfHeight <= 0) {
            return;
        }
        if (boundColorView == 0L || boundNormalView == 0L || boundGDepthView == 0L
                || boundGNormalView == 0L) {
            return;
        }
        if (pushConstants == null || pushConstants.capacity() < WorldPushConstantsData.BYTE_SIZE) {
            throw new IllegalArgumentException("fog half-res push constants are missing");
        }
        try (MemoryStack stack = MemoryStack.stackPush();
             RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "fog half-res")) {
            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
            VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE,
                    pipelineLayout, 0, stack.longs(descriptorSets[currentSet]), null);
            VK10.vkCmdPushConstants(cmd, pipelineLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0,
                    pushConstants);
            VK10.vkCmdDispatch(cmd, (halfWidth + GROUP_SIZE - 1) / GROUP_SIZE,
                    (halfHeight + GROUP_SIZE - 1) / GROUP_SIZE, 1);
        }
    }

    /** Copy the finished half-resolution color, depth, and normal+age outputs into history images. */
    public void copyToHistory(VkCommandBuffer cmd) {
        if (destroyed || color == null || depth == null || normal == null
                || historyColor == null || historyDepth == null || historyNormal == null) {
            return;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageCopy.Buffer region = VkImageCopy.calloc(1, stack);
            region.get(0).srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                    .mipLevel(0).baseArrayLayer(0).layerCount(1);
            region.get(0).dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                    .mipLevel(0).baseArrayLayer(0).layerCount(1);
            region.get(0).extent().set(color.width, color.height, 1);
            VK10.vkCmdCopyImage(cmd, color.image, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    historyColor.image, VK10.VK_IMAGE_LAYOUT_GENERAL, region);
            VK10.vkCmdCopyImage(cmd, depth.image, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    historyDepth.image, VK10.VK_IMAGE_LAYOUT_GENERAL, region);
            VK10.vkCmdCopyImage(cmd, normal.image, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    historyNormal.image, VK10.VK_IMAGE_LAYOUT_GENERAL, region);
        }
    }

    public RtImage colorImage() {
        return color;
    }

    public RtImage depthImage() {
        return depth;
    }

    public RtImage normalImage() {
        return normal;
    }

    /** True when the output and history images exist and descriptor bindings are populated. */
    public boolean ready() {
        return !destroyed && color != null && depth != null && normal != null
                && historyColor != null && historyDepth != null && historyNormal != null
                && boundHistoryColorView == historyColor.view
                && boundGDepthView != 0L && boundGNormalView != 0L;
    }

    public void invalidateImageBindings() {
        boundColorView = 0L;
        boundDepthView = 0L;
        boundNormalView = 0L;
        boundHistoryColorView = 0L;
        boundHistoryDepthView = 0L;
        boundHistoryNormalView = 0L;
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
        if (color != null) {
            color.destroy();
            color = null;
        }
        if (depth != null) {
            depth.destroy();
            depth = null;
        }
        if (normal != null) {
            normal.destroy();
            normal = null;
        }
        if (historyColor != null) {
            historyColor.destroy();
            historyColor = null;
        }
        if (historyDepth != null) {
            historyDepth.destroy();
            historyDepth = null;
        }
        if (historyNormal != null) {
            historyNormal.destroy();
            historyNormal = null;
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
                    "vkCreateShaderModule(fog half-res)");
            return module.get(0);
        } finally {
            MemoryUtil.memFree(code);
        }
    }
}
