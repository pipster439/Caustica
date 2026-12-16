package dev.comfyfluffy.caustica.rt.terrain.lod;

import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtGpuExecutor.GraphicsUse;
import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Render-thread-owned copy-on-write table of {@code LodSection} entries.
 *
 * <p>Each entry is exactly sixteen bytes: the device address of a tile's packed {@code LodPrim} array and
 * the triangle base of its water bucket. A publish copies the current host-visible generation, writes the
 * changed slot records, flushes once, and retires the previous generation after the last graphics
 * submission that could still read it. Slots and instance-list positions are recycled independently; the
 * shader indexes this table with the low bits of the TLAS custom index.
 */
final class LodSectionTable {
    static final int ENTRY_BYTES = Long.BYTES + 2 * Integer.BYTES;
    static final int WATER_TRI_BASE_OFFSET = Long.BYTES;
    /**
     * Base terrain hit-record offset for every LOD instance. The LOD BLAS keeps the same four fixed
     * terrain geometries, so the hardware adds {@code GeometryIndex()}; geometry 3 therefore selects
     * the water record from this solid base.
     */
    static final int SBT_RECORD_BASE = RtAccel.SBT_TERRAIN_RADIANCE_OFFSET + RtAccel.BUCKET_SOLID;
    private static final int INITIAL_CAPACITY = 64;

    private final ConcurrentLinkedQueue<Generation> recycledGenerations = new ConcurrentLinkedQueue<>();
    private final LongArrayList freeSlots = new LongArrayList();
    private final ArrayList<LodTileGeom> slots = new ArrayList<>();
    private final ArrayList<RtAccel.Instance> instanceList = new ArrayList<>();
    private RtBuffer buffer;
    private int capacity;
    private int nextSlot;
    private long dirtyStart = Long.MAX_VALUE;
    private long dirtyEnd;

    long address() {
        return buffer == null ? 0L : buffer.deviceAddress;
    }

    List<RtAccel.Instance> instances() {
        return instanceList;
    }

    int slotCount() {
        return slots.size();
    }

    int instanceCount() {
        return instanceList.size();
    }

    int allocateSlot() {
        int slot;
        if (!freeSlots.isEmpty()) {
            slot = (int) freeSlots.removeLong(freeSlots.size() - 1);
        } else {
            if (nextSlot > LodTerrain.IDX_MASK) {
                throw new IllegalStateException("LOD table slot count exceeds the "
                        + (LodTerrain.IDX_MASK + 1) + "-entry custom-index limit");
            }
            slot = nextSlot++;
        }
        requireSlotInRange(slot);
        while (slots.size() <= slot) {
            slots.add(null);
        }
        return slot;
    }

    /** Custom indices reserve the low {@link LodTerrain#IDX_MASK} bits for this table's slot. */
    static void requireSlotInRange(int slot) {
        if (slot < 0 || slot > LodTerrain.IDX_MASK) {
            throw new IllegalStateException("LOD table slot " + slot
                    + " exceeds the " + (LodTerrain.IDX_MASK + 1) + "-entry custom-index limit");
        }
    }

    void addInstance(LodTileGeom geom, int rebaseX, int rebaseY, int rebaseZ) {
        if (geom.slot < 0 || geom.slot >= slots.size()) {
            throw new IllegalStateException("LOD geometry has no allocated table slot");
        }
        slots.set(geom.slot, geom);
        geom.instanceIndex = instanceList.size();
        instanceList.add(instanceFor(geom, rebaseX, rebaseY, rebaseZ));
    }

    void removeInstance(LodTileGeom geom) {
        if (geom.instanceIndex < 0) {
            return;
        }
        int removeIndex = geom.instanceIndex;
        int lastIndex = instanceList.size() - 1;
        if (removeIndex != lastIndex) {
            RtAccel.Instance moved = instanceList.get(lastIndex);
            instanceList.set(removeIndex, moved);
            LodTileGeom movedGeom = slots.get(moved.customIndex() & LodTerrain.IDX_MASK);
            if (movedGeom != null) {
                movedGeom.instanceIndex = removeIndex;
            }
        }
        instanceList.remove(lastIndex);
        geom.instanceIndex = -1;
    }

    void freeSlot(LodTileGeom geom) {
        if (geom.slot < 0) {
            return;
        }
        slots.set(geom.slot, null);
        freeSlots.add(geom.slot);
        geom.slot = -1;
    }

    /** Acquire a fresh writable generation and return the previous graphics-owned generation. */
    Generation beginWrite(RtContext ctx, int minCapacity) {
        int needed = Math.max(INITIAL_CAPACITY, Math.max(capacity, minCapacity));
        int newCapacity = INITIAL_CAPACITY;
        while (newCapacity < needed) {
            newCapacity <<= 1;
        }
        Generation writable = acquireGeneration(ctx, newCapacity);
        RtBuffer oldBuffer = buffer;
        int oldCapacity = capacity;
        buffer = writable.buffer;
        capacity = writable.capacity;
        if (oldBuffer != null && oldCapacity > 0) {
            try {
                MemoryUtil.memCopy(oldBuffer.mapped, buffer.mapped, (long) oldCapacity * ENTRY_BYTES);
                markDirty(0L, (long) oldCapacity * ENTRY_BYTES);
                return new Generation(oldBuffer, oldCapacity);
            } catch (Throwable t) {
                buffer = oldBuffer;
                capacity = oldCapacity;
                writable.buffer.destroy();
                throw t;
            }
        }
        return null;
    }

    void write(LodTileGeom geom) {
        if (geom.slot < 0 || geom.prims == null) {
            return;
        }
        long offset = (long) geom.slot * ENTRY_BYTES;
        MemoryUtil.memPutLong(buffer.mapped + offset, geom.prims.deviceAddress);
        MemoryUtil.memPutInt(buffer.mapped + offset + WATER_TRI_BASE_OFFSET, geom.waterTriBase);
        MemoryUtil.memPutInt(buffer.mapped + offset + WATER_TRI_BASE_OFFSET + Integer.BYTES, 0);
        markDirty(offset, ENTRY_BYTES);
    }

    void flushWrites() {
        if (dirtyStart == Long.MAX_VALUE) {
            return;
        }
        buffer.flush(dirtyStart, dirtyEnd - dirtyStart);
        dirtyStart = Long.MAX_VALUE;
        dirtyEnd = 0L;
    }

    Generation detachGeneration() {
        if (buffer == null) {
            return null;
        }
        Generation generation = new Generation(buffer, capacity);
        buffer = null;
        capacity = 0;
        dirtyStart = Long.MAX_VALUE;
        dirtyEnd = 0L;
        return generation;
    }

    void recycleGeneration(Generation generation) {
        recycledGenerations.add(generation);
    }

    void destroyRecycledGenerations() {
        Generation generation;
        while ((generation = recycledGenerations.poll()) != null) {
            generation.buffer.destroy();
        }
    }

    void destroyAfterIdle() {
        if (buffer != null) {
            buffer.destroy();
            buffer = null;
        }
        capacity = 0;
        nextSlot = 0;
        slots.clear();
        freeSlots.clear();
        instanceList.clear();
        destroyRecycledGenerations();
        dirtyStart = Long.MAX_VALUE;
        dirtyEnd = 0L;
    }

    void clearSlots() {
        slots.clear();
        freeSlots.clear();
        instanceList.clear();
        nextSlot = 0;
    }

    private Generation acquireGeneration(RtContext ctx, int minCapacity) {
        Generation generation;
        while ((generation = recycledGenerations.poll()) != null) {
            if (generation.capacity >= minCapacity) {
                return generation;
            }
            generation.buffer.destroy();
        }
        RtBuffer created = ctx.createBuffer((long) minCapacity * ENTRY_BYTES,
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true,
                "terrain LOD section table " + minCapacity + " slots");
        return new Generation(created, minCapacity);
    }

    private void markDirty(long offset, long length) {
        dirtyStart = Math.min(dirtyStart, offset);
        dirtyEnd = Math.max(dirtyEnd, offset + length);
    }

    RtAccel.Instance instanceFor(LodTileGeom geom, int rebaseX, int rebaseY, int rebaseZ) {
        float[] transform = {
                1, 0, 0, geom.baseX - rebaseX,
                0, 1, 0, geom.baseY - rebaseY,
                0, 0, 1, geom.baseZ - rebaseZ
        };
        return new RtAccel.Instance(transform, geom.blas.deviceAddress,
                LodTerrain.LOD_BIT | geom.slot, 0xFF, SBT_RECORD_BASE);
    }

    record Generation(RtBuffer buffer, int capacity) {
    }

    static final class LodTileGeom {
        final LodTileKey key;
        final RtAccel blas;
        final RtBuffer prims;
        final int baseX;
        final int baseY;
        final int baseZ;
        final int stride;
        final int waterTriBase;
        final boolean octree;
        final int quality;
        final long nearMask;
        int slot = -1;
        int instanceIndex = -1;

        LodTileGeom(LodTileKey key, RtAccel blas, RtBuffer prims,
                    int baseX, int baseY, int baseZ, int stride, int waterTriBase,
                    boolean octree, int quality, long nearMask) {
            this.key = key;
            this.blas = blas;
            this.prims = prims;
            this.baseX = baseX;
            this.baseY = baseY;
            this.baseZ = baseZ;
            this.stride = stride;
            this.waterTriBase = waterTriBase;
            this.octree = octree;
            this.quality = quality;
            this.nearMask = nearMask;
        }

        void destroy() {
            blas.destroy();
            prims.destroy();
        }
    }
}
