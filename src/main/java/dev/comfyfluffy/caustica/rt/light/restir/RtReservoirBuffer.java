package dev.comfyfluffy.caustica.rt.light.restir;

import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtGpuExecutor;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import org.lwjgl.vulkan.VK10;

import java.util.Objects;

/**
 * Ping-pong per-pixel ReSTIR DI reservoir storage at render resolution. The current shader pass
 * reads the previous frame's finalized reservoirs from one slot and writes this frame's finalized
 * reservoirs into the other; the roles swap every frame. Records are 64 bytes matching the
 * {@code RestirReservoir} std430 layout in {@code lighting.slang}.
 *
 * <p>Both slots carry their own {@link RtGpuExecutor.TrackedGraphicsUse} token. GPU-to-GPU
 * read/write ordering is guaranteed by the single graphics queue and per-frame barriers, while the
 * tokens guard deferred destruction when the render resolution, feature toggle, or device lifetime
 * replaces a slot while earlier frames may still reference it. Lookup quality maps to the same
 * spatial radius, sample count, reuse strength, and effective-M cap as {@code restirSettings()}.
 */
public final class RtReservoirBuffer {
    public static final int RECORD_BYTES = 64;
    public static final int SLOT_COUNT = 2;

    public static final int QUALITY_LOW = 0;
    public static final int QUALITY_MEDIUM = 1;
    public static final int QUALITY_HIGH = 2;

    // Bit layout shared with WorldPushConstants.restirConfig / lighting.slang.
    public static final int CONFIG_ENABLED = 1;
    public static final int CONFIG_QUALITY_SHIFT = 1;
    public static final int CONFIG_RESET = 1 << 3;
    public static final int CONFIG_TILE_POOL = 1 << 4;
    public static final int CONFIG_DISOCLUSION_BOOST = 1 << 5;
    public static final int CONFIG_VISIBILITY_REUSE = 1 << 6;
    public static final int DISOCLUSION_MIN_CANDIDATES = 16;

    private Slot[] slots;
    private int width = -1;
    private int height = -1;
    private int writeIndex;
    private boolean active;
    private boolean historyValid;

    /** Per-frame GPU addresses and history-reset state published in the world push constants. */
    public record Frame(long previousAddress, long currentAddress, boolean resetHistory) {
    }

    public static long bufferBytes(int width, int height) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("ReSTIR reservoir dimensions must be positive: "
                    + width + "x" + height);
        }
        long pixels = Math.multiplyExact((long) width, (long) height);
        return Math.multiplyExact(pixels, (long) RECORD_BYTES);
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
        return q == QUALITY_LOW ? 16.0f : (q == QUALITY_MEDIUM ? 32.0f : 64.0f);
    }

    /**
     * Initial RIS candidate count used for pixels whose temporal reprojection validation failed.
     * Mirrors the disocclusion boost in {@code lighting.slang}: doubles the configured count with a
     * floor of {@value #DISOCLUSION_MIN_CANDIDATES}, capped by the tile candidate pool size.
     */
    public static int disocclusionCandidateCount(int candidates, int poolSize) {
        if (candidates <= 0 || poolSize <= 0) {
            return 0;
        }
        int base = Math.clamp(candidates, 0, poolSize);
        return Math.min(Math.max(base * 2, DISOCLUSION_MIN_CANDIDATES), poolSize);
    }

    public static int packConfig(boolean enabled, int quality, boolean resetHistory, boolean tilePool) {
        return packConfig(enabled, quality, resetHistory, tilePool, false, false);
    }

    public static int packConfig(boolean enabled, int quality, boolean resetHistory, boolean tilePool,
                                 boolean disocclusionBoost) {
        return packConfig(enabled, quality, resetHistory, tilePool, disocclusionBoost, false);
    }

    public static int packConfig(boolean enabled, int quality, boolean resetHistory, boolean tilePool,
                                 boolean disocclusionBoost, boolean visibilityReuse) {
        int q = Math.clamp(quality, QUALITY_LOW, QUALITY_HIGH);
        return (enabled ? CONFIG_ENABLED : 0)
                | (q << CONFIG_QUALITY_SHIFT)
                | (resetHistory ? CONFIG_RESET : 0)
                | (tilePool ? CONFIG_TILE_POOL : 0)
                | (disocclusionBoost ? CONFIG_DISOCLUSION_BOOST : 0)
                | (visibilityReuse ? CONFIG_VISIBILITY_REUSE : 0);
    }

    /**
     * Create or replace the pair of history slots for the current render resolution and feature
     * state. Replaced slots are retired after their last recorded graphics use completes.
     */
    public void ensure(RtContext ctx, int width, int height, boolean enabled) {
        Objects.requireNonNull(ctx, "ctx");
        if (!enabled || width <= 0 || height <= 0) {
            if (slots != null) {
                retireSlots(ctx);
            }
            active = false;
            historyValid = false;
            width = -1;
            height = -1;
            return;
        }
        if (slots != null && this.width == width && this.height == height) {
            active = true;
            return;
        }
        if (slots != null) {
            retireSlots(ctx);
        }
        long bytes = bufferBytes(width, height);
        Slot[] created = new Slot[SLOT_COUNT];
        try {
            for (int i = 0; i < SLOT_COUNT; i++) {
                RtBuffer buffer = ctx.createBuffer(bytes, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false,
                        "ReSTIR reservoir " + (i == 0 ? "A" : "B") + " " + width + "x" + height);
                created[i] = new Slot(buffer);
            }
            slots = created;
            this.width = width;
            this.height = height;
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
    }

    private static final class Slot {
        final RtBuffer buffer;
        final RtGpuExecutor.TrackedGraphicsUse graphicsUse = new RtGpuExecutor.TrackedGraphicsUse();

        Slot(RtBuffer buffer) {
            this.buffer = buffer;
        }
    }
}
