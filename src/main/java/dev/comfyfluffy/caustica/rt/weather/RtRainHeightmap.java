package dev.comfyfluffy.caustica.rt.weather;

import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtGpuExecutor;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.levelgen.Heightmap;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;

/**
 * CPU-published column height maps for the post-DLSS rain pass and the ray-traced weather march.
 *
 * <p>The 256x256 grids are centered on the camera's block coordinate snapped to
 * {@value #SNAP_BLOCKS}-block cells. The shader derives the same snap from
 * {@code WorldPush.camOffset}, so the grid origin never needs a separate ABI field. The rain grid
 * stores the first open Y returned by {@link Heightmap.Types#MOTION_BLOCKING}; rain below that Y is
 * occluded by roofs, leaves, and terrain. The roof grid uses
 * {@link Heightmap.Types#MOTION_BLOCKING_NO_LEAVES}, so tree canopies stay open while caves and
 * indoor ceilings suppress surface fog and enable cave dust. Unloaded columns are marked empty and
 * fail open rather than hiding rain or fog in unexplored terrain.
 *
 * <p>Four host-visible buffer pairs are cycled so a camera-cell change or block edit never drains
 * the device. Each consumer reads its buffer address from push constants or {@code WorldPush}, so
 * publishing a new grid does not mutate a descriptor set still referenced by an in-flight frame.
 */
public final class RtRainHeightmap {
    public static final RtRainHeightmap INSTANCE = new RtRainHeightmap();

    public static final int SIZE = 256;
    public static final int HALF = SIZE / 2;
    public static final int SNAP_BLOCKS = 16;
    public static final int NO_HEIGHT = Integer.MAX_VALUE;
    private static final int RING = 4;
    private static final long REFRESH_TICKS = 20L;
    private static final int CHUNK_COLUMNS = SIZE / 16 + 2;

    private static final class Slot {
        RtBuffer buffer;
        boolean rainValid;
        RtBuffer roofBuffer;
        boolean roofValid;
        final RtGpuExecutor.TrackedGraphicsUse use = new RtGpuExecutor.TrackedGraphicsUse();
    }

    /** Pair of per-frame column height grids: rain (MOTION_BLOCKING) and roof (NO_LEAVES). */
    public record Heightmaps(RtBuffer rain, RtBuffer roof) {
    }

    private final Slot[] slots = new Slot[RING];
    private final int[] heights = new int[SIZE * SIZE];
    private final int[] roofHeights = new int[SIZE * SIZE];
    private final boolean[] chunkLoaded = new boolean[CHUNK_COLUMNS * CHUNK_COLUMNS];
    private int cursor;
    private int currentSlot = -1;
    private String dimension = "";
    private int centerWorldX = Integer.MIN_VALUE;
    private int centerWorldZ = Integer.MIN_VALUE;
    private long lastRefreshTick = Long.MIN_VALUE;
    private volatile boolean dirty = true;

    private RtRainHeightmap() {
    }

    /** Mark the published heights stale after any world edit. */
    public void markDirty() {
        dirty = true;
    }

    /**
     * Publish a fresh grid when the camera crosses a snap cell, a block edit invalidates the
     * previous one, or a periodic refresh observes newly loaded chunks. {@code cameraX/Z} are
     * absolute world coordinates; {@code rebaseX/Z} are the terrain rebase origin used by the
     * shader's {@code camOffset}.
     *
     * @return the buffer the current frame must bind, or {@code null} when no level is available
     */
    public Heightmaps ensure(RtContext ctx, ClientLevel level, double cameraX, double cameraZ,
                             int rebaseX, int rebaseZ, boolean needRain, boolean needRoof,
                             RtGpuExecutor.GraphicsUseWaiter waiter,
                             RtGpuExecutor.GraphicsUse graphicsUse) {
        if (level == null || (!needRain && !needRoof)) {
            return null;
        }
        String nextDimension = level.dimension().identifier().toString();
        if (!nextDimension.equals(dimension)) {
            dimension = nextDimension;
            dirty = true;
            lastRefreshTick = Long.MIN_VALUE;
        }
        // Match the float32 camOffset published in WorldPush so sub-ULP rounding near a 16-block
        // snap boundary never shifts the CPU grid origin by 16 blocks relative to the shader.
        int rebasedCameraX = floorToInt((float) (cameraX - rebaseX));
        int rebasedCameraZ = floorToInt((float) (cameraZ - rebaseZ));
        int nextCenterX = Math.floorDiv(rebasedCameraX, SNAP_BLOCKS) * SNAP_BLOCKS + rebaseX;
        int nextCenterZ = Math.floorDiv(rebasedCameraZ, SNAP_BLOCKS) * SNAP_BLOCKS + rebaseZ;
        boolean movedCell = nextCenterX != centerWorldX || nextCenterZ != centerWorldZ;
        long gameTime = level.getGameTime();
        boolean periodicRefresh = lastRefreshTick == Long.MIN_VALUE
                || gameTime < lastRefreshTick
                || gameTime - lastRefreshTick >= REFRESH_TICKS;
        Slot previous = currentSlot >= 0 ? slots[currentSlot] : null;
        boolean stale = dirty || movedCell || periodicRefresh
                || (needRain && (previous == null || !previous.rainValid || previous.buffer == null))
                || (needRoof && (previous == null || !previous.roofValid || previous.roofBuffer == null));
        if (!stale) {
            return currentBuffers(graphicsUse, needRain, needRoof);
        }

        int slotIndex = (cursor + 1) % RING;
        cursor = slotIndex;
        Slot slot = slots[slotIndex];
        if (slot == null) {
            slot = new Slot();
            slots[slotIndex] = slot;
        }
        waiter.await(slot.use);
        if (needRain && slot.buffer == null) {
            slot.buffer = ctx.createBuffer((long) SIZE * SIZE * Integer.BYTES,
                    VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true,
                    "rain heightmap 256x256 slot " + slotIndex);
        }
        if (needRoof && slot.roofBuffer == null) {
            slot.roofBuffer = ctx.createBuffer((long) SIZE * SIZE * Integer.BYTES,
                    VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true,
                    "roof heightmap 256x256 slot " + slotIndex);
        }

        int minX = nextCenterX - HALF;
        int minZ = nextCenterZ - HALF;
        int minChunkX = Math.floorDiv(minX, 16);
        int minChunkZ = Math.floorDiv(minZ, 16);
        int chunkCountX = Math.floorDiv(minX + SIZE - 1, 16) - minChunkX + 1;
        int chunkCountZ = Math.floorDiv(minZ + SIZE - 1, 16) - minChunkZ + 1;
        for (int chunkZ = 0; chunkZ < chunkCountZ; chunkZ++) {
            for (int chunkX = 0; chunkX < chunkCountX; chunkX++) {
                chunkLoaded[chunkZ * CHUNK_COLUMNS + chunkX] =
                        level.hasChunk(minChunkX + chunkX, minChunkZ + chunkZ);
            }
        }
        if (needRain) {
            for (int z = 0; z < SIZE; z++) {
                int worldZ = minZ + z;
                int chunkRow = Math.floorDiv(worldZ, 16) - minChunkZ;
                for (int x = 0; x < SIZE; x++) {
                    int worldX = minX + x;
                    int chunkColumn = Math.floorDiv(worldX, 16) - minChunkX;
                    heights[z * SIZE + x] = chunkLoaded[chunkRow * CHUNK_COLUMNS + chunkColumn]
                            ? level.getHeight(Heightmap.Types.MOTION_BLOCKING, worldX, worldZ)
                            : NO_HEIGHT;
                }
            }
            MemoryUtil.memIntBuffer(slot.buffer.mapped, heights.length).put(heights);
            slot.buffer.flush();
        }
        if (needRoof) {
            for (int z = 0; z < SIZE; z++) {
                int worldZ = minZ + z;
                int chunkRow = Math.floorDiv(worldZ, 16) - minChunkZ;
                for (int x = 0; x < SIZE; x++) {
                    int worldX = minX + x;
                    int chunkColumn = Math.floorDiv(worldX, 16) - minChunkX;
                    roofHeights[z * SIZE + x] = chunkLoaded[chunkRow * CHUNK_COLUMNS + chunkColumn]
                            ? level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, worldX, worldZ)
                            : NO_HEIGHT;
                }
            }
            MemoryUtil.memIntBuffer(slot.roofBuffer.mapped, roofHeights.length).put(roofHeights);
            slot.roofBuffer.flush();
        }
        slot.rainValid = needRain;
        slot.roofValid = needRoof;
        slot.use.mark(graphicsUse);
        currentSlot = slotIndex;
        centerWorldX = nextCenterX;
        centerWorldZ = nextCenterZ;
        lastRefreshTick = gameTime;
        dirty = false;
        return new Heightmaps(needRain ? slot.buffer : null, needRoof ? slot.roofBuffer : null);
    }

    private Heightmaps currentBuffers(RtGpuExecutor.GraphicsUse graphicsUse,
                                      boolean needRain, boolean needRoof) {
        if (currentSlot < 0) {
            return null;
        }
        Slot slot = slots[currentSlot];
        if (slot == null
                || (needRain && (!slot.rainValid || slot.buffer == null))
                || (needRoof && (!slot.roofValid || slot.roofBuffer == null))) {
            return null;
        }
        // The fast path still hands this buffer to a new graphics frame. Marking the slot is what
        // prevents a later publication from overwriting it while that frame is in flight.
        slot.use.mark(graphicsUse);
        return new Heightmaps(needRain ? slot.buffer : null, needRoof ? slot.roofBuffer : null);
    }

    public void destroy() {
        for (Slot slot : slots) {
            if (slot != null && slot.buffer != null) {
                slot.buffer.destroy();
                slot.buffer = null;
            }
            if (slot != null && slot.roofBuffer != null) {
                slot.roofBuffer.destroy();
                slot.roofBuffer = null;
            }
            if (slot != null) {
                slot.rainValid = false;
                slot.roofValid = false;
            }
        }
        currentSlot = -1;
        cursor = 0;
        centerWorldX = Integer.MIN_VALUE;
        centerWorldZ = Integer.MIN_VALUE;
        dimension = "";
        lastRefreshTick = Long.MIN_VALUE;
        dirty = true;
    }

    private static int floorToInt(double value) {
        return (int) Math.floor(value);
    }
}
