package dev.comfyfluffy.caustica.rt.light.restir;

import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtGpuExecutor;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import org.lwjgl.vulkan.VK10;

import java.util.Objects;

/**
 * Tile RIS candidate pool storage at render resolution. The compute pass fills one
 * {@value #POOL_SIZE}-entry pool per {@value #TILE_SIZE}x{@value #TILE_SIZE} screen tile; each
 * entry is an 8-byte {@code RisPoolEntry} ({@code lightIndex}, {@code proposalPdf}) matching the
 * std430 layout in {@code world_common.slang}. Primary hits resample from a dithered 3x3 neighbor
 * tile window, so the pool stays live for the whole frame and is replaced only when the render
 * resolution or feature state changes. Replaced buffers are retired after their last recorded
 * graphics use completes.
 */
public final class RtRisPool {
    public static final int TILE_SIZE = 16;
    public static final int POOL_SIZE = 128;
    public static final int ENTRY_BYTES = 8;

    private Slot slot;
    private int width = -1;
    private int height = -1;
    private boolean active;

    /** Per-frame device address published in the world push constants (0 when unavailable). */
    public record Frame(long address) {
    }

    public static int tilesX(int width) {
        return width <= 0 ? 0 : (width - 1) / TILE_SIZE + 1;
    }

    public static int tilesY(int height) {
        return height <= 0 ? 0 : (height - 1) / TILE_SIZE + 1;
    }

    public static long bufferBytes(int width, int height) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("RIS pool dimensions must be positive: " + width + "x" + height);
        }
        long tiles = Math.multiplyExact((long) tilesX(width), (long) tilesY(height));
        return Math.multiplyExact(Math.multiplyExact(tiles, (long) POOL_SIZE), (long) ENTRY_BYTES);
    }

    /**
     * Create or replace the pool buffer for the current render resolution and feature state.
     * Replaced buffers are retired after their last recorded graphics use completes.
     */
    public void ensure(RtContext ctx, int width, int height, boolean enabled) {
        Objects.requireNonNull(ctx, "ctx");
        if (!enabled || width <= 0 || height <= 0) {
            if (slot != null) {
                retireSlot(ctx);
            }
            active = false;
            width = -1;
            height = -1;
            return;
        }
        if (slot != null && this.width == width && this.height == height) {
            active = true;
            return;
        }
        if (slot != null) {
            retireSlot(ctx);
        }
        long bytes = bufferBytes(width, height);
        RtBuffer buffer = ctx.createBuffer(bytes, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false,
                "RIS candidate pool " + width + "x" + height);
        slot = new Slot(buffer);
        this.width = width;
        this.height = height;
        active = true;
    }

    /** Publish this frame's pool address and record its graphics use. */
    public Frame beginFrame(RtGpuExecutor.GraphicsUse graphicsUse) {
        if (!active || slot == null) {
            return new Frame(0L);
        }
        slot.graphicsUse.mark(graphicsUse);
        return new Frame(slot.buffer.deviceAddress);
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

    /** Free the pool buffer; the caller has already made the device idle. */
    public void destroy() {
        if (slot != null) {
            slot.buffer.destroy();
            slot = null;
        }
        active = false;
        width = -1;
        height = -1;
    }

    private void retireSlot(RtContext ctx) {
        if (slot != null) {
            RtGpuExecutor executor = ctx.gpuExecutor();
            executor.retireAfterGraphics(slot.graphicsUse, slot.buffer::destroy);
            slot = null;
        }
        active = false;
    }

    private static final class Slot {
        final RtBuffer buffer;
        final RtGpuExecutor.TrackedGraphicsUse graphicsUse = new RtGpuExecutor.TrackedGraphicsUse();

        Slot(RtBuffer buffer) {
            this.buffer = buffer;
        }
    }
}
