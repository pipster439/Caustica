package dev.comfyfluffy.caustica.rt.light.dynamic;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtGpuExecutor;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import net.minecraft.client.multiplayer.ClientLevel;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Objects;

/**
 * Fixed-capacity dynamic-light publication ring. Each slot is a persistently mapped, host-visible
 * storage buffer guarded by its own graphics-timeline token; a slot is rewritten only after the
 * graphics frame that last consumed it has completed.
 */
public final class RtDynamicLightBuffer {
    public static final int RING_SIZE = 4;
    public static final int CAPACITY = DynamicLightAccumulator.MAX_CAPACITY;
    public static final int BYTES = DynamicLightAliasLayout.totalBytes(CAPACITY);

    private final DynamicLightCollector collector = new DynamicLightCollector();
    private Slot[] ring;
    private int cursor = -1;
    private int count;
    private int generation;
    private boolean active;
    private boolean fadeActive;
    private long publishedAddress;
    private boolean destroyed;

    /**
     * Collect and publish this frame's lights. Call on the render thread after the frame's
     * {@link RtGpuExecutor.GraphicsUse} has been reserved and before world push constants are written.
     */
    public void update(RtContext ctx, ClientLevel level,
                       double camX, double camY, double camZ,
                       int terrainOriginX, int terrainOriginY, int terrainOriginZ,
                       RtGpuExecutor.GraphicsUse graphicsUse,
                       RtGpuExecutor.GraphicsUseWaiter graphicsUseWaiter) {
        update(ctx, level, camX, camY, camZ, terrainOriginX, terrainOriginY, terrainOriginZ,
                graphicsUse, graphicsUseWaiter, List.of());
    }

    /**
     * Collect and publish this frame's lights including external offers (ambient fireflies). Call on
     * the render thread after the frame's {@link RtGpuExecutor.GraphicsUse} has been reserved and
     * before world push constants are written.
     */
    public void update(RtContext ctx, ClientLevel level,
                       double camX, double camY, double camZ,
                       int terrainOriginX, int terrainOriginY, int terrainOriginZ,
                       RtGpuExecutor.GraphicsUse graphicsUse,
                       RtGpuExecutor.GraphicsUseWaiter graphicsUseWaiter,
                       List<DynamicLightCollector.AmbientOffer> ambientOffers) {
        RenderSystem.assertOnRenderThread();
        if (destroyed) {
            throw new IllegalStateException("Dynamic-light buffer was destroyed");
        }
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(graphicsUse, "graphicsUse");
        Objects.requireNonNull(graphicsUseWaiter, "graphicsUseWaiter");

        if (!CausticaConfig.Rt.Lights.DYNAMIC_LIGHTS.value()
                || CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_MAX_COUNT.value() <= 0
                || level == null) {
            clearPublishedState();
            return;
        }

        ensureRing(ctx);
        cursor = (cursor + 1) % RING_SIZE;
        Slot slot = ring[cursor];
        graphicsUseWaiter.await(slot.graphicsUse);
        slot.graphicsUse.mark(graphicsUse);

        DynamicLightAccumulator accumulator = collector.collect(
                level, camX, camY, camZ,
                terrainOriginX, terrainOriginY, terrainOriginZ,
                CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_MAX_COUNT.value(),
                CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_BRIGHTNESS.value(),
                CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_RANGE_MULTIPLIER.value(),
                CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_UNDERWATER_EXTINGUISH.value(),
                ambientOffers);
        count = accumulator.count();
        active = count > 0;
        fadeActive = accumulator.fadeActive();
        generation = (generation + 1) & 0x7fffffff;
        if (!active) {
            publishedAddress = 0L;
            return;
        }

        accumulator.writeTo(slot.mapped);
        accumulator.writeAliasTo(slot.mapped, CAPACITY);
        slot.buffer.flush(0L, BYTES);
        publishedAddress = slot.buffer.deviceAddress;
    }

    public long bufferAddress() {
        return active ? publishedAddress : 0L;
    }

    public int count() {
        return active ? count : 0;
    }

    public int lightLevelAt(double worldX, double worldY, double worldZ) {
        return active ? collector.lightLevelAt(worldX, worldY, worldZ) : 0;
    }

    public int capacity() {
        return CAPACITY;
    }

    public boolean active() {
        return active;
    }

    public boolean fadeActive() {
        return fadeActive;
    }

    public int stateFlags() {
        int flags = fadeActive ? DynamicLightFlags.STATE_FADE_ACTIVE : 0;
        int quality = Math.clamp(CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_QUALITY.value(),
                DynamicLightFlags.MIN_QUALITY, DynamicLightFlags.MAX_QUALITY);
        return flags | (quality << DynamicLightFlags.STATE_QUALITY_SHIFT);
    }

    public int generation() {
        return generation;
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
                        "dynamic light ring " + i);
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

    private void clearPublishedState() {
        active = false;
        count = 0;
        fadeActive = false;
        publishedAddress = 0L;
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
