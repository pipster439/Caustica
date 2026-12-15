package dev.comfyfluffy.caustica.rt.pipeline;

import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtDebugLabels;
import dev.comfyfluffy.caustica.rt.accel.RtImage;
import dev.comfyfluffy.caustica.rt.gen.WorldPushConstantsData;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkMemoryBarrier2;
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

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.List;

import static dev.comfyfluffy.caustica.rt.RtContext.check;
import static dev.comfyfluffy.caustica.rt.pipeline.RtBindings.*;

/**
 * Per-frame top-down cloud transmittance map compute pass.
 *
 * <p>Dispatched after the sky LUT bake (whose transmittance LUT supplies the dominant light
 * direction) and the primary trace, before the half-resolution fog compute pass and the indirect
 * trace that consume it. The map covers the 4096-block periodic cloud domain within
 * {@code WEATHER_CLOUD_MAP_RADIUS} blocks of the camera and stores low-deck, high-deck, and combined
 * cloud transmittance in RGBA16F. Terrain/fog cloud shadows and cloud self-shadowing sample it from
 * the indirect ray-generation shaders and the half-resolution fog pass.
 *
 * <p>The image is single-buffered: the dispatch and every consumer run in the same command buffer,
 * with a compute-to-compute/ray-tracing barrier after the dispatch. Changing the map quality tier
 * recreates the image (128x128 for Low, 256x256 for Medium and High).
 */
public final class RtCloudMapPipeline {
    private static final String SHADER = "/caustica/shaders/pipelines/cloud_map/main.comp.spv";
    private static final int GROUP_SIZE = 8;
    public static final int LOW_RESOLUTION = 128;
    public static final int HIGH_RESOLUTION = 256;

    private final RtContext ctx;
    private final long descriptorSetLayout;
    private final long descriptorPool;
    private final long descriptorSet;
    private final long pipelineLayout;
    private final long pipeline;
    private RtImage image;
    private long boundOutputView;
    private long boundTransmittanceView;
    private long boundLutSampler;
    private boolean destroyed;

    private RtCloudMapPipeline(RtContext ctx, long descriptorSetLayout, long descriptorPool,
                               long descriptorSet, long pipelineLayout, long pipeline) {
        this.ctx = ctx;
        this.descriptorSetLayout = descriptorSetLayout;
        this.descriptorPool = descriptorPool;
        this.descriptorSet = descriptorSet;
        this.pipelineLayout = pipelineLayout;
        this.pipeline = pipeline;
    }

    public static RtCloudMapPipeline create(RtContext ctx) {
        VkDevice vk = ctx.vk();
        byte[] shaderBytes = RtPipelineCache.readShaderResource(RtCloudMapPipeline.class, SHADER);
        byte[] cacheKey = RtPipelineCache.computeKeyHash(
                "cloud_map:pc=" + WorldPushConstantsData.BYTE_SIZE,
                List.of(new RtPipelineCache.ShaderInput(SHADER, shaderBytes)));
        try (MemoryStack stack = MemoryStack.stackPush();
             RtPipelineCache.Session cache = RtPipelineCache.open(ctx, "cloud-map-compute", cacheKey)) {
            VkDescriptorSetLayoutBinding.Buffer bindings =
                    VkDescriptorSetLayoutBinding.calloc(CLOUD_MAP_BINDING_COUNT, stack);
            bindings.get(CLOUD_MAP_OUTPUT).binding(CLOUD_MAP_OUTPUT)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            bindings.get(CLOUD_MAP_TRANSMITTANCE).binding(CLOUD_MAP_TRANSMITTANCE)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            LongBuffer handle = stack.mallocLong(1);
            VkDescriptorSetLayoutCreateInfo layoutInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType$Default().pBindings(bindings);
            check(VK10.vkCreateDescriptorSetLayout(vk, layoutInfo, null, handle),
                    "vkCreateDescriptorSetLayout(rt cloud map)");
            long descriptorSetLayout = handle.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_SET_LAYOUT, descriptorSetLayout,
                    "cloud map descriptor set layout");

            VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(2, stack);
            poolSizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1);
            poolSizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1);
            VkDescriptorPoolCreateInfo poolInfo = VkDescriptorPoolCreateInfo.calloc(stack)
                    .sType$Default().maxSets(1).pPoolSizes(poolSizes);
            check(VK10.vkCreateDescriptorPool(vk, poolInfo, null, handle),
                    "vkCreateDescriptorPool(rt cloud map)");
            long descriptorPool = handle.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_POOL, descriptorPool,
                    "cloud map descriptor pool");

            VkDescriptorSetAllocateInfo allocateInfo = VkDescriptorSetAllocateInfo.calloc(stack)
                    .sType$Default().descriptorPool(descriptorPool)
                    .pSetLayouts(stack.longs(descriptorSetLayout));
            LongBuffer setHandle = stack.mallocLong(1);
            check(VK10.vkAllocateDescriptorSets(vk, allocateInfo, setHandle),
                    "vkAllocateDescriptorSets(rt cloud map)");
            long descriptorSet = setHandle.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_SET, descriptorSet,
                    "cloud map descriptor set");

            VkPushConstantRange.Buffer pushRange = VkPushConstantRange.calloc(1, stack);
            pushRange.get(0).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
                    .offset(0).size(WorldPushConstantsData.BYTE_SIZE);
            VkPipelineLayoutCreateInfo pipelineLayoutInfo = VkPipelineLayoutCreateInfo.calloc(stack)
                    .sType$Default().pSetLayouts(stack.longs(descriptorSetLayout))
                    .pPushConstantRanges(pushRange);
            check(VK10.vkCreatePipelineLayout(vk, pipelineLayoutInfo, null, handle),
                    "vkCreatePipelineLayout(rt cloud map)");
            long pipelineLayout = handle.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_PIPELINE_LAYOUT, pipelineLayout,
                    "cloud map pipeline layout");

            long module = createShaderModule(vk, stack, shaderBytes);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_SHADER_MODULE, module,
                    "cloud map shader module");
            VkPipelineShaderStageCreateInfo stage = VkPipelineShaderStageCreateInfo.calloc(stack)
                    .sType$Default().stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
                    .module(module).pName(stack.UTF8("main"));
            VkComputePipelineCreateInfo.Buffer pipelineInfo =
                    VkComputePipelineCreateInfo.calloc(1, stack);
            pipelineInfo.get(0).sType$Default().stage(stage).layout(pipelineLayout);
            LongBuffer pipelineHandle = stack.mallocLong(1);
            check(VK10.vkCreateComputePipelines(vk, cache.handle(), pipelineInfo, null,
                    pipelineHandle), "vkCreateComputePipelines(rt cloud map)");
            VK10.vkDestroyShaderModule(vk, module, null);
            cache.save();
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_PIPELINE, pipelineHandle.get(0),
                    "cloud map compute pipeline");

            return new RtCloudMapPipeline(ctx, descriptorSetLayout, descriptorPool, descriptorSet,
                    pipelineLayout, pipelineHandle.get(0));
        }
    }

    /** Map resolution for the configured quality tier: Low uses 128x128, Medium/High 256x256. */
    public static int resolutionForQuality(int quality) {
        return quality <= 0 ? LOW_RESOLUTION : HIGH_RESOLUTION;
    }

    /** Allocate or resize the transmittance map image for the configured quality tier. */
    public void ensureResources(RtContext context, int quality) {
        if (context != ctx) {
            throw new IllegalArgumentException("RtCloudMapPipeline belongs to a different RtContext");
        }
        int resolution = resolutionForQuality(quality);
        if (image != null && image.width == resolution && image.height == resolution) {
            return;
        }
        if (image != null) {
            context.waitIdle();
            image.destroy();
            image = null;
        }
        invalidateImageBindings();
        image = ctx.createStorageImage(resolution, resolution, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                "cloud transmittance map " + resolution + "x" + resolution);
    }

    /** Bind the output image and the sky transmittance LUT into the single descriptor set. */
    public void setImages(long transmittanceView, long lutSampler) {
        if (image == null) {
            throw new IllegalStateException("ensureResources must allocate the cloud map image first");
        }
        if (transmittanceView == 0L || lutSampler == 0L) {
            invalidateImageBindings();
            return;
        }
        if (boundOutputView == image.view && boundTransmittanceView == transmittanceView
                && boundLutSampler == lutSampler) {
            return;
        }
        ctx.waitIdle();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorImageInfo.Buffer images =
                    VkDescriptorImageInfo.calloc(CLOUD_MAP_BINDING_COUNT, stack);
            VkWriteDescriptorSet.Buffer writes =
                    VkWriteDescriptorSet.calloc(CLOUD_MAP_BINDING_COUNT, stack);
            images.get(CLOUD_MAP_OUTPUT).imageView(image.view)
                    .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            writes.get(CLOUD_MAP_OUTPUT).sType$Default().dstSet(descriptorSet)
                    .dstBinding(CLOUD_MAP_OUTPUT).descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .pImageInfo(VkDescriptorImageInfo.create(
                            images.address(CLOUD_MAP_OUTPUT), 1));
            images.get(CLOUD_MAP_TRANSMITTANCE).imageView(transmittanceView).sampler(lutSampler)
                    .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            writes.get(CLOUD_MAP_TRANSMITTANCE).sType$Default().dstSet(descriptorSet)
                    .dstBinding(CLOUD_MAP_TRANSMITTANCE).descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .pImageInfo(VkDescriptorImageInfo.create(
                            images.address(CLOUD_MAP_TRANSMITTANCE), 1));
            VK10.vkUpdateDescriptorSets(ctx.vk(), writes, null);
        }
        boundOutputView = image.view;
        boundTransmittanceView = transmittanceView;
        boundLutSampler = lutSampler;
    }

    /** Record the cloud transmittance map dispatch and the barrier publishing it to consumers. */
    public void dispatch(VkCommandBuffer cmd, ByteBuffer pushConstants) {
        if (destroyed || image == null || boundOutputView == 0L || boundTransmittanceView == 0L) {
            return;
        }
        if (pushConstants == null || pushConstants.capacity() < WorldPushConstantsData.BYTE_SIZE) {
            throw new IllegalArgumentException("cloud map push constants are missing");
        }
        try (MemoryStack stack = MemoryStack.stackPush();
             RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "cloud map")) {
            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
            VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE,
                    pipelineLayout, 0, stack.longs(descriptorSet), null);
            VK10.vkCmdPushConstants(cmd, pipelineLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0,
                    pushConstants);
            VK10.vkCmdDispatch(cmd, (image.width + GROUP_SIZE - 1) / GROUP_SIZE,
                    (image.height + GROUP_SIZE - 1) / GROUP_SIZE, 1);
            // The baked map is consumed by the half-resolution fog compute pass and the indirect
            // ray-tracing shaders; synchronize just those stages instead of stalling all commands
            // on a full memory barrier.
            VkMemoryBarrier2.Buffer barrier = VkMemoryBarrier2.calloc(1, stack).sType$Default();
            barrier.get(0)
                    .srcStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR)
                    .srcAccessMask(KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR)
                    .dstStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR
                            | KHRSynchronization2.VK_PIPELINE_STAGE_2_RAY_TRACING_SHADER_BIT_KHR)
                    .dstAccessMask(KHRSynchronization2.VK_ACCESS_2_SHADER_READ_BIT_KHR);
            VkDependencyInfo dependency = VkDependencyInfo.calloc(stack).sType$Default()
                    .pMemoryBarriers(barrier);
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dependency);
        }
    }

    public RtImage image() {
        return image;
    }

    /** True when the output image exists and its descriptor set has been populated. */
    public boolean ready() {
        return !destroyed && image != null && boundOutputView == image.view
                && boundTransmittanceView != 0L && boundLutSampler != 0L;
    }

    public void invalidateImageBindings() {
        boundOutputView = 0L;
        boundTransmittanceView = 0L;
        boundLutSampler = 0L;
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
                    "vkCreateShaderModule(cloud map)");
            return module.get(0);
        } finally {
            MemoryUtil.memFree(code);
        }
    }
}
