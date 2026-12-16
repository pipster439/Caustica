package dev.comfyfluffy.caustica.rt;

import com.mojang.blaze3d.vulkan.VulkanCommandEncoder;
import com.mojang.blaze3d.vulkan.VulkanDevice;

import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.rt.accel.RtImage;
import dev.comfyfluffy.caustica.rt.pipeline.RtDlssFg;

import it.unimi.dsi.fastutil.longs.LongList;

import net.minecraft.client.Minecraft;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRSurface;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkImageBlit;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;
import org.lwjgl.vulkan.VkMemoryBarrier2;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkSemaphoreCreateInfo;

import java.nio.IntBuffer;
import java.nio.LongBuffer;

/**
 * DLSS Frame Generation present engine. Shows more than one image per rendered frame: the
 * generated frame(s), then the real frame.
 *
 * <p>It hooks Minecraft's frame tail (Minecraft.java: {@code blitFromTexture} → {@code encoder.submit()} →
 * {@code present()}). At {@code blitFromTexture} TAIL it acquires extra swapchain image(s) and records a
 * Y-flipped blit into <em>Minecraft's own command encoder</em> (the persistent singleton), so MC's
 * once-per-frame {@code submit()} flushes our work in the same {@code vkQueueSubmit} that signals the real
 * frame — this is what makes our present semaphores actually get signaled (the deferred-submit model is why
 * a self-contained present here failed validation). Then at {@code present()} HEAD we present the extra
 * image(s) before MC presents the real one, giving display order generated-then-real.
 *
 * <p>The generated frame is {@link RtDlssFg}'s real DLSSG-interpolated output (via
 * {@link RtComposite#fgInterpolate}); when there's simply no captured RT frame this tick (menu/loading/
 * transition — routine) it falls back to duplicating the real frame for just that one frame (see
 * {@code interpFallbackDuplicate} in the present-rate log), but a genuine FG failure is fatal (see that
 * method's docs) rather than silently duplicating forever. Called from both present paths — the normal SDR
 * {@code blitFromTexture} TAIL, and (via {@code hdrBackbuffer=true}) explicitly from inside the HDR present
 * hook, since the HDR/PQ path cancels {@code blitFromTexture} at HEAD and never reaches the TAIL inject.
 * Gated by {@code caustica.rt.fg} (default off).
 */
public final class RtFramePresenter {
    public static final RtFramePresenter INSTANCE = new RtFramePresenter();

    /** Maximum swapchain image count needed for 4x MFG (1 real + 3 generated + 1 display scanout). */
    public static final int REQUIRED_SWAPCHAIN_MIN_IMAGE_COUNT = 1 + RtDlssFg.MAX_MULTI_FRAME_COUNT + 1;

    private static final long ACQUIRE_TIMEOUT_NS = 1_000_000_000L;

    private static final long LOG_INTERVAL_NS = 1_000_000_000L;
    private static final long IMMEDIATE_PACE_MIN_GAP_NS = 250_000L;
    private static final long IMMEDIATE_PACE_MAX_STEP_NS = 1_500_000L;

    /**
     * Minimum swapchain images needed for the active frame-generation setting. When FG is disabled
     * returns {@code 0} so the surface keeps its native low-latency image count instead of queuing
     * 5+ buffers; when FG is enabled returns {@code 1 (real) + generatedCount + 1 (scanout)}.
     */
    public static int requiredSwapchainMinImageCount(boolean fgEnabled, int multiFrameCount) {
        if (!fgEnabled) {
            return 0;
        }
        int clamped = Math.clamp(multiFrameCount, 1, RtDlssFg.MAX_MULTI_FRAME_COUNT);
        return 1 + clamped + 1;
    }

    /**
     * Resolve the lowest-latency swapchain present mode compatible with the user's VSync preference
     * and the surface's advertised modes. When FG is off, preserves {@code requestedMode}. When FG
     * is on:
     * <ul>
     *   <li>VSync on ({@code FIFO}): prefers {@code FIFO_RELAXED} when supported to prevent
     *       double-vblank stalls on late frames, otherwise keeps {@code FIFO}.</li>
     *   <li>VSync off ({@code IMMEDIATE}/{@code MAILBOX}): prefers {@code IMMEDIATE} (with
     *       inter-present pacing) instead of forcing strict 60Hz/refresh-locked {@code FIFO},
     *       falling back to {@code FIFO_RELAXED} or {@code FIFO} only if {@code IMMEDIATE} is
     *       unsupported.</li>
     * </ul>
     */
    public static int selectSwapchainPresentMode(boolean fgEnabled, int requestedMode, int[] supportedModes) {
        if (!fgEnabled) {
            return requestedMode;
        }
        if (requestedMode == KHRSurface.VK_PRESENT_MODE_FIFO_KHR
                || requestedMode == KHRSurface.VK_PRESENT_MODE_FIFO_RELAXED_KHR) {
            if (containsMode(supportedModes, KHRSurface.VK_PRESENT_MODE_FIFO_RELAXED_KHR)) {
                return KHRSurface.VK_PRESENT_MODE_FIFO_RELAXED_KHR;
            }
            return KHRSurface.VK_PRESENT_MODE_FIFO_KHR;
        }
        if (containsMode(supportedModes, KHRSurface.VK_PRESENT_MODE_IMMEDIATE_KHR)) {
            return KHRSurface.VK_PRESENT_MODE_IMMEDIATE_KHR;
        }
        if (containsMode(supportedModes, KHRSurface.VK_PRESENT_MODE_FIFO_RELAXED_KHR)) {
            return KHRSurface.VK_PRESENT_MODE_FIFO_RELAXED_KHR;
        }
        return KHRSurface.VK_PRESENT_MODE_FIFO_KHR;
    }

    private static boolean containsMode(int[] modes, int target) {
        if (modes == null) {
            return false;
        }
        for (int mode : modes) {
            if (mode == target) {
                return true;
            }
        }
        return false;
    }

    private long[] acquireSemaphores = new long[0];
    private int acquireCursor;
    private boolean failed;
    private boolean loggedCapacityClamp;
    private int activePresentMode = KHRSurface.VK_PRESENT_MODE_FIFO_KHR;
    private long lastFlushNanos;
    private long emaFrameIntervalNs = 16_666_667L;

    // Frames acquired + recorded this frame, awaiting present at present() HEAD (after MC's submit flush).
    private int[] pendingImageIndex = new int[0];
    private long[] pendingPresentSem = new long[0];
    private int pendingCount;

    // Present-rate diagnostics: real vs generated vkQueuePresentKHR calls per second, independent of MC's own
    // fps counter (which only counts rendered/simulated frames, not our extra presents).
    private long logWindowStartNs;
    private int realFramesInWindow;
    private int generatedFramesInWindow;
    private int interpOkInWindow;
    private int interpFallbackInWindow;

    private RtFramePresenter() {
    }

    /** Record the live swapchain present mode configured by {@code VulkanGpuSurfaceMixin}. */
    public void setActivePresentMode(int presentMode) {
        this.activePresentMode = presentMode;
    }

    public int activePresentMode() {
        return activePresentMode;
    }

    /** Whether FG extra-present should run this frame (enabled, available, in a world). */
    public boolean isActive() {
        return !failed && RtDlssFg.enabled() && RtDlssFg.INSTANCE.isAvailable()
                && Minecraft.getInstance().level != null;
    }

    /**
     * Acquire {@code generatedCount} extra swapchain images and record a Y-flipped blit of {@code srcImage}
     * (the final rendered frame, GENERAL layout) into each, using Minecraft's command encoder {@code enc} so
     * the work rides MC's next {@code submit()}. The presents happen later in {@link #flushPendingPresents}.
     * Blits DLSSG's real interpolated output per generated frame, or a duplicate of the real frame when RT
     * simply isn't producing frames this tick (routine). A genuine DLSSG failure latches FG off for the
     * session — see {@link RtComposite#fgInterpolate}.
     *
     * @param hdrBackbuffer whether {@code backbufferView}/{@code srcImage} is the PQ HDR backbuffer
     *     ({@link RtComposite#hdrBackbufferView()}, already UI-composited) rather than the SDR main target —
     *     selects DLSSG's HDR backbuffer format/flag in {@link RtComposite#fgInterpolate}.
     * @param swapchainFormat the live swapchain image {@code VkFormat}, passed to DLSSG as
     *     {@code NativeBackbufferFormat}.
     */
    public void prepareExtraFrames(VulkanCommandEncoder enc, VulkanDevice device, long swapchain,
            LongList swapchainImages, long[] presentSemaphores, int swapW, int swapH,
            long backbufferView, long srcImage, int srcW, int srcH, int generatedCount, boolean hdrBackbuffer,
            int swapchainFormat) {
        pendingCount = 0;
        if (failed || swapchain == 0L || srcImage == 0L || generatedCount <= 0) {
            return;
        }
        try {
            // Never acquire more images than the swapchain can hand out while Minecraft holds the real
            // image; a short swapchain would otherwise stall until the acquire timeout.
            int capacityLimitedCount = Math.min(generatedCount, Math.max(0, swapchainImages.size() - 1));
            if (capacityLimitedCount < generatedCount && !loggedCapacityClamp) {
                loggedCapacityClamp = true;
                CausticaMod.LOGGER.warn(
                        "DLSS-FG: swapchain has {} images, limiting generated frames from {} to {} this frame "
                                + "(recreate the swapchain for full {}x)",
                        swapchainImages.size(), generatedCount, capacityLimitedCount,
                        RtDlssFg.INSTANCE.maxMultiplier());
            }
            if (capacityLimitedCount <= 0) {
                return;
            }
            ensureCapacity(device, Math.max(16, swapchainImages.size() * 3), capacityLimitedCount);
            for (int i = 0; i < capacityLimitedCount; i++) {
                // null = no captured RT frame this tick (menu/loading/transition — routine, not a bug): fall
                // back to duplicating the real frame for just this one frame. A genuine FG failure instead
                // throws, caught below, which disables FG for the session.
                RtImage interp = RtComposite.INSTANCE.fgInterpolate(enc, backbufferView, srcImage,
                        swapW, swapH, i + 1, capacityLimitedCount, hdrBackbuffer, swapchainFormat);
                if (interp != null) {
                    interpOkInWindow++;
                } else {
                    interpFallbackInWindow++;
                    // No DLSSG evaluation happened this frame; reset temporal history before the next eval.
                    RtComposite.INSTANCE.requestFgReset();
                }
                long blitSrc = interp != null ? interp.image : srcImage;
                int copyW = Math.min(swapW, interp != null ? interp.width : srcW);
                int copyH = Math.min(swapH, interp != null ? interp.height : srcH);

                long acquireSem = acquireSemaphores[acquireCursor];
                acquireCursor = (acquireCursor + 1) % acquireSemaphores.length;

                int imageIndex;
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    IntBuffer pIndex = stack.callocInt(1);
                    int r = KHRSwapchain.vkAcquireNextImageKHR(device.vkDevice(), swapchain, ACQUIRE_TIMEOUT_NS, acquireSem, 0L, pIndex);
                    if (r != VK10.VK_SUCCESS && r != 1000001003 /* SUBOPTIMAL */) {
                        // Interrupted or skipped a multi-frame sequence; force a reset on the next evaluation pair.
                        RtComposite.INSTANCE.requestFgReset();
                        CausticaMod.LOGGER.warn(
                                "DLSS-FG: extra-image acquire failed for frame {}: result={} (presenting {} recorded frame(s))",
                                i + 1, r, pendingCount);
                        return; // out-of-date/timeout: present what we have, let MC recover
                    }
                    imageIndex = pIndex.get(0);
                }
                long dstImage = swapchainImages.getLong(imageIndex);
                long presentSem = presentSemaphores[imageIndex];
                recordBlit(enc, blitSrc, dstImage, copyW, copyH, acquireSem, presentSem);

                pendingImageIndex[pendingCount] = imageIndex;
                pendingPresentSem[pendingCount] = presentSem;
                pendingCount++;
            }
        } catch (Throwable t) {
            failed = true;
            pendingCount = 0;
            CausticaMod.LOGGER.error("DLSS-FG present-record failed; frame generation disabled", t);
        }
    }

    /**
     * Present the frames acquired in {@link #prepareExtraFrames} (call at {@code present()} HEAD, after MC's
     * {@code submit()} has flushed — so the present semaphores are signaled — and before MC presents the real
     * frame, giving generated-then-real order).
     */
    public void flushPendingPresents(VulkanDevice device, long swapchain, VkQueue presentQueue) {
        int presentedThisFrame = 0;
        if (swapchain == 0L) {
            pendingCount = 0;
            return;
        }
        long now = System.nanoTime();
        if (lastFlushNanos != 0L) {
            long dt = now - lastFlushNanos;
            if (dt >= 1_000_000L && dt <= 200_000_000L) {
                emaFrameIntervalNs = (emaFrameIntervalNs * 7L + dt) / 8L;
            }
        }
        lastFlushNanos = now;

        if (!failed && pendingCount != 0) {
            boolean paceImmediate = activePresentMode == KHRSurface.VK_PRESENT_MODE_IMMEDIATE_KHR;
            long paceStepNs = paceImmediate
                    ? Math.min(emaFrameIntervalNs / (pendingCount + 1L), IMMEDIATE_PACE_MAX_STEP_NS)
                    : 0L;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                for (int i = 0; i < pendingCount; i++) {
                    VkPresentInfoKHR present = VkPresentInfoKHR.calloc(stack).sType$Default();
                    present.pWaitSemaphores(stack.longs(pendingPresentSem[i]));
                    present.swapchainCount(1);
                    present.pSwapchains(stack.longs(swapchain));
                    present.pImageIndices(stack.ints(pendingImageIndex[i]));
                    RtReflex.INSTANCE.presentWithMarkers(presentQueue, device.vkDevice(), swapchain, present, false);
                    presentedThisFrame++;
                    if (paceStepNs >= IMMEDIATE_PACE_MIN_GAP_NS) {
                        java.util.concurrent.locks.LockSupport.parkNanos(paceStepNs);
                    }
                }
            } catch (Throwable t) {
                failed = true;
                CausticaMod.LOGGER.error("DLSS-FG present failed; frame generation disabled", t);
            } finally {
                pendingCount = 0;
            }
        }
        if (RtDlssFg.enabled()) {
            logPresentRate(presentedThisFrame);
        }
    }

    /**
     * Tracks real vs generated {@code vkQueuePresentKHR} calls per second, separate from MC's own fps
     * counter — that counter only reflects simulated/rendered frames (blitFromTexture calls), so it would
     * not show an increase from FG's extra presents even if the display is genuinely receiving more frames.
     * Logged only when {@code caustica.rt.fg} is enabled.
     */
    private void logPresentRate(int generatedThisFrame) {
        realFramesInWindow++;
        generatedFramesInWindow += generatedThisFrame;
        long now = System.nanoTime();
        if (logWindowStartNs == 0L) {
            logWindowStartNs = now;
            return;
        }
        long elapsed = now - logWindowStartNs;
        if (elapsed < LOG_INTERVAL_NS) {
            return;
        }
        double seconds = elapsed / 1.0e9;
        double realFps = realFramesInWindow / seconds;
        double totalFps = (realFramesInWindow + generatedFramesInWindow) / seconds;
        CausticaMod.LOGGER.info(
                "[FG present-rate] real={} gen={} realFps={} totalPresentFps={} multiFrameCount={} "
                        + "(requested {}, driverMax {}) interpOk={} interpFallbackDuplicate={}",
                realFramesInWindow, generatedFramesInWindow,
                String.format("%.1f", realFps), String.format("%.1f", totalFps),
                RtDlssFg.INSTANCE.effectiveMultiFrameCount(),
                RtDlssFg.INSTANCE.requestedMultiFrameCount(), RtDlssFg.INSTANCE.multiFrameCountMax(),
                interpOkInWindow, interpFallbackInWindow);
        logWindowStartNs = now;
        realFramesInWindow = 0;
        generatedFramesInWindow = 0;
        interpOkInWindow = 0;
        interpFallbackInWindow = 0;
    }

    private void recordBlit(VulkanCommandEncoder enc, long srcImage, long dstImage, int copyW, int copyH,
            long acquireSem, long presentSem) {
        VkCommandBuffer cmd = enc.allocateAndBeginTransientCommandBuffer();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            // Swapchain UNDEFINED -> TRANSFER_DST (stage/access values mirror MC's blitFromTexture).
            VkImageMemoryBarrier2.Buffer toDst = VkImageMemoryBarrier2.calloc(1, stack).sType$Default();
            toDst.get(0).srcStageMask(0L).srcAccessMask(0L).dstStageMask(4096L).dstAccessMask(4096L)
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                    .srcQueueFamilyIndex(-1).dstQueueFamilyIndex(-1).image(dstImage);
            toDst.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
            // Make the source's prior writes visible to the blit read — the world render (duplicate path) or
            // the DLSSG evaluate that wrote the interp image earlier in this same submit (interp path).
            VkMemoryBarrier2.Buffer srcVis = VkMemoryBarrier2.calloc(1, stack).sType$Default();
            srcVis.get(0).srcStageMask(65536L).srcAccessMask(65536L).dstStageMask(4096L).dstAccessMask(2048L);
            VkDependencyInfo dep1 = VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(toDst).pMemoryBarriers(srcVis);
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dep1);

            // Blit final frame (GENERAL) -> swapchain (TRANSFER_DST), Y-flipped like vanilla.
            VkImageBlit.Buffer region = VkImageBlit.calloc(1, stack);
            region.get(0).srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
            region.get(0).dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
            region.get(0).srcOffsets(1).set(copyW, copyH, 1); // srcOffsets[0] = (0,0,0) from calloc
            region.get(0).dstOffsets(0).set(0, copyH, 0);
            region.get(0).dstOffsets(1).set(copyW, 0, 1);
            VK10.vkCmdBlitImage(cmd, srcImage, VK10.VK_IMAGE_LAYOUT_GENERAL, dstImage,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region, VK10.VK_FILTER_NEAREST);

            // Swapchain TRANSFER_DST -> PRESENT_SRC_KHR (1000001002).
            VkImageMemoryBarrier2.Buffer toPresent = VkImageMemoryBarrier2.calloc(1, stack).sType$Default();
            toPresent.get(0).srcStageMask(4096L).srcAccessMask(4096L).dstStageMask(65536L).dstAccessMask(0L)
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL).newLayout(1000001002)
                    .srcQueueFamilyIndex(-1).dstQueueFamilyIndex(-1).image(dstImage);
            toPresent.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
            VkMemoryBarrier2.Buffer mem2 = VkMemoryBarrier2.calloc(1, stack).sType$Default();
            mem2.get(0).srcStageMask(4096L).srcAccessMask(2048L).dstStageMask(65536L).dstAccessMask(98304L);
            VkDependencyInfo dep2 = VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(toPresent).pMemoryBarriers(mem2);
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dep2);
        }
        if (VK10.vkEndCommandBuffer(cmd) != VK10.VK_SUCCESS) {
            throw new IllegalStateException("vkEndCommandBuffer(fg blit) failed");
        }
        // Register on MC's encoder (same order as MC's blitFromTexture): wait on the acquire, run the blit,
        // signal the image's present semaphore. MC's once-per-frame submit() flushes this in one
        // vkQueueSubmit, which is what actually signals presentSem (deferred-submit model).
        enc.waitSemaphore(acquireSem, 0L, 65536L);
        enc.execute(cmd);
        enc.signalSemaphore(presentSem, 0L, 4096L);
    }

    private void ensureCapacity(VulkanDevice device, int semaphoreCount, int generatedCount) {
        if (pendingImageIndex.length < generatedCount) {
            pendingImageIndex = new int[generatedCount];
            pendingPresentSem = new long[generatedCount];
        }
        if (acquireSemaphores.length >= semaphoreCount) {
            return;
        }
        destroySemaphores(device);
        acquireSemaphores = new long[semaphoreCount];
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSemaphoreCreateInfo sci = VkSemaphoreCreateInfo.calloc(stack).sType$Default();
            LongBuffer p = stack.mallocLong(1);
            for (int i = 0; i < semaphoreCount; i++) {
                if (VK10.vkCreateSemaphore(device.vkDevice(), sci, null, p) != VK10.VK_SUCCESS) {
                    throw new IllegalStateException("vkCreateSemaphore(fg acquire) failed");
                }
                acquireSemaphores[i] = p.get(0);
            }
        }
        acquireCursor = 0;
    }

    private void destroySemaphores(VulkanDevice device) {
        if (device != null) {
            for (long sem : acquireSemaphores) {
                if (sem != 0L) {
                    VK10.vkDestroySemaphore(device.vkDevice(), sem, null);
                }
            }
        }
        acquireSemaphores = new long[0];
        acquireCursor = 0;
    }

    /** Destroy acquire semaphores and reset per-session present state (device teardown). */
    public void destroy(VulkanDevice device) {
        destroySemaphores(device);
        pendingImageIndex = new int[0];
        pendingPresentSem = new long[0];
        pendingCount = 0;
        failed = false;
        loggedCapacityClamp = false;
        activePresentMode = KHRSurface.VK_PRESENT_MODE_FIFO_KHR;
        lastFlushNanos = 0L;
        emaFrameIntervalNs = 16_666_667L;
        logWindowStartNs = 0L;
        realFramesInWindow = 0;
        generatedFramesInWindow = 0;
        interpOkInWindow = 0;
        interpFallbackInWindow = 0;
    }
}
