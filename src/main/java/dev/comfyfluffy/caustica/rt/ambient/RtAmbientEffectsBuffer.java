package dev.comfyfluffy.caustica.rt.ambient;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtGpuExecutor;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Objects;

/**
 * Ring-published storage buffer carrying this frame's ambient water ripple events and volumetric
 * waterfall mist sources to the world shaders.
 *
 * <p>Layout (std430, mirrored by {@code shaders/pipelines/world/ambient_effects.slang}):
 * <ul>
 *   <li>offset 0: float4 header {@code (rippleCount, mistCount, currentWaveTime, previousWaveTime)}</li>
 *   <li>offset 16: 32 {@code AmbientRipple} records, 32 bytes each</li>
 *   <li>offset 1040: 24 {@code AmbientMist} records, 32 bytes each</li>
 * </ul>
 * Each slot is a persistently mapped host-visible storage buffer guarded by its own graphics
 * timeline token, so a slot is rewritten only after the frame that consumed it has completed.
 */
public final class RtAmbientEffectsBuffer {
    public static final int RING_SIZE = 4;
    public static final int MAX_RIPPLES = AmbientParticles.MAX_RIPPLES;
    public static final int MAX_MIST = AmbientParticles.MAX_MIST_SOURCES;
    public static final int HEADER_BYTES = 16;
    public static final int RIPPLE_STRIDE_BYTES = 32;
    public static final int MIST_STRIDE_BYTES = 32;
    public static final int RIPPLE_BASE = HEADER_BYTES;
    public static final int MIST_BASE = RIPPLE_BASE + MAX_RIPPLES * RIPPLE_STRIDE_BYTES;
    public static final int BYTES = MIST_BASE + MAX_MIST * MIST_STRIDE_BYTES;

    /** World-space ripple event; age is measured against the published current wave time. */
    public record Ripple(double worldX, double worldZ, float ageSeconds,
                         float strength, float radius, float width, float seed) {
    }

    /** World-space volumetric mist source; position is converted to terrain-rebased space on publish. */
    public record Mist(double worldX, double worldY, double worldZ, float radius,
                       float density, float falloff, float verticalBias) {
    }

    private Slot[] ring;
    private int cursor = -1;
    private int rippleCount;
    private int mistCount;
    private long publishedAddress;
    private boolean destroyed;

    public void update(RtContext ctx,
                       List<Ripple> ripples, List<Mist> mist,
                       float currentTime, float previousTime,
                       int terrainOriginX, int terrainOriginY, int terrainOriginZ,
                       RtGpuExecutor.GraphicsUse graphicsUse,
                       RtGpuExecutor.GraphicsUseWaiter graphicsUseWaiter) {
        RenderSystem.assertOnRenderThread();
        if (destroyed) {
            throw new IllegalStateException("Ambient effects buffer was destroyed");
        }
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(graphicsUse, "graphicsUse");
        Objects.requireNonNull(graphicsUseWaiter, "graphicsUseWaiter");
        int rc = ripples == null ? 0 : Math.min(ripples.size(), MAX_RIPPLES);
        int mc = mist == null ? 0 : Math.min(mist.size(), MAX_MIST);
        if (rc == 0 && mc == 0) {
            rippleCount = 0;
            mistCount = 0;
            publishedAddress = 0L;
            return;
        }
        ensureRing(ctx);
        cursor = (cursor + 1) % RING_SIZE;
        Slot slot = ring[cursor];
        graphicsUseWaiter.await(slot.graphicsUse);
        slot.graphicsUse.mark(graphicsUse);

        ByteBuffer dst = slot.mapped;
        dst.clear();
        for (int i = 0; i < BYTES; i++) {
            dst.put(i, (byte) 0);
        }
        dst.putFloat(0, rc);
        dst.putFloat(4, mc);
        dst.putFloat(8, currentTime);
        dst.putFloat(12, previousTime);
        for (int i = 0; i < rc; i++) {
            Ripple r = ripples.get(i);
            int base = RIPPLE_BASE + i * RIPPLE_STRIDE_BYTES;
            dst.putFloat(base, (float) AmbientParticles.wrapWaterCoordinate(r.worldX()));
            dst.putFloat(base + 4, (float) AmbientParticles.wrapWaterCoordinate(r.worldZ()));
            dst.putFloat(base + 8, r.ageSeconds());
            dst.putFloat(base + 12, r.strength());
            dst.putFloat(base + 16, r.radius());
            dst.putFloat(base + 20, r.width());
            dst.putFloat(base + 24, r.seed());
            dst.putFloat(base + 28, 0.0f);
        }
        for (int i = 0; i < mc; i++) {
            Mist m = mist.get(i);
            int base = MIST_BASE + i * MIST_STRIDE_BYTES;
            dst.putFloat(base, (float) (m.worldX() - terrainOriginX));
            dst.putFloat(base + 4, (float) (m.worldY() - terrainOriginY));
            dst.putFloat(base + 8, (float) (m.worldZ() - terrainOriginZ));
            dst.putFloat(base + 12, m.radius());
            dst.putFloat(base + 16, m.density());
            dst.putFloat(base + 20, m.falloff());
            dst.putFloat(base + 24, m.verticalBias());
            dst.putFloat(base + 28, 0.0f);
        }
        slot.buffer.flush(0L, BYTES);
        rippleCount = rc;
        mistCount = mc;
        publishedAddress = slot.buffer.deviceAddress;
    }

    public long bufferAddress() {
        return publishedAddress;
    }

    public boolean active() {
        return publishedAddress != 0L && (rippleCount > 0 || mistCount > 0);
    }

    public boolean hasMist() {
        return publishedAddress != 0L && mistCount > 0;
    }

    public boolean hasRipples() {
        return publishedAddress != 0L && rippleCount > 0;
    }

    public int rippleCount() {
        return rippleCount;
    }

    public int mistCount() {
        return mistCount;
    }

    public void clearPublishedState() {
        rippleCount = 0;
        mistCount = 0;
        publishedAddress = 0L;
    }

    /** Free the ring; the caller has already made the device idle. */
    public void destroy() {
        if (destroyed) {
            return;
        }
        destroyed = true;
        if (ring != null) {
            for (Slot slot : ring) {
                if (slot != null) {
                    slot.buffer.destroy();
                }
            }
            ring = null;
        }
        clearPublishedState();
    }

    private void ensureRing(RtContext ctx) {
        if (ring != null) {
            return;
        }
        Slot[] created = new Slot[RING_SIZE];
        try {
            for (int i = 0; i < RING_SIZE; i++) {
                RtBuffer buffer = ctx.createBuffer(BYTES,
                        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true,
                        "ambient effects ring " + i);
                ByteBuffer mapped = MemoryUtil.memByteBuffer(buffer.mapped, BYTES)
                        .order(ByteOrder.LITTLE_ENDIAN);
                created[i] = new Slot(buffer, mapped);
            }
            ring = created;
        } catch (Throwable failure) {
            for (Slot slot : created) {
                if (slot != null) {
                    slot.buffer.destroy();
                }
            }
            throw failure;
        }
    }

    private static final class Slot {
        final RtBuffer buffer;
        final ByteBuffer mapped;
        final RtGpuExecutor.TrackedGraphicsUse graphicsUse = new RtGpuExecutor.TrackedGraphicsUse();

        Slot(RtBuffer buffer, ByteBuffer mapped) {
            this.buffer = buffer;
            this.mapped = mapped;
        }
    }
}
