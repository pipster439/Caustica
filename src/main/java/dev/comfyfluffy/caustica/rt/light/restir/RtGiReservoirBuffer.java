package dev.comfyfluffy.caustica.rt.light.restir;

import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtGpuExecutor;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import org.lwjgl.vulkan.VK10;

import java.util.Objects;

/**
 * Ping-pong ReSTIR GI reservoir storage for the first diffuse indirect bounce. Reservoirs run at
 * full render resolution at Medium and High quality (preventing correlated 2x2 half-resolution
 * clusters from turning sparse-light indoor walls into DLSS-RR blotches) and at half render
 * resolution on Low unless full resolution is forced. The shader pass reads the previous frame's
 * finalized reservoirs from one slot and writes this frame's finalized reservoirs into the other;
 * the roles swap every frame. Records are 64 bytes matching the {@code RestirGiReservoir} std430
 * layout in {@code restir_gi.slang}.
 *
 * <p>Both slots carry their own {@link RtGpuExecutor.TrackedGraphicsUse} token so replaced buffers
 * are retired only after their last recorded graphics use completes, covering render-resolution
 * changes, GI quality/resolution changes, feature toggles, and device lifetime.
 */
public final class RtGiReservoirBuffer {
    public static final int RECORD_BYTES = 64;
    public static final int SLOT_COUNT = 2;

    public static final int QUALITY_LOW = 0;
    public static final int QUALITY_MEDIUM = 1;
    public static final int QUALITY_HIGH = 2;
    public static final int MAX_CANDIDATES = 4;

    // Bit layout shared with WorldPushConstants.restirGiConfig / restir_gi.slang.
    public static final int CONFIG_ENABLED = 1;
    public static final int CONFIG_QUALITY_SHIFT = 1;
    public static final int CONFIG_RESET = 1 << 3;
    public static final int CONFIG_FULL_RES = 1 << 4;
    public static final int CONFIG_DISOCLUSION_BOOST = 1 << 5;
    public static final int CONFIG_VISIBILITY_REUSE = 1 << 6;

    private Slot[] slots;
    private int width = -1;
    private int height = -1;
    private int quality = -1;
    private boolean forceFullRes;
    private int writeIndex;
    private boolean active;
    private boolean historyValid;

    /** Per-frame GPU addresses and history-reset state published in the world push constants. */
    public record Frame(long previousAddress, long currentAddress, boolean resetHistory) {
    }

    /**
     * True when a quality-tier or full-resolution override change invalidates temporal history even
     * though the reservoir resolution stayed the same (Low to Medium at half resolution, or
     * Medium with full-res override to High at full resolution).
     */
    public static boolean qualityModeChanged(int previousQuality, boolean previousForceFullRes,
                                             int quality, boolean forceFullRes) {
        if (previousQuality < 0) {
            return true;
        }
        int previous = Math.clamp(previousQuality, QUALITY_LOW, QUALITY_HIGH);
        int current = Math.clamp(quality, QUALITY_LOW, QUALITY_HIGH);
        return previous != current || previousForceFullRes != forceFullRes;
    }

    public static boolean fullResolution(int quality, boolean forceFullRes) {
        int q = Math.clamp(quality, QUALITY_LOW, QUALITY_HIGH);
        return forceFullRes || q >= QUALITY_MEDIUM;
    }

    public static int resolutionWidth(int renderWidth, int quality, boolean forceFullRes) {
        if (renderWidth <= 0) {
            throw new IllegalArgumentException("ReSTIR GI render width must be positive: " + renderWidth);
        }
        return fullResolution(quality, forceFullRes) ? renderWidth : Math.max(1, (renderWidth + 1) / 2);
    }

    public static int resolutionHeight(int renderHeight, int quality, boolean forceFullRes) {
        if (renderHeight <= 0) {
            throw new IllegalArgumentException("ReSTIR GI render height must be positive: " + renderHeight);
        }
        return fullResolution(quality, forceFullRes) ? renderHeight : Math.max(1, (renderHeight + 1) / 2);
    }

    public static long bufferBytes(int width, int height) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("ReSTIR GI reservoir dimensions must be positive: "
                    + width + "x" + height);
        }
        long pixels = Math.multiplyExact((long) width, (long) height);
        return Math.multiplyExact(pixels, (long) RECORD_BYTES);
    }

    public static int candidateCount(int quality) {
        int q = Math.clamp(quality, QUALITY_LOW, QUALITY_HIGH);
        return q == QUALITY_LOW ? 1 : 2;
    }

    public static int spatialRadius(int quality) {
        int q = Math.clamp(quality, QUALITY_LOW, QUALITY_HIGH);
        return q == QUALITY_HIGH ? 2 : 1;
    }

    public static int spatialSamples(int quality) {
        int q = Math.clamp(quality, QUALITY_LOW, QUALITY_HIGH);
        return q == QUALITY_LOW ? 4 : 8;
    }

    public static float reuseStrength(int quality) {
        int q = Math.clamp(quality, QUALITY_LOW, QUALITY_HIGH);
        return q == QUALITY_LOW ? 0.5f : (q == QUALITY_MEDIUM ? 0.75f : 1.0f);
    }

    public static float maxSampleCount(int quality) {
        int q = Math.clamp(quality, QUALITY_LOW, QUALITY_HIGH);
        return q == QUALITY_LOW ? 8.0f : (q == QUALITY_MEDIUM ? 16.0f : 20.0f);
    }

    /**
     * Initial candidate count used when temporal reprojection validation fails. Mirrors the
     * disocclusion boost in {@code restir_gi.slang}: doubles the configured count with a floor of
     * two and a cap of {@value #MAX_CANDIDATES}.
     */
    public static int disocclusionCandidateCount(int candidates) {
        if (candidates <= 0) {
            return 0;
        }
        return Math.min(Math.max(candidates * 2, 2), MAX_CANDIDATES);
    }

    public static int packConfig(boolean enabled, int quality, boolean resetHistory,
                                 boolean forceFullRes, boolean disocclusionBoost,
                                 boolean visibilityReuse) {
        int q = Math.clamp(quality, QUALITY_LOW, QUALITY_HIGH);
        return (enabled ? CONFIG_ENABLED : 0)
                | (q << CONFIG_QUALITY_SHIFT)
                | (resetHistory ? CONFIG_RESET : 0)
                | (forceFullRes ? CONFIG_FULL_RES : 0)
                | (disocclusionBoost ? CONFIG_DISOCLUSION_BOOST : 0)
                | (visibilityReuse ? CONFIG_VISIBILITY_REUSE : 0);
    }

    /**
     * Create or replace the pair of history slots for the current render resolution and feature
     * state. Replaced slots are retired after their last recorded graphics use completes.
     */
    public void ensure(RtContext ctx, int renderWidth, int renderHeight, boolean enabled,
                       int quality, boolean forceFullRes) {
        Objects.requireNonNull(ctx, "ctx");
        if (!enabled || renderWidth <= 0 || renderHeight <= 0) {
            if (slots != null) {
                retireSlots(ctx);
            }
            active = false;
            historyValid = false;
            width = -1;
            height = -1;
            quality = -1;
            forceFullRes = false;
            return;
        }
        int q = Math.clamp(quality, QUALITY_LOW, QUALITY_HIGH);
        int targetWidth = resolutionWidth(renderWidth, q, forceFullRes);
        int targetHeight = resolutionHeight(renderHeight, q, forceFullRes);
        if (slots != null && this.width == targetWidth && this.height == targetHeight) {
            if (qualityModeChanged(this.quality, this.forceFullRes, q, forceFullRes)) {
                historyValid = false;
            }
            this.quality = q;
            this.forceFullRes = forceFullRes;
            active = true;
            return;
        }
        if (slots != null) {
            retireSlots(ctx);
        }
        long bytes = bufferBytes(targetWidth, targetHeight);
        Slot[] created = new Slot[SLOT_COUNT];
        try {
            for (int i = 0; i < SLOT_COUNT; i++) {
                RtBuffer buffer = ctx.createBuffer(bytes, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false,
                        "ReSTIR GI reservoir " + (i == 0 ? "A" : "B") + " "
                                + targetWidth + "x" + targetHeight);
                created[i] = new Slot(buffer);
            }
            slots = created;
            this.width = targetWidth;
            this.height = targetHeight;
            this.quality = q;
            this.forceFullRes = forceFullRes;
            writeIndex = 0;
            active = true;
            historyValid = false;
        } catch (Throwable failure) {
            for (Slot slot : created) {
                if (slot != null) {
                    slot.buffer.destroy();
                }
            }
            throw failure;
        }
    }

    /** Publish this frame's ping-pong slots and advance the swap for the next frame. */
    public Frame beginFrame(RtGpuExecutor.GraphicsUse graphicsUse) {
        if (!active || slots == null) {
            return new Frame(0L, 0L, true);
        }
        int write = writeIndex;
        int read = writeIndex ^ 1;
        long previousAddress = historyValid ? slots[read].buffer.deviceAddress : 0L;
        long currentAddress = slots[write].buffer.deviceAddress;
        slots[write].graphicsUse.mark(graphicsUse);
        if (historyValid) {
            slots[read].graphicsUse.mark(graphicsUse);
        }
        boolean reset = !historyValid;
        writeIndex = read;
        historyValid = true;
        return new Frame(previousAddress, currentAddress, reset);
    }

    /** Invalidate temporal history without changing the allocation or resolution. */
    public void resetHistory() {
        historyValid = false;
    }

    public boolean active() {
        return active;
    }

    public int width() {
        return width;
    }

    public int height() {
        return height;
    }

    /** Free both slots; the caller has already made the device idle. */
    public void destroy() {
        if (slots != null) {
            for (Slot slot : slots) {
                if (slot != null) {
                    slot.buffer.destroy();
                }
            }
            slots = null;
        }
        active = false;
        historyValid = false;
        width = -1;
        height = -1;
        quality = -1;
        forceFullRes = false;
    }

    private void retireSlots(RtContext ctx) {
        RtGpuExecutor executor = ctx.gpuExecutor();
        for (Slot slot : slots) {
            if (slot != null) {
                executor.retireAfterGraphics(slot.graphicsUse, slot.buffer::destroy);
            }
        }
        slots = null;
        active = false;
        historyValid = false;
        quality = -1;
        forceFullRes = false;
    }

    private static final class Slot {
        final RtBuffer buffer;
        final RtGpuExecutor.TrackedGraphicsUse graphicsUse = new RtGpuExecutor.TrackedGraphicsUse();

        Slot(RtBuffer buffer) {
            this.buffer = buffer;
        }
    }
}
