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
import java.nio.LongBuffer;

import static dev.comfyfluffy.caustica.rt.RtContext.check;

/**
 * Compute pass that writes foreground reversed-Z depth and hand screen-space motion vectors into
 * {@code gDepth} and {@code gMotion} for pixels covered by the first-person hand render target.
 *
 * <p>Dispatched only when DLSS-FG is active, after DLSS-RR has already consumed the world guides
 * and before DLSS-FG evaluates optical flow.
 */
public final class RtHandFgGuidePipeline {
    private static final String SHADER = "/caustica/shaders/pipelines/hand_fg_guide/main.comp.spv";
    private static final int BINDING_DEPTH = 0;
    private static final int BINDING_MOTION = 1;
    private static final int BINDING_HAND_COLOR = 2;
    private static final int BINDING_HAND_DEPTH = 3;
    private static final int BINDING_COUNT = 4;
    private static final int PUSH_BYTES = 4 * Integer.BYTES; // float2 handMotionPixels + uint2 handSize

    private final RtContext ctx;
    private final long descriptorSetLayout;
    private final long descriptorPool;
    private final long descriptorSet;
    private final long pipelineLayout;
    private final long pipeline;
    private long boundDepthView;
    private long boundMotionView;
    private long boundHandColorView;
    private long boundHandDepthView;
    private boolean destroyed;

    private RtHandFgGuidePipeline(RtContext ctx, long descriptorSetLayout, long descriptorPool,
                                  long descriptorSet, long pipelineLayout, long pipeline) {
        this.ctx = ctx;
        this.descriptorSetLayout = descriptorSetLayout;
        this.descriptorPool = descriptorPool;
        this.descriptorSet = descriptorSet;
        this.pipelineLayout = pipelineLayout;
        this.pipeline = pipeline;
    }

    public static RtHandFgGuidePipeline create(RtContext ctx) {
        VkDevice vk = ctx.vk();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer p = stack.mallocLong(1);

            VkDescriptorSetLayoutBinding.Buffer binds = VkDescriptorSetLayoutBinding.calloc(BINDING_COUNT, stack);
            binds.get(BINDING_DEPTH).binding(BINDING_DEPTH)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            binds.get(BINDING_MOTION).binding(BINDING_MOTION)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            binds.get(BINDING_HAND_COLOR).binding(BINDING_HAND_COLOR)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            binds.get(BINDING_HAND_DEPTH).binding(BINDING_HAND_DEPTH)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);

            VkDescriptorSetLayoutCreateInfo dslci = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType$Default().pBindings(binds);
            check(VK10.vkCreateDescriptorSetLayout(vk, dslci, null, p), "vkCreateDescriptorSetLayout(hand fg guide)");
            long dsl = p.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_SET_LAYOUT, dsl, "hand fg guide dsl");

            VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(2, stack);
            poolSizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(2);
            poolSizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE).descriptorCount(2);
            VkDescriptorPoolCreateInfo dpci = VkDescriptorPoolCreateInfo.calloc(stack).sType$Default()
                    .maxSets(1).pPoolSizes(poolSizes);
            check(VK10.vkCreateDescriptorPool(vk, dpci, null, p), "vkCreateDescriptorPool(hand fg guide)");
            long pool = p.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_POOL, pool, "hand fg guide pool");

            VkDescriptorSetAllocateInfo dsai = VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
                    .descriptorPool(pool).pSetLayouts(stack.longs(dsl));
            check(VK10.vkAllocateDescriptorSets(vk, dsai, p), "vkAllocateDescriptorSets(hand fg guide)");
            long set = p.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_DESCRIPTOR_SET, set, "hand fg guide descriptor set");

            VkPushConstantRange.Buffer pushRange = VkPushConstantRange.calloc(1, stack);
            pushRange.get(0).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(PUSH_BYTES);
            VkPipelineLayoutCreateInfo plci = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                    .pSetLayouts(stack.longs(dsl)).pPushConstantRanges(pushRange);
            check(VK10.vkCreatePipelineLayout(vk, plci, null, p), "vkCreatePipelineLayout(hand fg guide)");
            long layout = p.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_PIPELINE_LAYOUT, layout, "hand fg guide pipeline layout");

            long module = loadModule(vk, stack, SHADER);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_SHADER_MODULE, module, "hand fg guide shader module");
            VkPipelineShaderStageCreateInfo stage = VkPipelineShaderStageCreateInfo.calloc(stack).sType$Default()
                    .stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main"));
            VkComputePipelineCreateInfo.Buffer cpci = VkComputePipelineCreateInfo.calloc(1, stack);
            cpci.get(0).sType$Default().stage(stage).layout(layout);
            check(VK10.vkCreateComputePipelines(vk, VK10.VK_NULL_HANDLE, cpci, null, p),
                    "vkCreateComputePipelines(hand fg guide)");
            long pipeline = p.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_PIPELINE, pipeline, "hand fg guide pipeline");
            VK10.vkDestroyShaderModule(vk, module, null);

            return new RtHandFgGuidePipeline(ctx, dsl, pool, set, layout, pipeline);
        }
    }

    /** Clears cached descriptor handles so recreated guide/hand targets are rebound on the next dispatch. */
    public void invalidateBindings() {
        boundDepthView = 0L;
        boundMotionView = 0L;
        boundHandColorView = 0L;
        boundHandDepthView = 0L;
    }

    public void dispatch(VkCommandBuffer cmd, RtImage gDepth, RtImage gMotion,
                         long handColorView, long handDepthView,
                         int handWidth, int handHeight,
                         float handMotionX, float handMotionY) {
        if (destroyed || gDepth == null || gMotion == null || handColorView == 0L || handDepthView == 0L) {
            return;
        }
        bind(gDepth.view, gMotion.view, handColorView, handDepthView);
        try (MemoryStack stack = MemoryStack.stackPush();
             RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "hand fg guide")) {
            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
            VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipelineLayout, 0,
                    stack.longs(descriptorSet), null);
            ByteBuffer push = stack.malloc(PUSH_BYTES);
            push.putFloat(0, handMotionX);
            push.putFloat(4, handMotionY);
            push.putInt(8, handWidth);
            push.putInt(12, handHeight);
            VK10.vkCmdPushConstants(cmd, pipelineLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, push);
            VK10.vkCmdDispatch(cmd, (gDepth.width + 7) / 8, (gDepth.height + 7) / 8, 1);
        }
    }

    private void bind(long depthView, long motionView, long handColorView, long handDepthView) {
        if (boundDepthView == depthView
                && boundMotionView == motionView
                && boundHandColorView == handColorView
                && boundHandDepthView == handDepthView) {
            return;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorImageInfo.Buffer infos = VkDescriptorImageInfo.calloc(BINDING_COUNT, stack);
            infos.get(BINDING_DEPTH).imageView(depthView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            infos.get(BINDING_MOTION).imageView(motionView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            infos.get(BINDING_HAND_COLOR).imageView(handColorView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            infos.get(BINDING_HAND_DEPTH).imageView(handDepthView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);

            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(BINDING_COUNT, stack);
            writes.get(BINDING_DEPTH).sType$Default().dstSet(descriptorSet).dstBinding(BINDING_DEPTH)
                    .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .pImageInfo(VkDescriptorImageInfo.create(infos.get(BINDING_DEPTH).address(), 1));
            writes.get(BINDING_MOTION).sType$Default().dstSet(descriptorSet).dstBinding(BINDING_MOTION)
                    .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .pImageInfo(VkDescriptorImageInfo.create(infos.get(BINDING_MOTION).address(), 1));
            writes.get(BINDING_HAND_COLOR).sType$Default().dstSet(descriptorSet).dstBinding(BINDING_HAND_COLOR)
                    .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE)
                    .pImageInfo(VkDescriptorImageInfo.create(infos.get(BINDING_HAND_COLOR).address(), 1));
            writes.get(BINDING_HAND_DEPTH).sType$Default().dstSet(descriptorSet).dstBinding(BINDING_HAND_DEPTH)
                    .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE)
                    .pImageInfo(VkDescriptorImageInfo.create(infos.get(BINDING_HAND_DEPTH).address(), 1));
            VK10.vkUpdateDescriptorSets(ctx.vk(), writes, null);
        }
        boundDepthView = depthView;
        boundMotionView = motionView;
        boundHandColorView = handColorView;
        boundHandDepthView = handDepthView;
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
        try (InputStream in = RtHandFgGuidePipeline.class.getResourceAsStream(resource)) {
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
            VkShaderModuleCreateInfo smci = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(code);
            LongBuffer pModule = stack.mallocLong(1);
            check(VK10.vkCreateShaderModule(vk, smci, null, pModule), "vkCreateShaderModule(hand fg guide)");
            return pModule.get(0);
        } finally {
            MemoryUtil.memFree(code);
        }
    }
}
