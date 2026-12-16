package dev.comfyfluffy.caustica.rt;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRAccelerationStructure;
import org.lwjgl.vulkan.KHRRayTracingPipeline;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkMemoryBarrier2;

/**
 * Scoped Vulkan Synchronization2 memory barriers for the RT composite graph.
 *
 * <p>Each helper synchronizes only the producer and consumer pipeline stages and memory accesses
 * actually connected by a resource dependency, avoiding full-GPU {@code ALL_COMMANDS} drains and
 * allowing independent compute and ray-tracing passes to overlap.
 */
public final class RtBarriers {
    private RtBarriers() {
    }

    public static void memory(VkCommandBuffer cmd, MemoryStack stack,
                              long srcStage, long srcAccess,
                              long dstStage, long dstAccess) {
        VkMemoryBarrier2.Buffer barrier = VkMemoryBarrier2.calloc(1, stack).sType$Default();
        barrier.get(0)
                .srcStageMask(srcStage)
                .srcAccessMask(srcAccess)
                .dstStageMask(dstStage)
                .dstAccessMask(dstAccess);
        VkDependencyInfo dep = VkDependencyInfo.calloc(stack).sType$Default()
                .pMemoryBarriers(barrier);
        KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dep);
    }

    /** Entity BLAS builds -> TLAS build. */
    public static void asBuildToAsBuild(VkCommandBuffer cmd, MemoryStack stack) {
        memory(cmd, stack,
                KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR,
                KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR);
    }

    /** Sky LUT / cloud map compute + TLAS build -> primary/indirect RT and media compute passes. */
    public static void prePrimaryToTraceAndCompute(VkCommandBuffer cmd, MemoryStack stack) {
        memory(cmd, stack,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR
                        | KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR
                        | KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR,
                KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR
                        | KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_SHADER_READ_BIT_KHR
                        | KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR);
    }

    /** Primary RT guides + continuation queue -> mid-frame compute (fog/RIS/media) and ReSTIR GI RT. */
    public static void rtToComputeAndRt(VkCommandBuffer cmd, MemoryStack stack) {
        memory(cmd, stack,
                KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR
                        | KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_SHADER_READ_BIT_KHR);
    }

    /** Compute write -> compute read (e.g. fogHalfRes -> cameraMedia, bloom mip chain, exposure). */
    public static void computeToCompute(VkCommandBuffer cmd, MemoryStack stack) {
        memory(cmd, stack,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_SHADER_READ_BIT_KHR);
    }

    /** Transfer write (e.g. vkCmdFillBuffer) -> compute read/write. */
    public static void transferToCompute(VkCommandBuffer cmd, MemoryStack stack) {
        memory(cmd, stack,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_SHADER_READ_BIT_KHR
                        | KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR);
    }

    /** Mid-frame compute (cameraMedia, risPool) + ReSTIR GI RT -> indirect RT pass. */
    public static void computeAndRtToRt(VkCommandBuffer cmd, MemoryStack stack) {
        memory(cmd, stack,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR
                        | KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR,
                KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_SHADER_READ_BIT_KHR);
    }

    /** Indirect RT trace -> DLSS-RR (compute) or fallback linear blit (transfer). */
    public static void rtToComputeAndTransfer(VkCommandBuffer cmd, MemoryStack stack) {
        memory(cmd, stack,
                KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR
                        | KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_SHADER_READ_BIT_KHR
                        | KHRSynchronization2.VK_ACCESS_2_TRANSFER_READ_BIT_KHR);
    }

    /** DLSS-RR / fallback blit -> exposure clear/histogram and rain composite. */
    public static void reconstructToPostCompute(VkCommandBuffer cmd, MemoryStack stack) {
        memory(cmd, stack,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR
                        | KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR
                        | KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR
                        | KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_SHADER_READ_BIT_KHR
                        | KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR);
    }

    /** Rain compute + auto/manual exposure (compute or clear transfer) -> bloom/display compute. */
    public static void computeAndTransferToCompute(VkCommandBuffer cmd, MemoryStack stack) {
        memory(cmd, stack,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR
                        | KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR
                        | KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_SHADER_READ_BIT_KHR);
    }

    /** Display / debug compute write -> copy to Minecraft's main target. */
    public static void computeToTransferRead(VkCommandBuffer cmd, MemoryStack stack) {
        memory(cmd, stack,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_TRANSFER_READ_BIT_KHR);
    }

    /** Copy into Minecraft's main target -> downstream graphics/compute/transfer passes. */
    public static void transferToAllDownstream(VkCommandBuffer cmd, MemoryStack stack) {
        memory(cmd, stack,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_ALL_GRAPHICS_BIT_KHR
                        | KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR
                        | KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_COLOR_ATTACHMENT_READ_BIT_KHR
                        | KHRSynchronization2.VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT_KHR
                        | KHRSynchronization2.VK_ACCESS_2_SHADER_READ_BIT_KHR
                        | KHRSynchronization2.VK_ACCESS_2_TRANSFER_READ_BIT_KHR);
    }

    /** Rasterized hand attachments + prior RT/compute/transfer writes -> HDR hand composite and FG guide compute. */
    public static void handRasterAndGuidesToCompute(VkCommandBuffer cmd, MemoryStack stack) {
        memory(cmd, stack,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_ALL_GRAPHICS_BIT_KHR
                        | KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR
                        | KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR
                        | KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT_KHR
                        | KHRSynchronization2.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT_KHR
                        | KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR
                        | KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_SHADER_READ_BIT_KHR
                        | KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR);
    }

    /** FG hand guide / HDR hand composite compute writes -> downstream hudless capture and DLSS-FG reads. */
    public static void computeToComputeAndTransfer(VkCommandBuffer cmd, MemoryStack stack) {
        memory(cmd, stack,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR,
                KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR
                        | KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                KHRSynchronization2.VK_ACCESS_2_SHADER_READ_BIT_KHR
                        | KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR
                        | KHRSynchronization2.VK_ACCESS_2_TRANSFER_READ_BIT_KHR);
    }
}
