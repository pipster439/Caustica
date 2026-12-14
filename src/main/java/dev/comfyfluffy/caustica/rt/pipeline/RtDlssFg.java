package dev.comfyfluffy.caustica.rt.pipeline;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vulkan.VulkanDevice;

import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.mixin.GpuDeviceAccessor;
import dev.comfyfluffy.caustica.ngx.NgxLibrary;
import dev.comfyfluffy.caustica.ngx.NgxRuntime;

import org.joml.Matrix4fc;
import org.lwjgl.vulkan.VK10;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * DLSS Frame Generation (DLSSG) backend. Shares the NGX instance with DLSS-RR via {@link NgxRuntime};
 * owns only the DLSSG feature handle. Gated by {@code caustica.rt.fg} (default off) and
 * hardware/driver support. Supports DLSS-MFG up to 4x (three generated frames per rendered frame)
 * bounded by the driver's {@code DLSSG.MultiFrameCountMax} capability.
 */
public final class RtDlssFg {
    public static final RtDlssFg INSTANCE = new RtDlssFg();

    /** Driver-reported maximum generated-frame count supported by DLSS-MFG (3 = 4x). */
    public static final int MAX_MULTI_FRAME_COUNT = 3;

    public static boolean enabled() {
        return CausticaConfig.Rt.Fg.ENABLED.value();
    }

    /**
     * Clamp the configured generated-frame count (1 = 2x, 2 = 3x, 3 = 4x) to what the driver/driver DLL
     * supports. Unknown (0/unset/negative) max falls back to single-frame 2x; values above the 4x limit
     * are clamped to 3 generated frames.
     */
    public static int clampMultiFrameCount(int requested, int driverMax) {
        int max = supportedMultiFrameCountFor(driverMax);
        return Math.clamp(requested, 1, max);
    }

    /** Maximum multiplier (2x..4x) for a driver-reported max generated-frame count. */
    public static int maxMultiplierFor(int driverMax) {
        return supportedMultiFrameCountFor(driverMax) + 1;
    }

    private static int supportedMultiFrameCountFor(int driverMax) {
        return driverMax > 0 ? Math.min(driverMax, MAX_MULTI_FRAME_COUNT) : 1;
    }

    /**
     * Resolve the DLSSG {@code NativeBackbufferFormat} from the live swapchain image format.
     * Falls back to the internal backbuffer image format only when the surface format is undefined
     * or unavailable.
     */
    public static int resolveNativeBackbufferFormat(int swapchainFormat, int fallbackImageFormat) {
        return swapchainFormat > 0 ? swapchainFormat : fallbackImageFormat;
    }

    private NgxLibrary lib;
    private MemorySegment feature = MemorySegment.NULL;
    private boolean initialized;
    private boolean failed;
    private boolean probed;
    private boolean available;
    private int multiFrameCountMax;

    private int featureWidth = -1;
    private int featureHeight = -1;
    private int featureRenderWidth = -1;
    private int featureRenderHeight = -1;
    private int featureNativeBackbufferFormat = Integer.MIN_VALUE;
    private int featureMultiFrameCount = -1;

    private RtDlssFg() {
    }

    public boolean isAvailable() {
        return available;
    }

    /** Driver-reported maximum multi-frame-generation count (3 = 4x); 0 until probed/unknown. */
    public int multiFrameCountMax() {
        return multiFrameCountMax;
    }

    /** Requested generated-frame count from config (1 = 2x, 2 = 3x, 3 = 4x). */
    public int requestedMultiFrameCount() {
        return CausticaConfig.Rt.Fg.MULTI_FRAME_COUNT.value();
    }

    /** Effective generated-frame count supported by this driver (1 = 2x minimum). */
    public int maxSupportedMultiFrameCount() {
        return available ? supportedMultiFrameCountFor(multiFrameCountMax) : 1;
    }

    /** Maximum UI multiplier (2x..4x) supported by this driver. */
    public int maxMultiplier() {
        return maxSupportedMultiFrameCount() + 1;
    }

    /** Requested generated-frame count clamped to the driver maximum (>=1). */
    public int effectiveMultiFrameCount() {
        if (!available) {
            return 1;
        }
        return clampMultiFrameCount(requestedMultiFrameCount(), multiFrameCountMax);
    }

    public boolean isReady() {
        return initialized && !failed && !isNull(feature);
    }

    /** Whether a live feature already matches these dimensions/format/multi-frame configuration. */
    public boolean featureReadyFor(int width, int height, int renderWidth, int renderHeight,
            int nativeBackbufferFormat, int multiFrameCount) {
        return isReady() && featureWidth == width && featureHeight == height
                && featureRenderWidth == renderWidth && featureRenderHeight == renderHeight
                && featureNativeBackbufferFormat == nativeBackbufferFormat
                && featureMultiFrameCount == clampMultiFrameCount(multiFrameCount, multiFrameCountMax);
    }

    /**
     * Probe DLSSG availability once (after NGX is up) and log the result + MFG cap. Safe to call every tick
     * (or while building UI options); no-op after the first successful probe. Needs no command buffer.
     */
    public void probeAvailabilityOnce() {
        if (probed || failed) {
            return;
        }
        VulkanDevice device = currentVulkanDevice();
        if (device == null) {
            return;
        }
        NgxLibrary l = NgxRuntime.INSTANCE.acquire(device);
        if (l == null) {
            return; // NGX not up yet; try again next tick
        }
        probed = true;
        lib = l;
        if (!l.hasDlssg()) {
            CausticaMod.LOGGER.warn("DLSS-FG: loaded ngxshim.dll has no DLSSG ABI — rebuild the shim "
                    + "(cmake --build native/ngx_shim/build --config Release)");
            return;
        }
        available = l.dlssgAvailable();
        multiFrameCountMax = l.dlssgMultiFrameCountMax();
        int requested = requestedMultiFrameCount();
        int effective = effectiveMultiFrameCount();
        if (available && multiFrameCountMax <= 0) {
            CausticaMod.LOGGER.warn(
                    "DLSS-FG: driver reported unknown multi-frame max (0); falling back to 2x "
                            + "(configured {} ({}x), using {} ({}x))",
                    requested, requested + 1, effective, effective + 1);
        } else if (available && requested > maxSupportedMultiFrameCount()) {
            CausticaMod.LOGGER.warn(
                    "DLSS-FG: configured multi-frame count {} ({}x) exceeds driver max {} ({}x); using {} ({}x)",
                    requested, requested + 1, multiFrameCountMax, maxMultiplier(), effective, effective + 1);
        }
        CausticaMod.LOGGER.info(
                "DLSS Frame Generation available: {} (driver multi-frame max {} -> max {}x; requested {} -> effective {} ({}x))",
                available, multiFrameCountMax, maxMultiplier(), requested, effective, effective + 1);
    }

    /**
     * Ensure a DLSSG feature exists for the given backbuffer/render size, actual swapchain image
     * format ({@code NativeBackbufferFormat}), and generated-frame count, creating it into the
     * supplied recording command buffer. Recreates the feature when any create-time setting changes
     * so hot config or swapchain format updates reset cleanly. Returns false (and disables itself)
     * on failure.
     */
    public boolean ensureFeature(long cmd, int width, int height, int renderWidth, int renderHeight,
            int nativeBackbufferFormat, int multiFrameCount) {
        if (!enabled() || failed) {
            return false;
        }
        VulkanDevice device = currentVulkanDevice();
        if (device == null) {
            return false;
        }
        try {
            if (lib == null) {
                lib = NgxRuntime.INSTANCE.acquire(device);
            }
            if (lib == null || !lib.hasDlssg()) {
                throw new IllegalStateException("NGX/DLSSG unavailable; cannot create FG feature");
            }
            if (!probed) {
                probeAvailabilityOnce();
            }
            if (!available) {
                throw new IllegalStateException("DLSS Frame Generation is not available on this system");
            }
            int resolvedFormat = nativeBackbufferFormat > 0
                    ? nativeBackbufferFormat : VK10.VK_FORMAT_R8G8B8A8_UNORM;
            int clampedCount = clampMultiFrameCount(multiFrameCount, multiFrameCountMax);
            if (!featureReadyFor(width, height, renderWidth, renderHeight, resolvedFormat, clampedCount)) {
                releaseFeature(device);
                feature = lib.createDlssg(cmd, width, height, renderWidth, renderHeight, resolvedFormat);
                if (isNull(feature)) {
                    throw new IllegalStateException("ngxshim_create_dlssg failed: last=0x"
                            + Integer.toHexString(lib.lastResult()));
                }
                featureWidth = width;
                featureHeight = height;
                featureRenderWidth = renderWidth;
                featureRenderHeight = renderHeight;
                featureNativeBackbufferFormat = resolvedFormat;
                featureMultiFrameCount = clampedCount;
                initialized = true;
                CausticaMod.LOGGER.info(
                        "DLSS-FG feature created: {}x{} (render {}x{}, nativeSwapchainFormat {}, multiFrameCount {} ({}x), driver max {})",
                        width, height, renderWidth, renderHeight, resolvedFormat,
                        clampedCount, clampedCount + 1, multiFrameCountMax);
            }
            return true;
        } catch (Throwable t) {
            failed = true;
            CausticaMod.LOGGER.error("DLSS-FG setup failed; frame generation disabled", t);
            return false;
        }
    }

    /**
     * Record one DLSSG evaluation: generate interpolated frame {@code multiFrameIndex} of
     * {@code multiFrameCount} from the final {@code backbuffer} + HW {@code depth} + {@code mvec} into
     * {@code outputInterp}. {@code hudless} and {@code ui} are optional (pass 0 handles to skip), same as
     * {@code outputReal}. Matrices are jitter-free (NGX left-multiply layout); pass {@code null} to leave
     * one out. Camera vectors are world-space unit vectors and cameraFOV is radians.
     * Returns false on failure.
     */
    public boolean evaluate(long cmd,
            long backbufferView, long backbufferImage, int backbufferFormat,
            long depthView, long depthImage, int depthFormat,
            long mvecView, long mvecImage, int mvecFormat,
            long hudlessView, long hudlessImage, int hudlessFormat,
            long uiView, long uiImage, int uiFormat,
            long outputInterpView, long outputInterpImage, int outputInterpFormat,
            int width, int height, int mvecDepthWidth, int mvecDepthHeight,
            int multiFrameCount, int multiFrameIndex, float mvScaleX, float mvScaleY,
            boolean depthInverted, boolean colorBuffersHDR, boolean cameraMotionIncluded, boolean reset,
            long backbufferFrameId,
            Matrix4fc cameraViewToClip, Matrix4fc clipToCameraView,
            Matrix4fc clipToPrevClip, Matrix4fc prevClipToClip,
            float cameraPosX, float cameraPosY, float cameraPosZ,
            float cameraUpX, float cameraUpY, float cameraUpZ,
            float cameraRightX, float cameraRightY, float cameraRightZ,
            float cameraFwdX, float cameraFwdY, float cameraFwdZ,
            float cameraNear, float cameraFar, float cameraFovRadians, float cameraAspectRatio) {
        if (!isReady()) {
            return false;
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment viewToClip = matrixSegment(arena, cameraViewToClip);
            MemorySegment clipToView = matrixSegment(arena, clipToCameraView);
            MemorySegment clipToPrev = matrixSegment(arena, clipToPrevClip);
            MemorySegment prevToClip = matrixSegment(arena, prevClipToClip);
            MemorySegment cameraParams = arena.allocate(ValueLayout.JAVA_FLOAT, 16);
            setFloat(cameraParams, 0, cameraPosX);
            setFloat(cameraParams, 1, cameraPosY);
            setFloat(cameraParams, 2, cameraPosZ);
            setFloat(cameraParams, 3, cameraUpX);
            setFloat(cameraParams, 4, cameraUpY);
            setFloat(cameraParams, 5, cameraUpZ);
            setFloat(cameraParams, 6, cameraRightX);
            setFloat(cameraParams, 7, cameraRightY);
            setFloat(cameraParams, 8, cameraRightZ);
            setFloat(cameraParams, 9, cameraFwdX);
            setFloat(cameraParams, 10, cameraFwdY);
            setFloat(cameraParams, 11, cameraFwdZ);
            setFloat(cameraParams, 12, cameraNear);
            setFloat(cameraParams, 13, cameraFar);
            setFloat(cameraParams, 14, cameraFovRadians);
            setFloat(cameraParams, 15, cameraAspectRatio);
            int rc = lib.evaluateDlssg(cmd, feature,
                    backbufferView, backbufferImage, backbufferFormat,
                    depthView, depthImage, depthFormat,
                    mvecView, mvecImage, mvecFormat,
                    hudlessView, hudlessImage, hudlessFormat,
                    uiView, uiImage, uiFormat,
                    outputInterpView, outputInterpImage, outputInterpFormat,
                    0L, 0L, 0, // outputReal (skip; MC presents the real frame itself)
                    width, height, mvecDepthWidth, mvecDepthHeight,
                    multiFrameCount, multiFrameIndex, mvScaleX, mvScaleY,
                    depthInverted ? 1 : 0, colorBuffersHDR ? 1 : 0, cameraMotionIncluded ? 1 : 0, reset ? 1 : 0,
                    viewToClip, clipToView, clipToPrev, prevToClip, cameraParams, backbufferFrameId);
            if (NgxRuntime.ngxFailed(rc)) {
                throw new IllegalStateException("ngxshim_evaluate_dlssg failed: 0x" + Integer.toHexString(rc)
                        + " last=0x" + Integer.toHexString(lib.lastResult())
                        + " count=" + multiFrameCount + " index=" + multiFrameIndex);
            }
            return true;
        } catch (Throwable t) {
            failed = true;
            CausticaMod.LOGGER.error("DLSS-FG evaluate failed; frame generation disabled", t);
            return false;
        }
    }

    private static void setFloat(MemorySegment seg, long index, float value) {
        seg.setAtIndex(ValueLayout.JAVA_FLOAT, index, value);
    }

    /** Format a JOML matrix into NGX left-multiply (row-major) layout, or NULL for a null matrix. */
    private static MemorySegment matrixSegment(Arena arena, Matrix4fc m) {
        if (m == null) {
            return MemorySegment.NULL;
        }
        MemorySegment seg = arena.allocate(ValueLayout.JAVA_FLOAT, 16);
        seg.setAtIndex(ValueLayout.JAVA_FLOAT, 0, m.m00());
        seg.setAtIndex(ValueLayout.JAVA_FLOAT, 1, m.m01());
        seg.setAtIndex(ValueLayout.JAVA_FLOAT, 2, m.m02());
        seg.setAtIndex(ValueLayout.JAVA_FLOAT, 3, m.m03());
        seg.setAtIndex(ValueLayout.JAVA_FLOAT, 4, m.m10());
        seg.setAtIndex(ValueLayout.JAVA_FLOAT, 5, m.m11());
        seg.setAtIndex(ValueLayout.JAVA_FLOAT, 6, m.m12());
        seg.setAtIndex(ValueLayout.JAVA_FLOAT, 7, m.m13());
        seg.setAtIndex(ValueLayout.JAVA_FLOAT, 8, m.m20());
        seg.setAtIndex(ValueLayout.JAVA_FLOAT, 9, m.m21());
        seg.setAtIndex(ValueLayout.JAVA_FLOAT, 10, m.m22());
        seg.setAtIndex(ValueLayout.JAVA_FLOAT, 11, m.m23());
        seg.setAtIndex(ValueLayout.JAVA_FLOAT, 12, m.m30());
        seg.setAtIndex(ValueLayout.JAVA_FLOAT, 13, m.m31());
        seg.setAtIndex(ValueLayout.JAVA_FLOAT, 14, m.m32());
        seg.setAtIndex(ValueLayout.JAVA_FLOAT, 15, m.m33());
        return seg;
    }

    /** Release the FG feature and reset all probe/failure state for a future device session. */
    public void destroy() {
        VulkanDevice device = currentVulkanDevice();
        try {
            if (lib != null && !isNull(feature)) {
                if (device != null) {
                    releaseFeature(device);
                } else {
                    lib.release(feature);
                }
            }
        } catch (Throwable t) {
            CausticaMod.LOGGER.warn("DLSS-FG feature release failed during destroy", t);
        } finally {
            resetFeatureTracking();
            initialized = false;
            failed = false;
            probed = false;
            available = false;
            multiFrameCountMax = 0;
            lib = null;
        }
    }

    private void releaseFeature(VulkanDevice device) {
        if (lib != null && !isNull(feature)) {
            RtContext ctx = RtContext.currentOrNull();
            if (ctx != null && ctx.device() == device) {
                ctx.waitIdle();
            } else {
                VK10.vkDeviceWaitIdle(device.vkDevice());
            }
            lib.release(feature);
        }
        feature = MemorySegment.NULL;
        resetFeatureTracking();
    }

    private void resetFeatureTracking() {
        feature = MemorySegment.NULL;
        featureWidth = -1;
        featureHeight = -1;
        featureRenderWidth = -1;
        featureRenderHeight = -1;
        featureNativeBackbufferFormat = Integer.MIN_VALUE;
        featureMultiFrameCount = -1;
    }

    private static VulkanDevice currentVulkanDevice() {
        try {
            var gpu = RenderSystem.getDevice();
            if (gpu != null && ((GpuDeviceAccessor) gpu).caustica$getBackend() instanceof VulkanDevice device) {
                return device;
            }
        } catch (Throwable ignored) {
            // Device unavailable (shutdown/tests); callers treat as not ready.
        }
        return null;
    }

    private static boolean isNull(MemorySegment segment) {
        return segment == null || segment.equals(MemorySegment.NULL);
    }
}
