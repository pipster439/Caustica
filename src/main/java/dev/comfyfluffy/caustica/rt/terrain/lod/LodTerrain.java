package dev.comfyfluffy.caustica.rt.terrain.lod;

import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtFrameStats;
import dev.comfyfluffy.caustica.rt.RtGpuExecutor;
import dev.comfyfluffy.caustica.rt.RtGpuExecutor.GraphicsUse;
import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import dev.comfyfluffy.caustica.rt.terrain.RtWorkerPool;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.storage.LevelResource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Asynchronous far-terrain LOD manager.
 *
 * <p>Summaries are extracted only on the render thread from loaded client chunks. Coarse tile meshes
 * are built on {@link RtWorkerPool} using the 3D voxel octree mesher when
 * {@code terrain.lod.octree.enabled} is true (falling back to the column mesher when disabled or
 * when summaries lack a hierarchy); their uploads and BLAS builds are submitted to
 * {@link RtGpuExecutor}. Completed tiles are published on the render thread into a copy-on-write
 * {@link LodSectionTable}, and the TLAS instance list is rebuilt from that table when ownership or
 * the near rebase changes. Disk loads are strictly asynchronous; a far chunk with neither a loaded
 * column nor a cached summary is a hole until the player visits it or a cache entry becomes
 * available. A tile with any available summaries is meshed with its missing cells left open.
 *
 * <p>Tile rebuilds keep previous resident geometry visible until the replacement publishes, so
 * stride changes, chunk load/unload supersessions, edits, and octree toggles swap atomically instead
 * of leaving holes. Desired tiles are processed nearest-first; moving players keep a resident tile's
 * current stride while within the distance hysteresis margin, while explicit quality changes bypass
 * hysteresis. Loading a chunk supersedes a disk summary with a live extraction, while unloading
 * removes live summaries and waits for disk-cache or extraction results before replacing geometry.
 *
 * <p>Near full-detail terrain always owns the square of chunks returned by
 * {@link LodTileLayout#fullDetailRadius}; LOD tiles start outside that square. A tile that straddles
 * the boundary is kept, and the mesher skips the cells overlapping the near-owned chunks. Tile
 * geometry is tile-local and the TLAS instance carries only {@code tileOrigin - rebase}, so a rebase
 * never rebuilds a mesh.
 */
public final class LodTerrain {
    /** TLAS custom-index bit selecting the LOD section table instead of the near terrain table. */
    public static final int LOD_BIT = 0x200000;
    /** Low bits of a TLAS custom index; LOD table slots must stay below this limit. */
    public static final int IDX_MASK = 0x1FFFFF;

    private static final int MAX_SUMMARIES = 8192;
    /**
     * Safety bound for the desired-tile list. At the configured maximum distance of 256 chunks the
     * fixed 4-chunk tile grid contains fewer than 32K tiles, so this bound does not truncate a valid
     * LOD window; it only protects the render-thread bookkeeping from an invalid configuration.
     */
    static final int MAX_DESIRED_TILES = 32768;
    private static final int MAX_DISK_LOADS_PER_PASS = 32;
    private static final int MAX_SUMMARY_EXTRACTIONS_PER_PASS = 12;
    private static final int MAX_PROACTIVE_EXTRACTIONS_PER_PASS = 4;
    private static final long PROACTIVE_EXTRACTION_BUDGET_NANOS = 1_500_000L;
    /** Partial tiles wait this many dispatch passes between rebuilds so summary waves coalesce. */
    private static final long PARTIAL_REBUILD_INTERVAL_PASSES = 20L;
    private static final long NO_TOKEN = Long.MIN_VALUE;

    private final LodSectionTable table = new LodSectionTable();
    private final Long2ObjectLinkedOpenHashMap<LodChunkSummary> summaries = new Long2ObjectLinkedOpenHashMap<>();
    private final Long2ObjectOpenHashMap<LodSectionTable.LodTileGeom> resident = new Long2ObjectOpenHashMap<>();
    private final Long2LongOpenHashMap inFlight = new Long2LongOpenHashMap();
    private final Long2ObjectOpenHashMap<BuildTask> inFlightTasks = new Long2ObjectOpenHashMap<>();
    private final LongOpenHashSet emptyTiles = new LongOpenHashSet();
    private final LongOpenHashSet partialTiles = new LongOpenHashSet();
    private final LongOpenHashSet trackedTiles = new LongOpenHashSet();
    private final LongOpenHashSet loadedChunks = new LongOpenHashSet();
    private final LongOpenHashSet diskSummaries = new LongOpenHashSet();
    private final Long2IntOpenHashMap diskSummaryTiles = new Long2IntOpenHashMap();
    private final LongOpenHashSet pendingExtractions = new LongOpenHashSet();
    private final LongOpenHashSet extractedLiveChunks = new LongOpenHashSet();
    private final LongArrayList proactiveExtractionQueue = new LongArrayList();
    private long lastNearCoverageRevision = Long.MIN_VALUE;
    private long lastLoadedNearRevision = Long.MIN_VALUE;
    private final LongOpenHashSet diskLoading = new LongOpenHashSet();
    private final LongOpenHashSet diskMisses = new LongOpenHashSet();
    private final LongOpenHashSet pendingInvalidations = new LongOpenHashSet();
    private final LongOpenHashSet scheduledInvalidations = new LongOpenHashSet();
    private final LongOpenHashSet pendingSummaryRebuilds = new LongOpenHashSet();
    private final Long2LongOpenHashMap lastPartialDispatchPass = new Long2LongOpenHashMap();
    private final Long2IntOpenHashMap lastPartialAvailable = new Long2IntOpenHashMap();
    private final Long2ObjectLinkedOpenHashMap<LodChunkSummary> pendingDiskWrites =
            new Long2ObjectLinkedOpenHashMap<>();
    private final LongOpenHashSet diskWritesInFlight = new LongOpenHashSet();
    private final Long2LongOpenHashMap diskLoadTokens = new Long2LongOpenHashMap();
    private final Long2LongOpenHashMap diskWriteTokens = new Long2LongOpenHashMap();
    private final Long2LongOpenHashMap invalidationTokens = new Long2LongOpenHashMap();
    private final Object dirtyLock = new Object();
    private final LongOpenHashSet dirtyChunks = new LongOpenHashSet();
    private final ConcurrentLinkedQueue<BuildResult> completedBuilds = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<DiskResult> diskResults = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<DiskWriteResult> diskWriteResults = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<InvalidationResult> invalidationResults =
            new ConcurrentLinkedQueue<>();
    private final ConcurrentHashMap<Long, Long> tileRevisions = new ConcurrentHashMap<>();
    private final Object activeTaskLock = new Object();
    private final Long2IntOpenHashMap activeTileTasks = new Long2IntOpenHashMap();
    private int activeTasks;
    private volatile long epoch = 1L;
    private long dispatchPass;
    private boolean hysteresisActive = true;
    private long buildToken;
    private long diskLoadToken;
    private long diskWriteToken;
    private long invalidationToken;
    private volatile Settings settings = Settings.DISABLED;
    private String dimension = "";
    private String namespace = "";
    private LodDiskCache diskCache;
    private int rebaseX;
    private int rebaseY;
    private int rebaseZ;
    private long instanceRevision;
    private int playerChunkX = Integer.MIN_VALUE;
    private int playerChunkZ = Integer.MIN_VALUE;
    private int nearRadius = -1;
    private int maxDistance = -1;
    private List<LodTileLayout.DesiredTile> desiredTiles = List.of();
    private LongOpenHashSet desiredKeys = new LongOpenHashSet();
    private Long2ObjectOpenHashMap<LodTileLayout.DesiredTile> desiredByKey = new Long2ObjectOpenHashMap<>();
    private long publishedBuilds;
    private long diskLoadsCompleted;
    private long summaryExtractions;
    private final ArrayList<LodTileBuilder.PreparedTile> shutdownPrepared = new ArrayList<>();
    private final ArrayList<LodSectionTable.Generation> pendingGenerationRetirements =
            new ArrayList<>();

    public LodTerrain() {
        inFlight.defaultReturnValue(NO_TOKEN);
        diskLoadTokens.defaultReturnValue(-1L);
        diskWriteTokens.defaultReturnValue(-1L);
        invalidationTokens.defaultReturnValue(-1L);
        lastPartialDispatchPass.defaultReturnValue(-1L);
    }

    /**
     * One render-thread update. Called even when near terrain has no work so LOD can drain completions
     * and make progress independently of near section streaming.
     */
    public void frame(RtContext ctx, ClientLevel level) {
        frame(ctx, level, null, 0L, null, 0L);
    }

    /**
     * One render-thread update informed by the exact chunk columns currently covered by published
     * near-terrain geometry and the set of loaded near columns available for proactive summary caching.
     */
    public void frame(RtContext ctx, ClientLevel level,
                      LongOpenHashSet nearCoveredColumns, long nearCoverageRevision,
                      LongOpenHashSet loadedNearColumns, long loadedNearRevision) {
        Minecraft mc = Minecraft.getInstance();
        if (level == null || mc.player == null) {
            return;
        }
        Settings next = new Settings(
                CausticaConfig.Rt.Terrain.LOD_ENABLED.value(),
                CausticaConfig.Rt.Terrain.LOD_FULL_DETAIL_CHUNKS.value(),
                CausticaConfig.Rt.Terrain.LOD_MAX_DISTANCE_CHUNKS.value(),
                CausticaConfig.Rt.Terrain.LOD_DISK_CACHE.value(),
                CausticaConfig.Rt.Terrain.LOD_DISK_CACHE_MAX_MIB.value(),
                CausticaConfig.Rt.Terrain.LOD_QUALITY.value(),
                CausticaConfig.Rt.Terrain.LOD_EMISSIVE.value(),
                CausticaConfig.Rt.Terrain.LOD_SIDE_MATERIALS.value(),
                CausticaConfig.Rt.Terrain.LOD_SLOPE_NORMALS.value(),
                CausticaConfig.Rt.Terrain.LOD_OCTREE_ENABLED.value());
        String nextDimension = level.dimension().identifier().toString();
        String nextNamespace = cacheNamespace(mc, nextDimension);
        boolean cacheIdentityChanged = !namespace.isEmpty()
                && (!nextNamespace.equals(namespace) || !nextDimension.equals(dimension));
        boolean settingsChanged = !next.equals(settings);
        boolean enabledChanged = next.enabled() != settings.enabled();
        boolean qualityChanged = next.quality() != settings.quality();
        boolean diskConfigChanged = next.diskCache() != settings.diskCache()
                || next.diskCacheMaxMiB() != settings.diskCacheMaxMiB();
        boolean meshSettingsChanged = false;
        if (cacheIdentityChanged || enabledChanged) {
            clearState(ctx, !cacheIdentityChanged);
            settings = next;
            dimension = nextDimension;
            namespace = nextNamespace;
        } else if (settingsChanged) {
            meshSettingsChanged = next.quality() != settings.quality()
                    || next.fullDetailChunks() != settings.fullDetailChunks()
                    || next.maxDistanceChunks() != settings.maxDistanceChunks()
                    || next.octreeEnabled() != settings.octreeEnabled();
            boolean visualSettingsChanged = next.emissive() != settings.emissive()
                    || next.sideMaterials() != settings.sideMaterials()
                    || next.slopeNormals() != settings.slopeNormals()
                    || next.octreeEnabled() != settings.octreeEnabled();
            settings = next;
            dimension = nextDimension;
            namespace = nextNamespace;
            if (diskConfigChanged) {
                resetDiskCacheForConfigChange();
            }
            if (visualSettingsChanged) {
                invalidateAllTilesForVisualChange(ctx);
            }
        }
        hysteresisActive = !qualityChanged;
        if (settings.enabled && settings.diskCache && diskCache == null) {
            long maxBytes = (long) Math.max(1, settings.diskCacheMaxMiB()) * 1024L * 1024L;
            diskCache = new LodDiskCache(FabricLoader.getInstance().getGameDir(), namespace, dimension,
                    LodDiskCache.maxFilesForBytes(maxBytes), maxBytes);
        }
        if (!settings.enabled) {
            drainDirty(ctx);
            return;
        }

        int pcx = mc.player.getBlockX() >> 4;
        int pcz = mc.player.getBlockZ() >> 4;
        int effective = Math.max(1, mc.options.getEffectiveRenderDistance());
        int near = LodTileLayout.fullDetailRadius(effective, true, settings.fullDetailChunks);
        int max = settings.maxDistanceChunks;
        LodTileLayout.NearOwnership nearOwnership = nearCoveredColumns != null
                ? (cx, cz) -> nearCoveredColumns.contains(LodChunkSummary.key(cx, cz))
                : LodTileLayout.nearSquare(pcx, pcz, near);
        boolean windowChanged = pcx != playerChunkX || pcz != playerChunkZ
                || near != nearRadius || max != maxDistance;
        boolean coverageChanged = nearCoveredColumns != null
                && nearCoverageRevision != lastNearCoverageRevision;
        if (windowChanged || meshSettingsChanged) {
            updateDesired(ctx, pcx, pcz, near, max, true, nearCoveredColumns != null, nearOwnership);
            playerChunkX = pcx;
            playerChunkZ = pcz;
            nearRadius = near;
            maxDistance = max;
            lastNearCoverageRevision = nearCoverageRevision;
        } else if (coverageChanged) {
            updateNearCoverage(ctx, pcx, pcz, near, max, nearOwnership);
            lastNearCoverageRevision = nearCoverageRevision;
        } else if (desiredTiles.isEmpty() && (nearCoveredColumns != null ? max > 0 : near < max)) {
            updateDesired(ctx, pcx, pcz, near, max, false, nearCoveredColumns != null, nearOwnership);
            lastNearCoverageRevision = nearCoverageRevision;
        }

        drainDirty(ctx);
        drainDiskResults(ctx);
        drainDiskWriteResults();
        drainInvalidationResults();
        retryPendingInvalidations();
        flushPendingDiskWrites();
        retryPendingGenerationRetirements(ctx);
        try (RtFrameStats.Scope ignored = RtFrameStats.FRAME.stage("terrain.publish")) {
            publishCompleted(ctx);
        }
        try (RtFrameStats.Scope ignored = RtFrameStats.FRAME.stage("terrain.snapshotDispatch")) {
            dispatchTiles(ctx, level, mc, pcx, pcz, near, max, nearOwnership,
                    loadedNearColumns, loadedNearRevision);
        }
    }

    public void markBlocksDirty(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        synchronized (dirtyLock) {
            for (int cx = minX >> 4; cx <= maxX >> 4; cx++) {
                for (int cz = minZ >> 4; cz <= maxZ >> 4; cz++) {
                    dirtyChunks.add(LodChunkSummary.key(cx, cz));
                }
            }
        }
    }

    /**
     * Replace the disk I/O lane after its enabled state or byte budget changes without discarding
     * resident geometry, summaries, or unrelated builds. Pending writes and invalidations stay in
     * their render-thread maps so the next frame resubmits them to the replacement cache.
     */
    private void resetDiskCacheForConfigChange() {
        if (diskCache != null) {
            Set<Long> failedInvalidations = diskCache.close(false);
            diskCache = null;
            for (Long key : failedInvalidations) {
                pendingInvalidations.add(key.longValue());
                diskMisses.add(key.longValue());
            }
        }
        diskLoading.clear();
        diskLoadTokens.clear();
        diskWritesInFlight.clear();
        diskWriteTokens.clear();
        scheduledInvalidations.clear();
        invalidationTokens.clear();
        diskResults.clear();
        diskWriteResults.clear();
        invalidationResults.clear();
    }

    /** Update all resident instance translations after the near terrain rebase changes. */
    public void setRebase(int x, int y, int z) {
        if (rebaseX == x && rebaseY == y && rebaseZ == z) {
            return;
        }
        rebaseX = x;
        rebaseY = y;
        rebaseZ = z;
        if (resident.isEmpty()) {
            return;
        }
        for (LodSectionTable.LodTileGeom geom : resident.values()) {
            if (geom.instanceIndex >= 0) {
                table.instances().set(geom.instanceIndex, table.instanceFor(geom, x, y, z));
            }
        }
        instanceRevision++;
    }

    public List<RtAccel.Instance> instances() {
        return table.instances();
    }

    public long instanceRevision() {
        return instanceRevision;
    }

    /** LOD table device address, or zero when LOD is disabled or no table has been published. */
    public long tableAddress() {
        return settings.enabled && table.instanceCount() > 0 ? table.address() : 0L;
    }

    public Stats stats() {
        int octreeTiles = 0;
        for (LodSectionTable.LodTileGeom geom : resident.values()) {
            if (geom.octree) {
                octreeTiles++;
            }
        }
        return new Stats(settings.enabled, resident.size(), inFlight.size(), diskLoading.size(),
                emptyTiles.size(), summaries.size(), publishedBuilds, diskLoadsCompleted,
                summaryExtractions, instanceRevision, octreeTiles);
    }

    /**
     * Invalidate all LOD state without joining old worker/GPU tasks. Old completions observe the epoch
     * change and retire their prepared resources instead of entering the new table.
     */
    public void clearAsync(RtContext ctx) {
        clearState(ctx, true);
    }

    /** Wait for all LOD worker/GPU/disk work before the device is made idle. */
    public void beginShutdown(RtContext ctx) {
        settings = Settings.DISABLED;
        dimension = "";
        namespace = "";
        epoch++;
        synchronized (dirtyLock) {
            dirtyChunks.clear();
        }
        if (diskCache != null) {
            diskCache.close(true);
            diskCache = null;
        }
        awaitActiveTasks();
        activeTileTasks.clear();
        tileRevisions.clear();
        BuildResult result;
        while ((result = completedBuilds.poll()) != null) {
            if (result.prepared != null) {
                shutdownPrepared.add(result.prepared);
            }
        }
        diskResults.clear();
        diskWriteResults.clear();
        invalidationResults.clear();
        inFlight.clear();
        inFlightTasks.clear();
        diskLoading.clear();
        diskLoadTokens.clear();
        diskWritesInFlight.clear();
        diskWriteTokens.clear();
        invalidationTokens.clear();
        diskMisses.clear();
        pendingInvalidations.clear();
        scheduledInvalidations.clear();
        pendingSummaryRebuilds.clear();
        lastPartialDispatchPass.clear();
        lastPartialAvailable.clear();
        pendingDiskWrites.clear();
        desiredTiles = List.of();
        desiredKeys.clear();
        desiredByKey.clear();
        emptyTiles.clear();
        partialTiles.clear();
        trackedTiles.clear();
        loadedChunks.clear();
        diskSummaries.clear();
        diskSummaryTiles.clear();
        pendingExtractions.clear();
        extractedLiveChunks.clear();
        proactiveExtractionQueue.clear();
        lastNearCoverageRevision = Long.MIN_VALUE;
        lastLoadedNearRevision = Long.MIN_VALUE;
        summaries.clear();
        tileRevisions.clear();
    }

    /** Destroy current LOD GPU resources after {@code vkDeviceWaitIdle}. */
    public void destroyAfterIdle() {
        for (LodSectionTable.LodTileGeom geom : resident.values()) {
            geom.destroy();
        }
        resident.clear();
        for (LodTileBuilder.PreparedTile prepared : shutdownPrepared) {
            prepared.destroy();
        }
        shutdownPrepared.clear();
        table.destroyAfterIdle();
        table.clearSlots();
        for (LodSectionTable.Generation generation : pendingGenerationRetirements) {
            generation.buffer().destroy();
        }
        pendingGenerationRetirements.clear();
        settings = Settings.DISABLED;
        dimension = "";
        namespace = "";
        instanceRevision++;
    }

    private void updateDesired(RtContext ctx, int pcx, int pcz, int near, int max,
                               boolean ownershipChanged, boolean dynamicNearCoverage,
                               LodTileLayout.NearOwnership nearOwnership) {
        int previousPlayerChunkX = playerChunkX;
        int previousPlayerChunkZ = playerChunkZ;
        int previousMaxDistance = maxDistance;
        boolean playerMoved = previousPlayerChunkX != Integer.MIN_VALUE
                && (previousPlayerChunkX != pcx || previousPlayerChunkZ != pcz);
        boolean maxChanged = previousMaxDistance >= 0 && previousMaxDistance != max;
        List<LodTileLayout.DesiredTile> next = dynamicNearCoverage
                ? LodTileLayout.desiredTiles(pcx, pcz, max, nearOwnership)
                : LodTileLayout.desiredTiles(pcx, pcz, near, max);
        if (next.size() > MAX_DESIRED_TILES) {
            next = new ArrayList<>(next.subList(0, MAX_DESIRED_TILES));
        }
        desiredTiles = next;
        desiredKeys = new LongOpenHashSet(next.size());
        desiredByKey = new Long2ObjectOpenHashMap<>(Math.max(16, next.size()));
        for (LodTileLayout.DesiredTile tile : next) {
            long key = tile.key().packed();
            desiredKeys.add(key);
            desiredByKey.put(key, tile);
        }

        LongOpenHashSet summaryTiles = new LongOpenHashSet();
        for (LongIterator it = summaries.keySet().iterator(); it.hasNext(); ) {
            long chunkKey = it.nextLong();
            summaryTiles.add(LodTileKey.containingChunk(
                    LodChunkSummary.keyX(chunkKey), LodChunkSummary.keyZ(chunkKey)).packed());
        }

        LongOpenHashSet removedTiles = new LongOpenHashSet();
        LongOpenHashSet rebuildTiles = new LongOpenHashSet();
        int quality = settings.quality();
        for (LodSectionTable.LodTileGeom geom : resident.values()) {
            LodTileLayout.DesiredTile desired = desiredByKey.get(geom.key.packed());
            if (desired == null) {
                removedTiles.add(geom.key.packed());
                continue;
            }
            int planned = plannedStride(desired, near, quality, geom.stride, geom.quality,
                    hysteresisActive);
            long currentMask = LodTileLayout.nearHaloMask(geom.key, nearOwnership);
            if (planned != geom.stride
                    || currentMask != geom.nearMask
                    || (ownershipChanged && (maxChanged
                    || (playerMoved
                    && (LodTileLayout.tileMayBeDistanceClipped(geom.key, previousPlayerChunkX,
                    previousPlayerChunkZ, previousMaxDistance)
                    || LodTileLayout.tileMayBeDistanceClipped(geom.key, pcx, pcz, max)))))) {
                rebuildTiles.add(geom.key.packed());
            }
        }

        for (LongIterator it = inFlight.keySet().iterator(); it.hasNext(); ) {
            long tileKey = it.nextLong();
            BuildTask task = inFlightTasks.get(tileKey);
            LodTileLayout.DesiredTile desired = desiredByKey.get(tileKey);
            if (desired == null || task == null) {
                removedTiles.add(tileKey);
                continue;
            }
            int planned = plannedStride(desired, near, quality, task.stride, task.quality,
                    hysteresisActive);
            long currentMask = LodTileLayout.nearHaloMask(task.tile, nearOwnership);
            if (planned != task.stride
                    || task.octree != settings.octreeEnabled()
                    || currentMask != task.nearMask
                    || (ownershipChanged && (maxChanged || task.maxDistance != max
                    || (playerMoved
                    && (LodTileLayout.tileMayBeDistanceClipped(task.tile, task.playerChunkX,
                    task.playerChunkZ, task.maxDistance)
                    || LodTileLayout.tileMayBeDistanceClipped(task.tile, pcx, pcz, max)))))) {
                rebuildTiles.add(tileKey);
            }
        }
        for (LongIterator it = removedTiles.iterator(); it.hasNext(); ) {
            invalidateTile(ctx, it.nextLong());
        }
        for (LongIterator it = rebuildTiles.iterator(); it.hasNext(); ) {
            scheduleRebuild(ctx, it.nextLong());
        }
        if (ownershipChanged) {
            emptyTiles.clear();
        } else {
            LongIterator it = emptyTiles.iterator();
            while (it.hasNext()) {
                if (!desiredKeys.contains(it.nextLong())) {
                    it.remove();
                }
            }
        }
        LongIterator partialIt = partialTiles.iterator();
        while (partialIt.hasNext()) {
            if (!desiredKeys.contains(partialIt.nextLong())) {
                partialIt.remove();
            }
        }
        LongIterator pendingIt = pendingSummaryRebuilds.iterator();
        while (pendingIt.hasNext()) {
            if (!desiredKeys.contains(pendingIt.nextLong())) {
                pendingIt.remove();
            }
        }
        LongArrayList stalePartialState = new LongArrayList();
        for (long key : lastPartialDispatchPass.keySet()) {
            if (!desiredKeys.contains(key)) {
                stalePartialState.add(key);
            }
        }
        for (LongIterator it = stalePartialState.iterator(); it.hasNext(); ) {
            long key = it.nextLong();
            lastPartialDispatchPass.remove(key);
            lastPartialAvailable.remove(key);
        }
        LongIterator trackedIt = trackedTiles.iterator();
        while (trackedIt.hasNext()) {
            long tileKey = trackedIt.nextLong();
            if (!summaryTiles.contains(tileKey)
                    && !resident.containsKey(tileKey) && !partialTiles.contains(tileKey)
                    && !emptyTiles.contains(tileKey) && !inFlight.containsKey(tileKey)
                    && diskSummaryTiles.get(tileKey) <= 0) {
                trackedIt.remove();
            }
        }
        pruneChunkBookkeeping();
        pruneTileRevisions();
    }

    /**
     * Incrementally reconcile tiles intersecting the near full-detail footprint when published near
     * chunk coverage changes without a player chunk-boundary crossing.
     */
    private void updateNearCoverage(RtContext ctx, int pcx, int pcz, int near, int max,
                                    LodTileLayout.NearOwnership nearOwnership) {
        if (max <= 0) {
            return;
        }
        int scanRadius = Math.min(max, near) + 1;
        int minTileX = Math.floorDiv(pcx - scanRadius, LodTileLayout.TILE_CHUNKS);
        int maxTileX = Math.floorDiv(pcx + scanRadius, LodTileLayout.TILE_CHUNKS);
        int minTileZ = Math.floorDiv(pcz - scanRadius, LodTileLayout.TILE_CHUNKS);
        int maxTileZ = Math.floorDiv(pcz + scanRadius, LodTileLayout.TILE_CHUNKS);
        boolean addedNewDesired = false;
        for (int tileX = minTileX; tileX <= maxTileX; tileX++) {
            int minChunkX = tileX * LodTileLayout.TILE_CHUNKS;
            int maxChunkX = minChunkX + LodTileLayout.TILE_CHUNKS - 1;
            for (int tileZ = minTileZ; tileZ <= maxTileZ; tileZ++) {
                int minChunkZ = tileZ * LodTileLayout.TILE_CHUNKS;
                int maxChunkZ = minChunkZ + LodTileLayout.TILE_CHUNKS - 1;
                int nearest = LodTileLayout.nearestChebyshev(pcx, pcz,
                        minChunkX, maxChunkX, minChunkZ, maxChunkZ);
                if (nearest > max) {
                    continue;
                }
                LodTileKey tile = new LodTileKey(tileX, tileZ);
                long tileKey = tile.packed();
                boolean fullyCovered = LodTileLayout.tileFullyNearOwnedWithinMax(
                        minChunkX, minChunkZ, pcx, pcz, max, nearOwnership);
                if (fullyCovered) {
                    if (desiredKeys.remove(tileKey)) {
                        desiredByKey.remove(tileKey);
                        invalidateTile(ctx, tileKey);
                    }
                    continue;
                }
                if (!desiredKeys.contains(tileKey)) {
                    addedNewDesired = true;
                    continue;
                }
                long mask = LodTileLayout.nearHaloMask(tile, nearOwnership);
                LodSectionTable.LodTileGeom geom = resident.get(tileKey);
                BuildTask task = inFlightTasks.get(tileKey);
                if ((geom != null && geom.nearMask != mask)
                        || (task != null && task.nearMask != mask)) {
                    scheduleRebuild(ctx, tileKey);
                } else if (emptyTiles.contains(tileKey)) {
                    emptyTiles.remove(tileKey);
                }
            }
        }
        if (addedNewDesired) {
            updateDesired(ctx, pcx, pcz, near, max, false, true, nearOwnership);
        }
    }

    private void pruneChunkBookkeeping() {
        LongIterator loadedIt = loadedChunks.iterator();
        while (loadedIt.hasNext()) {
            long chunkKey = loadedIt.nextLong();
            long tileKey = LodTileKey.containingChunk(
                    LodChunkSummary.keyX(chunkKey), LodChunkSummary.keyZ(chunkKey)).packed();
            if (!desiredKeys.contains(tileKey) && !trackedTiles.contains(tileKey)) {
                loadedIt.remove();
            }
        }
        LongIterator missIt = diskMisses.iterator();
        while (missIt.hasNext()) {
            long chunkKey = missIt.nextLong();
            long tileKey = LodTileKey.containingChunk(
                    LodChunkSummary.keyX(chunkKey), LodChunkSummary.keyZ(chunkKey)).packed();
            if (!desiredKeys.contains(tileKey) && !trackedTiles.contains(tileKey)
                    && !pendingInvalidations.contains(chunkKey)
                    && !scheduledInvalidations.contains(chunkKey)
                    && !pendingDiskWrites.containsKey(chunkKey)) {
                missIt.remove();
            }
        }
    }

    private void pruneTileRevisions() {
        LongArrayList removable = new LongArrayList();
        for (long tileKey : tileRevisions.keySet()) {
            if (desiredKeys.contains(tileKey) || resident.containsKey(tileKey)
                    || partialTiles.contains(tileKey) || emptyTiles.contains(tileKey)
                    || inFlight.containsKey(tileKey)) {
                continue;
            }
            synchronized (activeTaskLock) {
                if (activeTileTasks.get(tileKey) > 0) {
                    continue;
                }
            }
            removable.add(tileKey);
        }
        for (LongIterator it = removable.iterator(); it.hasNext(); ) {
            tileRevisions.remove(it.nextLong());
        }
    }

    /**
     * Rebuild every desired tile after a mesh-option toggle while keeping current summaries, disk state,
     * and visible geometry in place until replacements publish.
     */
    private void invalidateAllTilesForVisualChange(RtContext ctx) {
        LongOpenHashSet affected = new LongOpenHashSet();
        for (LongIterator it = resident.keySet().iterator(); it.hasNext(); ) {
            affected.add(it.nextLong());
        }
        for (LongIterator it = inFlight.keySet().iterator(); it.hasNext(); ) {
            affected.add(it.nextLong());
        }
        for (LongIterator it = emptyTiles.iterator(); it.hasNext(); ) {
            affected.add(it.nextLong());
        }
        for (LongIterator it = partialTiles.iterator(); it.hasNext(); ) {
            affected.add(it.nextLong());
        }
        for (LongIterator it = affected.iterator(); it.hasNext(); ) {
            invalidateSummaryDriven(ctx, it.nextLong());
        }
    }

    private void drainDirty(RtContext ctx) {
        LongArrayList dirty = new LongArrayList();
        synchronized (dirtyLock) {
            if (dirtyChunks.isEmpty()) {
                return;
            }
            for (LongIterator it = dirtyChunks.iterator(); it.hasNext(); ) {
                dirty.add(it.nextLong());
            }
            dirtyChunks.clear();
        }
        for (LongIterator it = dirty.iterator(); it.hasNext(); ) {
            long chunkKey = it.nextLong();
            extractedLiveChunks.remove(chunkKey);
            removeSummary(chunkKey);
            invalidateBoundaryDependentTiles(ctx, chunkKey);
            diskMisses.add(chunkKey);
            pendingInvalidations.add(chunkKey);
            pendingDiskWrites.remove(chunkKey);
            int cx = LodChunkSummary.keyX(chunkKey);
            int cz = LodChunkSummary.keyZ(chunkKey);
            scheduleRebuild(ctx, LodTileKey.containingChunk(cx, cz).packed());
            queueInvalidation(chunkKey);
        }
    }

    private void drainDiskResults(RtContext ctx) {
        DiskResult result;
        while ((result = diskResults.poll()) != null) {
            long chunkKey = LodChunkSummary.key(result.chunkX, result.chunkZ);
            long currentToken = diskLoadTokens.get(chunkKey);
            if (currentToken != result.token) {
                continue;
            }
            diskLoading.remove(chunkKey);
            diskLoadTokens.remove(chunkKey);
            if (result.result.failure() != null) {
                diskMisses.add(chunkKey);
                queueInvalidation(chunkKey);
                continue;
            }
            if (result.result.summary() == null) {
                diskMisses.add(chunkKey);
                continue;
            }
            if (pendingInvalidations.contains(chunkKey)
                    || scheduledInvalidations.contains(chunkKey)
                    || pendingDiskWrites.containsKey(chunkKey)
                    || diskWritesInFlight.contains(chunkKey)) {
                diskMisses.add(chunkKey);
                continue;
            }
            if (!summaries.containsKey(chunkKey)) {
                putSummary(ctx, result.result.summary(), true);
                diskLoadsCompleted++;
            } else {
                clearDiskMissIfSafe(chunkKey);
            }
        }
    }

    private void publishCompleted(RtContext ctx) {
        GraphicsUse lastGraphicsUse = ctx.gpuExecutor().latestGraphicsUse();
        ArrayList<LodSectionTable.LodTileGeom> writes = new ArrayList<>();
        ArrayList<RtGpuExecutor.Build> buildsToPublish = new ArrayList<>();
        boolean instancesChanged = false;
        BuildResult result;
        while ((result = completedBuilds.poll()) != null) {
            BuildTask task = result.task;
            long tileKey = task.tile.packed();
            long expected = inFlight.get(tileKey);
            boolean tokenValid = expected == task.token;
            boolean revisionValid = task.tileRevision == currentTileRevision(tileKey);
            boolean current = tokenValid && revisionValid && task.epoch == epoch
                    && desiredKeys.contains(tileKey);
            boolean valid = current && result.failure == null;
            if (!valid) {
                if (tokenValid) {
                    inFlight.remove(tileKey);
                    inFlightTasks.remove(tileKey);
                    RtFrameStats.FRAME.count("terrainMaterialEpochRejects", 1);
                }
                if (result.prepared != null) {
                    destroyPrepared(ctx, result.prepared);
                }
                if (result.failure != null && current) {
                    throw new RuntimeException("RT terrain LOD build failed for tile "
                            + task.tile.x() + "," + task.tile.z(), result.failure);
                }
                continue;
            }
            inFlight.remove(tileKey);
            inFlightTasks.remove(tileKey);
            if (result.empty) {
                LodSectionTable.LodTileGeom previous = resident.remove(tileKey);
                if (previous != null) {
                    table.removeInstance(previous);
                    table.freeSlot(previous);
                    ctx.gpuExecutor().retireAfterGraphics(lastGraphicsUse, previous::destroy);
                    instancesChanged = true;
                }
                emptyTiles.add(tileKey);
                partialTiles.remove(tileKey);
                continue;
            }
            if (result.prepared == null) {
                continue;
            }
            LodSectionTable.LodTileGeom previous = resident.remove(tileKey);
            if (previous != null) {
                table.removeInstance(previous);
                table.freeSlot(previous);
                ctx.gpuExecutor().retireAfterGraphics(lastGraphicsUse, previous::destroy);
                instancesChanged = true;
            }
            LodSectionTable.LodTileGeom geom = new LodSectionTable.LodTileGeom(task.tile,
                    result.prepared.blas.accel, result.prepared.prims,
                    result.prepared.baseX, result.prepared.baseY, result.prepared.baseZ, task.stride,
                    result.prepared.waterTriBase, task.octree, task.quality, task.nearMask);
            geom.slot = table.allocateSlot();
            table.addInstance(geom, rebaseX, rebaseY, rebaseZ);
            resident.put(tileKey, geom);
            emptyTiles.remove(tileKey);
            writes.add(geom);
            buildsToPublish.add(result.build);
            instancesChanged = true;
            publishedBuilds++;
            RtFrameStats.FRAME.count("terrainBuildsCompleted", 1);
        }
        if (!writes.isEmpty()) {
            LodSectionTable.Generation old = null;
            try {
                old = table.beginWrite(ctx, table.slotCount());
                for (LodSectionTable.LodTileGeom geom : writes) {
                    table.write(geom);
                }
                table.flushWrites();
                if (old != null) {
                    retireGeneration(ctx, lastGraphicsUse, old);
                    old = null;
                }
                for (RtGpuExecutor.Build build : buildsToPublish) {
                    ctx.gpuExecutor().markPublished(build);
                }
            } catch (Throwable t) {
                if (old != null) {
                    retireGeneration(ctx, lastGraphicsUse, old);
                    old = null;
                }
                for (LodSectionTable.LodTileGeom geom : writes) {
                    if (resident.remove(geom.key.packed()) == geom) {
                        table.removeInstance(geom);
                        table.freeSlot(geom);
                        geom.destroy();
                    }
                }
                throw t;
            }
        }
        if (instancesChanged) {
            instanceRevision++;
        }
    }

    private void dispatchTiles(RtContext ctx, ClientLevel level, Minecraft mc,
                               int pcx, int pcz, int near, int max,
                               LodTileLayout.NearOwnership nearOwnership,
                               LongOpenHashSet loadedNearColumns, long loadedNearRevision) {
        dispatchPass++;
        int buildBudget = CausticaConfig.Rt.Terrain.LOD_BUILD_BUDGET_PER_PASS.value();
        int maxInflight = CausticaConfig.Rt.Terrain.LOD_MAX_INFLIGHT.value();
        if (buildBudget <= 0 || maxInflight <= 0) {
            return;
        }
        ClientChunkCache chunkSource = level.getChunkSource();
        int[] extractionBudget = {MAX_SUMMARY_EXTRACTIONS_PER_PASS};
        processPendingExtractions(ctx, level, chunkSource, mc.getBlockColors(), extractionBudget);
        pollLoadedTransitions(ctx, chunkSource);
        boolean dispatchBuilds = activeTaskCount() < maxInflight;
        int[] diskBudget = {MAX_DISK_LOADS_PER_PASS};
        int worldMinY = level.getMinY();
        int worldHeight = level.getHeight();
        int quality = settings.quality();
        boolean octreeEnabled = settings.octreeEnabled();
        LodMesher.Options meshOptions = new LodMesher.Options(settings.emissive(),
                settings.sideMaterials(), settings.slopeNormals());
        if (dispatchBuilds) {
            for (LodTileLayout.DesiredTile desired : desiredTiles) {
                if (buildBudget <= 0 || activeTaskCount() >= maxInflight) {
                    break;
                }
                long tileKey = desired.key().packed();
                if (!desiredKeys.contains(tileKey)) {
                    continue;
                }
                boolean hasResident = resident.containsKey(tileKey);
                boolean dirtyPending = pendingSummaryRebuilds.contains(tileKey);
                if (hasResident || emptyTiles.contains(tileKey) || partialTiles.contains(tileKey)
                        || inFlight.containsKey(tileKey) || diskSummaryTiles.get(tileKey) > 0) {
                    trackedTiles.add(tileKey);
                }
                if ((hasResident && !dirtyPending) || emptyTiles.contains(tileKey)
                        || inFlight.containsKey(tileKey)) {
                    continue;
                }
                int stride = desired.sampleStride(near, quality);
                LodSectionTable.LodTileGeom existingGeom = resident.get(tileKey);
                if (existingGeom != null) {
                    stride = plannedStride(desired, near, quality, existingGeom.stride,
                            existingGeom.quality, hysteresisActive);
                }
                LodChunkSummary[] tileSummaries = new LodChunkSummary[16];
                int available = 0;
                for (int localZ = 0; localZ < 4; localZ++) {
                    for (int localX = 0; localX < 4; localX++) {
                        int chunkX = desired.key().x() * LodTileLayout.TILE_CHUNKS + localX;
                        int chunkZ = desired.key().z() * LodTileLayout.TILE_CHUNKS + localZ;
                        LodChunkSummary summary = summaryFor(ctx, level, chunkSource, chunkX, chunkZ,
                                mc.getBlockColors(), extractionBudget, diskBudget);
                        if (summary != null) {
                            tileSummaries[localZ * 4 + localX] = summary;
                            available++;
                        }
                    }
                }
                if (available == 0) {
                    if (hasResident && dirtyPending) {
                        if (tileAwaitingData(tileKey)) {
                            continue;
                        }
                        invalidateTile(ctx, tileKey);
                        emptyTiles.add(tileKey);
                        trackedTiles.add(tileKey);
                    } else {
                        pendingSummaryRebuilds.remove(tileKey);
                    }
                    continue;
                }
                trackedTiles.add(tileKey);
                boolean partial = available < LodTileLayout.TILE_CHUNKS * LodTileLayout.TILE_CHUNKS;
                if (partial) {
                    partialTiles.add(tileKey);
                    if (hasResident && dirtyPending && tileAwaitingData(tileKey)) {
                        continue;
                    }
                    if (lastPartialDispatchPass.containsKey(tileKey)
                            && dispatchPass - lastPartialDispatchPass.get(tileKey)
                            < PARTIAL_REBUILD_INTERVAL_PASSES) {
                        continue;
                    }
                } else {
                    partialTiles.remove(tileKey);
                }
                pendingSummaryRebuilds.remove(tileKey);
                LodChunkSummary[] halo = buildHalo(desired.key(), tileSummaries);
                LodMesher.BoundaryContext boundary = new LodMesher.BoundaryContext(halo,
                        neighborStride(desired.key(), 1, 0, near, quality),
                        neighborStride(desired.key(), -1, 0, near, quality),
                        neighborStride(desired.key(), 0, 1, near, quality),
                        neighborStride(desired.key(), 0, -1, near, quality));
                long nearMask = LodTileLayout.nearHaloMask(desired.key(), nearOwnership);
                dispatchBuild(ctx, desired, stride, quality, tileSummaries, boundary, meshOptions,
                        pcx, pcz, near, max, nearMask, worldMinY, worldHeight,
                        octreeEnabled && tileSupportsOctree(tileSummaries));
                if (partial) {
                    lastPartialDispatchPass.put(tileKey, dispatchPass);
                    lastPartialAvailable.put(tileKey, available);
                } else {
                    lastPartialDispatchPass.remove(tileKey);
                    lastPartialAvailable.remove(tileKey);
                }
                buildBudget--;
            }
        }
        proactivelyExtractLoadedChunks(ctx, level, chunkSource, mc.getBlockColors(),
                loadedNearColumns, loadedNearRevision, pcx, pcz, extractionBudget);
    }

    /**
     * Extract and persist summaries for loaded near chunks before they unload, prioritizing outer
     * chunks closest to the near/LOD transition so newly exposed border chunks have immediate data.
     */
    private void proactivelyExtractLoadedChunks(RtContext ctx, ClientLevel level,
                                                ClientChunkCache chunkSource,
                                                net.minecraft.client.color.block.BlockColors colors,
                                                LongOpenHashSet loadedNearColumns,
                                                long loadedNearRevision,
                                                int pcx, int pcz,
                                                int[] extractionBudget) {
        if (loadedNearColumns == null || loadedNearColumns.isEmpty()) {
            return;
        }
        if (loadedNearRevision != lastLoadedNearRevision) {
            lastLoadedNearRevision = loadedNearRevision;
            proactiveExtractionQueue.clear();
            for (LongIterator it = loadedNearColumns.iterator(); it.hasNext(); ) {
                long chunkKey = it.nextLong();
                if (!extractedLiveChunks.contains(chunkKey)
                        && (!summaries.containsKey(chunkKey) || diskSummaries.contains(chunkKey))) {
                    proactiveExtractionQueue.add(chunkKey);
                }
            }
            if (proactiveExtractionQueue.size() > 1) {
                // Ascending distance so popping from the tail extracts outermost chunks first.
                proactiveExtractionQueue.sort((a, b) -> {
                    int da = Math.max(Math.abs(LodChunkSummary.keyX(a) - pcx),
                            Math.abs(LodChunkSummary.keyZ(a) - pcz));
                    int db = Math.max(Math.abs(LodChunkSummary.keyX(b) - pcx),
                            Math.abs(LodChunkSummary.keyZ(b) - pcz));
                    return Integer.compare(da, db);
                });
            }
        }
        int budget = Math.min(extractionBudget[0], MAX_PROACTIVE_EXTRACTIONS_PER_PASS);
        if (budget <= 0 || proactiveExtractionQueue.isEmpty()) {
            return;
        }
        long deadline = System.nanoTime() + PROACTIVE_EXTRACTION_BUDGET_NANOS;
        while (budget > 0 && !proactiveExtractionQueue.isEmpty()) {
            long chunkKey = proactiveExtractionQueue.removeLong(proactiveExtractionQueue.size() - 1);
            if (extractedLiveChunks.contains(chunkKey)) {
                continue;
            }
            int chunkX = LodChunkSummary.keyX(chunkKey);
            int chunkZ = LodChunkSummary.keyZ(chunkKey);
            if (!chunkSource.hasChunk(chunkX, chunkZ)) {
                continue;
            }
            LodChunkSummary existing = summaries.get(chunkKey);
            if (existing != null && !diskSummaries.contains(chunkKey)) {
                extractedLiveChunks.add(chunkKey);
                continue;
            }
            LodChunkSummary extracted = LodSummaryExtractor.extract(level, chunkX, chunkZ, colors);
            if (extracted != null) {
                extractedLiveChunks.add(chunkKey);
                putSummary(ctx, extracted, false);
                summaryExtractions++;
                scheduleDiskWrite(extracted);
                budget--;
                extractionBudget[0]--;
                if (System.nanoTime() >= deadline) {
                    break;
                }
            }
        }
    }

    private static boolean tileSupportsOctree(LodChunkSummary[] summaries) {
        boolean any = false;
        for (LodChunkSummary summary : summaries) {
            if (summary == null) {
                continue;
            }
            if (!summary.hasOctree()) {
                return false;
            }
            any = true;
        }
        return any;
    }

    private LodChunkSummary[] buildHalo(LodTileKey tile, LodChunkSummary[] tileSummaries) {
        LodChunkSummary[] halo = new LodChunkSummary[36];
        int tileChunkX = tile.x() * LodTileLayout.TILE_CHUNKS;
        int tileChunkZ = tile.z() * LodTileLayout.TILE_CHUNKS;
        for (int hz = 0; hz < 6; hz++) {
            for (int hx = 0; hx < 6; hx++) {
                int localX = hx - 1;
                int localZ = hz - 1;
                if (localX >= 0 && localX < LodTileLayout.TILE_CHUNKS
                        && localZ >= 0 && localZ < LodTileLayout.TILE_CHUNKS) {
                    halo[hz * 6 + hx] = tileSummaries[localZ * LodTileLayout.TILE_CHUNKS + localX];
                } else {
                    halo[hz * 6 + hx] = summaries.get(LodChunkSummary.key(
                            tileChunkX + localX, tileChunkZ + localZ));
                }
            }
        }
        return halo;
    }

    private int neighborStride(LodTileKey tile, int deltaX, int deltaZ, int near, int quality) {
        LodTileLayout.DesiredTile neighbor = desiredByKey.get(
                new LodTileKey(tile.x() + deltaX, tile.z() + deltaZ).packed());
        if (neighbor == null) {
            return 0;
        }
        LodSectionTable.LodTileGeom geom = resident.get(neighbor.key().packed());
        if (geom != null) {
            return plannedStride(neighbor, near, quality, geom.stride, geom.quality,
                    hysteresisActive);
        }
        BuildTask task = inFlightTasks.get(neighbor.key().packed());
        if (task != null) {
            return plannedStride(neighbor, near, quality, task.stride, task.quality,
                    hysteresisActive);
        }
        return neighbor.sampleStride(near, quality);
    }

    /** True while any chunk of the tile is still awaiting an extraction or disk-cache result. */
    private boolean tileAwaitingData(long tileKey) {
        LodTileKey tile = LodTileKey.fromPacked(tileKey);
        int firstChunkX = tile.x() * LodTileLayout.TILE_CHUNKS;
        int firstChunkZ = tile.z() * LodTileLayout.TILE_CHUNKS;
        for (int localZ = 0; localZ < LodTileLayout.TILE_CHUNKS; localZ++) {
            for (int localX = 0; localX < LodTileLayout.TILE_CHUNKS; localX++) {
                long chunkKey = LodChunkSummary.key(firstChunkX + localX, firstChunkZ + localZ);
                if (pendingExtractions.contains(chunkKey) || diskLoading.contains(chunkKey)) {
                    return true;
                }
                if (diskCache != null && !diskMisses.contains(chunkKey)
                        && !pendingInvalidations.contains(chunkKey)
                        && !scheduledInvalidations.contains(chunkKey)
                        && !pendingDiskWrites.containsKey(chunkKey)
                        && !diskWritesInFlight.contains(chunkKey)
                        && !loadedChunks.contains(chunkKey)) {
                    return true;
                }
            }
        }
        return false;
    }

    private LodChunkSummary summaryFor(RtContext ctx, ClientLevel level, ClientChunkCache chunkSource,
                                       int chunkX, int chunkZ, net.minecraft.client.color.block.BlockColors colors,
                                       int[] extractionBudget, int[] diskBudget) {
        long key = LodChunkSummary.key(chunkX, chunkZ);
        long tileKey = LodTileKey.containingChunk(chunkX, chunkZ).packed();
        boolean loaded = chunkSource.hasChunk(chunkX, chunkZ);
        observeChunkLoadState(ctx, key, tileKey, loaded);
        LodChunkSummary cached = summaries.get(key);
        if (cached != null) {
            if (loaded && diskSummaries.contains(key)) {
                if (extractionBudget[0] <= 0) {
                    pendingExtractions.add(key);
                    return cached;
                }
                extractionBudget[0]--;
                LodChunkSummary extracted = LodSummaryExtractor.extract(level, chunkX, chunkZ, colors);
                if (extracted != null) {
                    extractedLiveChunks.add(key);
                    putSummary(ctx, extracted, false);
                    pendingExtractions.remove(key);
                    summaryExtractions++;
                    scheduleDiskWrite(extracted);
                    return extracted;
                }
            }
            return cached;
        }
        if (loaded && extractionBudget[0] <= 0) {
            pendingExtractions.add(key);
        } else if (loaded) {
            extractionBudget[0]--;
            LodChunkSummary extracted = LodSummaryExtractor.extract(level, chunkX, chunkZ, colors);
            if (extracted != null) {
                extractedLiveChunks.add(key);
                putSummary(ctx, extracted, false);
                pendingExtractions.remove(key);
                summaryExtractions++;
                scheduleDiskWrite(extracted);
                return extracted;
            }
        }
        if (diskMisses.contains(key) || diskCache == null || diskBudget[0] <= 0
                || diskLoading.contains(key) || pendingInvalidations.contains(key)
                || scheduledInvalidations.contains(key) || pendingDiskWrites.containsKey(key)
                || diskWritesInFlight.contains(key)) {
            return null;
        }
        diskBudget[0]--;
        long requestToken = ++diskLoadToken;
        if (diskCache.tryLoadAsync(chunkX, chunkZ, result ->
                diskResults.add(new DiskResult(requestToken,
                        result.chunkX(), result.chunkZ(), result)))) {
            diskLoading.add(key);
            diskLoadTokens.put(key, requestToken);
        } else {
            diskBudget[0]++;
        }
        return null;
    }

    private void dispatchBuild(RtContext ctx, LodTileLayout.DesiredTile desired, int stride,
                               int quality, LodChunkSummary[] summaries,
                               LodMesher.BoundaryContext boundary,
                               LodMesher.Options meshOptions,
                               int pcx, int pcz, int near, int max, long nearMask, int worldMinY,
                               int worldHeight, boolean octree) {
        long token = ++buildToken;
        long tileKey = desired.key().packed();
        trackedTiles.add(tileKey);
        long tileRevision = currentTileRevision(tileKey);
        BuildTask task = new BuildTask(desired.key(), token, tileRevision, epoch, stride,
                pcx, pcz, near, max, nearMask, ctx, octree, quality);
        inFlight.put(tileKey, token);
        inFlightTasks.put(tileKey, task);
        beginActiveTask(tileKey);
        try {
            RtWorkerPool.INSTANCE.submit(() -> {
                LodTileBuilder.PreparedTile prepared = null;
                try {
                    if (!isCurrent(task)) {
                        finishBuild(task, null, null, null, true);
                        return;
                    }
                    LodTileLayout.NearOwnership ownership =
                            LodTileLayout.ownershipFromHaloMask(task.tile, task.nearMask);
                    LodMesher.LodTileMesh mesh;
                    if (task.octree) {
                        mesh = LodVoxelMesher.build(task.tile, task.stride,
                                summaries, ownership, task.playerChunkX, task.playerChunkZ,
                                task.maxDistance, worldMinY, worldHeight, boundary, meshOptions);
                    } else {
                        mesh = LodMesher.build(task.tile, task.stride,
                                summaries, ownership, task.playerChunkX, task.playerChunkZ,
                                task.maxDistance, worldMinY, boundary, meshOptions);
                    }
                    if (!isCurrent(task)) {
                        finishBuild(task, null, null, null, true);
                        return;
                    }
                    if (mesh.isEmpty()) {
                        finishBuild(task, null, null, null, true);
                        return;
                    }
                    prepared = LodTileBuilder.prepare(ctx, task.tile, mesh,
                            "terrain LOD tile " + task.tile.x() + "," + task.tile.z());
                    if (!isCurrent(task)) {
                        destroyPrepared(ctx, prepared);
                        finishBuild(task, null, null, null, true);
                        return;
                    }
                    submitGpuBuild(ctx, task, prepared);
                } catch (Throwable t) {
                    if (prepared != null) {
                        destroyPrepared(ctx, prepared);
                    }
                    finishBuild(task, null, null, t, false);
                }
            });
        } catch (Throwable t) {
            inFlight.remove(tileKey);
            inFlightTasks.remove(tileKey);
            finishActiveTask(tileKey);
            throw t;
        }
    }

    private void submitGpuBuild(RtContext ctx, BuildTask task, LodTileBuilder.PreparedTile prepared) {
        try {
            ctx.gpuExecutor().submit(
                    () -> !isCurrent(task),
                    cmd -> {
                        LodTileBuilder.recordUpload(cmd, prepared);
                        RtAccel.recordBlasBuilds(ctx, cmd, List.of(prepared.blas));
                    },
                    () -> {
                        prepared.releaseBuildInputs();
                    },
                    (build, failure) -> {
                        if (failure != null || !isCurrent(task)) {
                            destroyPrepared(ctx, prepared);
                            finishBuild(task, null, null, failure, false);
                        } else {
                            finishBuild(task, prepared, build, null, false);
                        }
                    });
        } catch (Throwable t) {
            destroyPrepared(ctx, prepared);
            finishBuild(task, null, null, t, false);
        }
    }

    private void finishBuild(BuildTask task, LodTileBuilder.PreparedTile prepared,
                             RtGpuExecutor.Build build, Throwable failure, boolean empty) {
        try {
            if (!isCurrent(task)) {
                if (prepared != null) {
                    destroyPrepared(task.ctx, prepared);
                }
                return;
            }
            completedBuilds.add(new BuildResult(task, prepared, build, failure, empty));
        } finally {
            finishActiveTask(task.tile.packed());
        }
    }

    private boolean isCurrent(BuildTask task) {
        return task.epoch == epoch
                && task.tileRevision == currentTileRevision(task.tile.packed());
    }

    private void beginActiveTask(long tileKey) {
        synchronized (activeTaskLock) {
            activeTasks++;
            activeTileTasks.addTo(tileKey, 1);
        }
    }

    private void finishActiveTask(long tileKey) {
        synchronized (activeTaskLock) {
            if (--activeTasks < 0) {
                throw new IllegalStateException("RT terrain LOD active-task underflow");
            }
            int tileTasks = activeTileTasks.get(tileKey) - 1;
            if (tileTasks <= 0) {
                activeTileTasks.remove(tileKey);
            } else {
                activeTileTasks.put(tileKey, tileTasks);
            }
            if (activeTasks == 0) {
                activeTaskLock.notifyAll();
            }
        }
    }

    private void awaitActiveTasks() {
        synchronized (activeTaskLock) {
            while (activeTasks != 0) {
                try {
                    activeTaskLock.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while joining RT terrain LOD tasks", e);
                }
            }
        }
    }

    private int activeTaskCount() {
        synchronized (activeTaskLock) {
            return activeTasks;
        }
    }

    private long currentTileRevision(long tileKey) {
        return tileRevisions.getOrDefault(tileKey, 0L);
    }

    private void bumpTileRevision(long tileKey) {
        tileRevisions.merge(tileKey, 1L, Long::sum);
    }

    private int plannedStride(LodTileLayout.DesiredTile desired, int near, int quality,
                              int currentStride, int currentQuality, boolean allowHysteresis) {
        if (currentStride <= 0 || currentQuality != quality || !allowHysteresis) {
            return desired.sampleStride(near, quality);
        }
        return LodTileLayout.sampleStrideWithHysteresis(
                desired.nearestChunkDistance(), near, quality, currentStride);
    }

    /**
     * Keep visible geometry in place while scheduling a replacement build. In-flight work for the
     * tile is cancelled through the revision bump; the resident geometry is retired atomically when
     * the replacement publishes.
     */
    private void scheduleRebuild(RtContext ctx, long tileKey) {
        if (!desiredKeys.contains(tileKey)) {
            invalidateTile(ctx, tileKey);
            return;
        }
        bumpTileRevision(tileKey);
        inFlight.remove(tileKey);
        inFlightTasks.remove(tileKey);
        emptyTiles.remove(tileKey);
        partialTiles.remove(tileKey);
        lastPartialDispatchPass.remove(tileKey);
        lastPartialAvailable.remove(tileKey);
        if (resident.containsKey(tileKey)) {
            pendingSummaryRebuilds.add(tileKey);
            trackedTiles.add(tileKey);
        } else {
            pendingSummaryRebuilds.remove(tileKey);
        }
    }

    /**
     * Reject every worker/GPU task for {@code tileKey} and drop its published and pending state. The
     * revision bump is the cancellation token observed by tasks that are already running.
     */
    private void invalidateTile(RtContext ctx, long tileKey) {
        bumpTileRevision(tileKey);
        LodSectionTable.LodTileGeom geom = resident.get(tileKey);
        if (geom != null) {
            removeResident(ctx, geom);
        }
        inFlight.remove(tileKey);
        inFlightTasks.remove(tileKey);
        emptyTiles.remove(tileKey);
        partialTiles.remove(tileKey);
        pendingSummaryRebuilds.remove(tileKey);
        lastPartialDispatchPass.remove(tileKey);
        lastPartialAvailable.remove(tileKey);
    }

    /**
     * Summary content changed without invalidating the whole tile's frame of reference. Keep the visible
     * tile in place until its replacement build publishes, and coalesce partial-tile refinements so one
     * arriving chunk does not repeatedly tear down and rebuild the same tile.
     */
    private void invalidateSummaryDriven(RtContext ctx, long tileKey) {
        if (!desiredKeys.contains(tileKey)) {
            return;
        }
        if (!resident.containsKey(tileKey) && inFlight.containsKey(tileKey)
                && partialTiles.contains(tileKey)) {
            pendingSummaryRebuilds.add(tileKey);
            trackedTiles.add(tileKey);
            return;
        }
        if (resident.containsKey(tileKey) || inFlight.containsKey(tileKey)) {
            bumpTileRevision(tileKey);
            inFlight.remove(tileKey);
            inFlightTasks.remove(tileKey);
            pendingSummaryRebuilds.add(tileKey);
            trackedTiles.add(tileKey);
            return;
        }
        invalidateTile(ctx, tileKey);
    }

    /** A boundary chunk summary change can alter adjacent tiles' shared seam walls. */
    private void invalidateBoundaryDependentTiles(RtContext ctx, long chunkKey) {
        int chunkX = LodChunkSummary.keyX(chunkKey);
        int chunkZ = LodChunkSummary.keyZ(chunkKey);
        int localX = Math.floorMod(chunkX, LodTileLayout.TILE_CHUNKS);
        int localZ = Math.floorMod(chunkZ, LodTileLayout.TILE_CHUNKS);
        LodTileKey base = LodTileKey.containingChunk(chunkX, chunkZ);
        if (localX == 0) {
            invalidateSummaryDriven(ctx, new LodTileKey(base.x() - 1, base.z()).packed());
        } else if (localX == LodTileLayout.TILE_CHUNKS - 1) {
            invalidateSummaryDriven(ctx, new LodTileKey(base.x() + 1, base.z()).packed());
        }
        if (localZ == 0) {
            invalidateSummaryDriven(ctx, new LodTileKey(base.x(), base.z() - 1).packed());
        } else if (localZ == LodTileLayout.TILE_CHUNKS - 1) {
            invalidateSummaryDriven(ctx, new LodTileKey(base.x(), base.z() + 1).packed());
        }
    }

    private void processPendingExtractions(RtContext ctx, ClientLevel level,
                                           ClientChunkCache chunkSource,
                                           net.minecraft.client.color.block.BlockColors colors,
                                           int[] extractionBudget) {
        if (pendingExtractions.isEmpty()) {
            return;
        }
        LongArrayList pending = new LongArrayList(pendingExtractions.size());
        for (LongIterator it = pendingExtractions.iterator(); it.hasNext(); ) {
            pending.add(it.nextLong());
        }
        for (LongIterator it = pending.iterator(); it.hasNext(); ) {
            if (extractionBudget[0] <= 0) {
                break;
            }
            long chunkKey = it.nextLong();
            int chunkX = LodChunkSummary.keyX(chunkKey);
            int chunkZ = LodChunkSummary.keyZ(chunkKey);
            long tileKey = LodTileKey.containingChunk(chunkX, chunkZ).packed();
            boolean loadedNow = chunkSource.hasChunk(chunkX, chunkZ);
            observeChunkLoadState(ctx, chunkKey, tileKey, loadedNow);
            if (!desiredKeys.contains(tileKey) || !loadedNow) {
                pendingExtractions.remove(chunkKey);
                continue;
            }
            LodChunkSummary existing = summaries.get(chunkKey);
            if (existing != null && !diskSummaries.contains(chunkKey)) {
                pendingExtractions.remove(chunkKey);
                continue;
            }
            extractionBudget[0]--;
            LodChunkSummary extracted = LodSummaryExtractor.extract(level, chunkX, chunkZ, colors);
            pendingExtractions.remove(chunkKey);
            if (extracted != null) {
                extractedLiveChunks.add(chunkKey);
                putSummary(ctx, extracted, false);
                summaryExtractions++;
                scheduleDiskWrite(extracted);
            }
        }
    }

    private void pollLoadedTransitions(RtContext ctx, ClientChunkCache chunkSource) {
        if (trackedTiles.isEmpty()) {
            return;
        }
        LongArrayList tracked = new LongArrayList(trackedTiles.size());
        for (LongIterator it = trackedTiles.iterator(); it.hasNext(); ) {
            tracked.add(it.nextLong());
        }
        for (LongIterator it = tracked.iterator(); it.hasNext(); ) {
            long tileKey = it.nextLong();
            pollTileLoadTransitions(ctx, LodTileKey.fromPacked(tileKey), chunkSource);
        }
    }

    private void pollTileLoadTransitions(RtContext ctx, LodTileKey tile,
                                         ClientChunkCache chunkSource) {
        long tileKey = tile.packed();
        int firstChunkX = tile.x() * LodTileLayout.TILE_CHUNKS;
        int firstChunkZ = tile.z() * LodTileLayout.TILE_CHUNKS;
        for (int localZ = 0; localZ < LodTileLayout.TILE_CHUNKS; localZ++) {
            for (int localX = 0; localX < LodTileLayout.TILE_CHUNKS; localX++) {
                int chunkX = firstChunkX + localX;
                int chunkZ = firstChunkZ + localZ;
                long chunkKey = LodChunkSummary.key(chunkX, chunkZ);
                boolean loaded = chunkSource.hasChunk(chunkX, chunkZ);
                observeChunkLoadState(ctx, chunkKey, tileKey, loaded);
            }
        }
    }

    /**
     * Reconcile one chunk's loaded state with the cached summary and tile state. Loading a chunk
     * marks any existing summary for live refresh without dropping visible geometry; unloading keeps
     * the live summary in memory as a fallback while marking it for refresh on a future reload.
     */
    private void observeChunkLoadState(RtContext ctx, long chunkKey, long tileKey, boolean loaded) {
        boolean wasLoaded = loadedChunks.contains(chunkKey);
        if (loaded == wasLoaded) {
            return;
        }
        if (loaded) {
            loadedChunks.add(chunkKey);
            extractedLiveChunks.remove(chunkKey);
            if (summaries.containsKey(chunkKey)) {
                addDiskSummary(chunkKey);
                pendingExtractions.add(chunkKey);
            }
            clearDiskMissIfSafe(chunkKey);
            if (tileHasLoadSensitiveState(tileKey)) {
                trackedTiles.add(tileKey);
            }
        } else {
            loadedChunks.remove(chunkKey);
            pendingExtractions.remove(chunkKey);
            extractedLiveChunks.remove(chunkKey);
            if (summaries.containsKey(chunkKey)) {
                addDiskSummary(chunkKey);
            }
        }
    }

    private boolean tileHasLoadSensitiveState(long tileKey) {
        return resident.containsKey(tileKey) || inFlight.containsKey(tileKey)
                || partialTiles.contains(tileKey) || emptyTiles.contains(tileKey);
    }

    private void retryPendingGenerationRetirements(RtContext ctx) {
        if (pendingGenerationRetirements.isEmpty()) {
            return;
        }
        GraphicsUse lastGraphicsUse = ctx.gpuExecutor().latestGraphicsUse();
        for (int i = 0; i < pendingGenerationRetirements.size(); ) {
            LodSectionTable.Generation generation = pendingGenerationRetirements.get(i);
            try {
                ctx.gpuExecutor().retireAfterGraphics(lastGraphicsUse,
                        () -> table.recycleGeneration(generation));
                pendingGenerationRetirements.remove(i);
            } catch (Throwable ignored) {
                break;
            }
        }
    }

    private boolean retireGeneration(RtContext ctx, GraphicsUse lastGraphicsUse,
                                     LodSectionTable.Generation generation) {
        try {
            ctx.gpuExecutor().retireAfterGraphics(lastGraphicsUse,
                    () -> table.recycleGeneration(generation));
            return true;
        } catch (Throwable ignored) {
            pendingGenerationRetirements.add(generation);
            return false;
        }
    }

    private void removeResident(RtContext ctx, LodSectionTable.LodTileGeom geom) {
        if (resident.remove(geom.key.packed()) != geom) {
            return;
        }
        table.removeInstance(geom);
        table.freeSlot(geom);
        ctx.gpuExecutor().retireAfterGraphics(ctx.gpuExecutor().latestGraphicsUse(), geom::destroy);
        instanceRevision++;
    }

    private void destroyPrepared(RtContext ctx, LodTileBuilder.PreparedTile prepared) {
        if (prepared == null) {
            return;
        }
        if (ctx == null) {
            prepared.destroy();
            return;
        }
        try {
            ctx.gpuExecutor().retireUnpublished(prepared::destroy);
        } catch (Throwable t) {
            prepared.destroy();
        }
    }

    private void putSummary(RtContext ctx, LodChunkSummary summary, boolean fromDisk) {
        long chunkKey = LodChunkSummary.key(summary.chunkX(), summary.chunkZ());
        long tileKey = LodTileKey.containingChunk(summary.chunkX(), summary.chunkZ()).packed();
        trackedTiles.add(tileKey);
        if (fromDisk) {
            addDiskSummary(chunkKey);
        } else if (diskSummaries.remove(chunkKey)) {
            removeDiskSummaryTile(chunkKey);
        }
        summaries.putAndMoveToLast(chunkKey, summary);
        invalidateBoundaryDependentTiles(ctx, chunkKey);
        while (summaries.size() > MAX_SUMMARIES) {
            long evictedKey = selectEvictionCandidate(chunkKey);
            removeSummary(evictedKey);
            long evictedTile = LodTileKey.containingChunk(
                    LodChunkSummary.keyX(evictedKey), LodChunkSummary.keyZ(evictedKey)).packed();
            if (desiredKeys.contains(evictedTile)) {
                invalidateTile(ctx, evictedTile);
            }
            invalidateBoundaryDependentTiles(ctx, evictedKey);
        }
        if (fromDisk) {
            clearDiskMissIfSafe(chunkKey);
        }
        pendingDiskWrites.remove(chunkKey);
        invalidateSummaryDriven(ctx, tileKey);
    }

    private long selectEvictionCandidate(long keepChunkKey) {
        for (LongIterator it = summaries.keySet().iterator(); it.hasNext(); ) {
            long candidate = it.nextLong();
            if (candidate == keepChunkKey) {
                continue;
            }
            long candidateTile = LodTileKey.containingChunk(
                    LodChunkSummary.keyX(candidate), LodChunkSummary.keyZ(candidate)).packed();
            if (!desiredKeys.contains(candidateTile)) {
                return candidate;
            }
        }
        return summaries.firstLongKey();
    }

    private void removeSummary(long chunkKey) {
        summaries.remove(chunkKey);
        if (diskSummaries.remove(chunkKey)) {
            removeDiskSummaryTile(chunkKey);
        }
    }

    private void clearDiskMissIfSafe(long chunkKey) {
        if (!pendingInvalidations.contains(chunkKey)
                && !scheduledInvalidations.contains(chunkKey)
                && !pendingDiskWrites.containsKey(chunkKey)
                && !diskWritesInFlight.contains(chunkKey)) {
            diskMisses.remove(chunkKey);
        }
    }

    private void addDiskSummary(long chunkKey) {
        if (!diskSummaries.add(chunkKey)) {
            return;
        }
        long tileKey = LodTileKey.containingChunk(
                LodChunkSummary.keyX(chunkKey), LodChunkSummary.keyZ(chunkKey)).packed();
        diskSummaryTiles.addTo(tileKey, 1);
    }

    private void removeDiskSummaryTile(long chunkKey) {
        long tileKey = LodTileKey.containingChunk(
                LodChunkSummary.keyX(chunkKey), LodChunkSummary.keyZ(chunkKey)).packed();
        int remaining = diskSummaryTiles.get(tileKey) - 1;
        if (remaining <= 0) {
            diskSummaryTiles.remove(tileKey);
        } else {
            diskSummaryTiles.put(tileKey, remaining);
        }
    }

    private void queueInvalidation(long chunkKey) {
        pendingInvalidations.add(chunkKey);
        if (diskCache == null) {
            return;
        }
        tryScheduleInvalidation(chunkKey);
    }

    private void retryPendingInvalidations() {
        if (pendingInvalidations.isEmpty() || diskCache == null) {
            return;
        }
        LongArrayList pending = new LongArrayList(pendingInvalidations.size());
        for (LongIterator it = pendingInvalidations.iterator(); it.hasNext(); ) {
            pending.add(it.nextLong());
        }
        for (LongIterator it = pending.iterator(); it.hasNext(); ) {
            tryScheduleInvalidation(it.nextLong());
        }
    }

    private boolean tryScheduleInvalidation(long chunkKey) {
        if (diskCache == null || scheduledInvalidations.contains(chunkKey)) {
            return diskCache != null;
        }
        int chunkX = LodChunkSummary.keyX(chunkKey);
        int chunkZ = LodChunkSummary.keyZ(chunkKey);
        long requestToken = ++invalidationToken;
        if (!diskCache.invalidateAsync(chunkX, chunkZ,
                success -> invalidationResults.add(
                        new InvalidationResult(requestToken, chunkKey, success)))) {
            return false;
        }
        pendingInvalidations.remove(chunkKey);
        scheduledInvalidations.add(chunkKey);
        invalidationTokens.put(chunkKey, requestToken);
        return true;
    }

    private void drainInvalidationResults() {
        InvalidationResult result;
        while ((result = invalidationResults.poll()) != null) {
            if (invalidationTokens.get(result.chunkKey) != result.token) {
                continue;
            }
            invalidationTokens.remove(result.chunkKey);
            scheduledInvalidations.remove(result.chunkKey);
            if (result.success) {
                // A newer dirty edit may have arrived while this deletion was queued. Keep that
                // tombstone and let the retry path handle it instead of clearing the miss early.
                if (!pendingInvalidations.contains(result.chunkKey)) {
                    LodChunkSummary pending = pendingDiskWrites.get(result.chunkKey);
                    if (pending != null) {
                        scheduleDiskWrite(pending);
                    } else {
                        clearDiskMissIfSafe(result.chunkKey);
                    }
                }
            } else {
                pendingInvalidations.add(result.chunkKey);
            }
        }
    }

    private void scheduleDiskWrite(LodChunkSummary summary) {
        long chunkKey = LodChunkSummary.key(summary.chunkX(), summary.chunkZ());
        if (diskCache == null) {
            diskMisses.add(chunkKey);
            queuePendingDiskWrite(chunkKey, summary);
            return;
        }
        if (pendingInvalidations.contains(chunkKey) || scheduledInvalidations.contains(chunkKey)) {
            queuePendingDiskWrite(chunkKey, summary);
            return;
        }
        if (diskWritesInFlight.contains(chunkKey)) {
            queuePendingDiskWrite(chunkKey, summary);
            return;
        }
        long requestToken = ++diskWriteToken;
        if (diskCache.tryWriteAsync(summary, success -> diskWriteResults.add(
                new DiskWriteResult(requestToken, chunkKey, summary, success)))) {
            diskWritesInFlight.add(chunkKey);
            diskWriteTokens.put(chunkKey, requestToken);
            pendingDiskWrites.putAndMoveToLast(chunkKey, summary);
        } else {
            diskMisses.add(chunkKey);
            queuePendingDiskWrite(chunkKey, summary);
        }
    }

    private void queuePendingDiskWrite(long chunkKey, LodChunkSummary summary) {
        pendingDiskWrites.putAndMoveToLast(chunkKey, summary);
        while (pendingDiskWrites.size() > MAX_SUMMARIES) {
            long evictedKey = pendingDiskWrites.firstLongKey();
            pendingDiskWrites.removeFirst();
            diskMisses.add(evictedKey);
            pendingInvalidations.add(evictedKey);
            if (diskCache != null) {
                tryScheduleInvalidation(evictedKey);
            }
        }
    }

    private void drainDiskWriteResults() {
        DiskWriteResult result;
        while ((result = diskWriteResults.poll()) != null) {
            if (diskWriteTokens.get(result.chunkKey) != result.token) {
                continue;
            }
            diskWriteTokens.remove(result.chunkKey);
            diskWritesInFlight.remove(result.chunkKey);
            if (result.success) {
                if (pendingDiskWrites.get(result.chunkKey) == result.summary) {
                    pendingDiskWrites.remove(result.chunkKey);
                }
                if (!pendingDiskWrites.containsKey(result.chunkKey)
                        && (!summaries.containsKey(result.chunkKey)
                        || summaries.get(result.chunkKey) == result.summary)) {
                    clearDiskMissIfSafe(result.chunkKey);
                }
            } else {
                diskMisses.add(result.chunkKey);
                pendingInvalidations.add(result.chunkKey);
                queueInvalidation(result.chunkKey);
                if (pendingDiskWrites.get(result.chunkKey) == null
                        && summaries.get(result.chunkKey) == result.summary) {
                    queuePendingDiskWrite(result.chunkKey, result.summary);
                }
            }
        }
    }

    private void flushPendingDiskWrites() {
        if (pendingDiskWrites.isEmpty() || diskCache == null) {
            return;
        }
        LongArrayList pending = new LongArrayList(pendingDiskWrites.size());
        for (LongIterator it = pendingDiskWrites.keySet().iterator(); it.hasNext(); ) {
            pending.add(it.nextLong());
        }
        for (LongIterator it = pending.iterator(); it.hasNext(); ) {
            long chunkKey = it.nextLong();
            if (pendingInvalidations.contains(chunkKey) || scheduledInvalidations.contains(chunkKey)) {
                continue;
            }
            LodChunkSummary summary = pendingDiskWrites.get(chunkKey);
            if (summary == null) {
                continue;
            }
            scheduleDiskWrite(summary);
        }
    }

    private void clearState(RtContext ctx, boolean preserveDiskState) {
        LongOpenHashSet retainedDirty = new LongOpenHashSet();
        LongOpenHashSet retainedInvalidations = new LongOpenHashSet();
        LongOpenHashSet retainedMisses = new LongOpenHashSet();
        Long2ObjectLinkedOpenHashMap<LodChunkSummary> retainedWrites =
                new Long2ObjectLinkedOpenHashMap<>();
        if (preserveDiskState) {
            synchronized (dirtyLock) {
                retainedDirty.addAll(dirtyChunks);
            }
            retainedInvalidations.addAll(pendingInvalidations);
            retainedMisses.addAll(diskMisses);
            retainedWrites.putAll(pendingDiskWrites);
        }
        epoch++;
        synchronized (dirtyLock) {
            dirtyChunks.clear();
        }
        if (diskCache != null) {
            Set<Long> failedInvalidations = diskCache.close(false);
            diskCache = null;
            if (preserveDiskState) {
                for (Long key : failedInvalidations) {
                    retainedInvalidations.add(key.longValue());
                    retainedMisses.add(key.longValue());
                }
            }
        }
        BuildResult result;
        while ((result = completedBuilds.poll()) != null) {
            if (result.prepared != null) {
                destroyPrepared(ctx, result.prepared);
            }
        }
        diskResults.clear();
        diskWriteResults.clear();
        invalidationResults.clear();
        GraphicsUse lastGraphicsUse = ctx == null ? null : ctx.gpuExecutor().latestGraphicsUse();
        for (LodSectionTable.LodTileGeom geom : resident.values()) {
            if (lastGraphicsUse == null) {
                geom.destroy();
            } else {
                ctx.gpuExecutor().retireAfterGraphics(lastGraphicsUse, geom::destroy);
            }
        }
        resident.clear();
        LodSectionTable.Generation generation = table.detachGeneration();
        if (generation != null) {
            if (lastGraphicsUse == null) {
                generation.buffer().destroy();
            } else {
                retireGeneration(ctx, lastGraphicsUse, generation);
            }
        }
        table.clearSlots();
        inFlight.clear();
        inFlightTasks.clear();
        emptyTiles.clear();
        partialTiles.clear();
        trackedTiles.clear();
        loadedChunks.clear();
        diskSummaries.clear();
        diskSummaryTiles.clear();
        pendingExtractions.clear();
        extractedLiveChunks.clear();
        proactiveExtractionQueue.clear();
        lastNearCoverageRevision = Long.MIN_VALUE;
        lastLoadedNearRevision = Long.MIN_VALUE;
        pendingInvalidations.clear();
        scheduledInvalidations.clear();
        pendingSummaryRebuilds.clear();
        lastPartialDispatchPass.clear();
        lastPartialAvailable.clear();
        pendingDiskWrites.clear();
        diskWritesInFlight.clear();
        diskLoadTokens.clear();
        diskWriteTokens.clear();
        invalidationTokens.clear();
        summaries.clear();
        diskLoading.clear();
        diskMisses.clear();
        desiredTiles = List.of();
        desiredKeys.clear();
        desiredByKey.clear();
        playerChunkX = Integer.MIN_VALUE;
        playerChunkZ = Integer.MIN_VALUE;
        nearRadius = -1;
        maxDistance = -1;
        instanceRevision++;
        hysteresisActive = true;
        tileRevisions.clear();
        if (preserveDiskState) {
            synchronized (dirtyLock) {
                dirtyChunks.addAll(retainedDirty);
            }
            pendingInvalidations.addAll(retainedInvalidations);
            diskMisses.addAll(retainedMisses);
            pendingDiskWrites.putAll(retainedWrites);
        }
    }

    public record Stats(boolean enabled, int tiles, int inFlight, int diskLoads, int emptyTiles,
                        int summaries, long publishedBuilds, long diskLoadsCompleted,
                        long summaryExtractions, long instanceRevision, int octreeTiles) {
    }

    private record Settings(boolean enabled, int fullDetailChunks, int maxDistanceChunks,
                            boolean diskCache, int diskCacheMaxMiB, int quality, boolean emissive,
                            boolean sideMaterials, boolean slopeNormals, boolean octreeEnabled) {
        private static final Settings DISABLED = new Settings(false, 0, 0, false, 0,
                LodTileLayout.DEFAULT_QUALITY, false, false, false, false);
    }

    private record BuildTask(LodTileKey tile, long token, long tileRevision, long epoch, int stride,
                             int playerChunkX, int playerChunkZ, int nearRadius, int maxDistance,
                             long nearMask, RtContext ctx, boolean octree, int quality) {
    }

    private record BuildResult(BuildTask task, LodTileBuilder.PreparedTile prepared,
                               RtGpuExecutor.Build build, Throwable failure, boolean empty) {
    }

    private record DiskResult(long token, int chunkX, int chunkZ,
                              LodDiskCache.LoadResult result) {
    }

    private record DiskWriteResult(long token, long chunkKey, LodChunkSummary summary,
                                   boolean success) {
    }

    private record InvalidationResult(long token, long chunkKey, boolean success) {
    }

    /** Stable 16-hex directory component for the world identity, dimension, data version, and seed. */
    private static String cacheNamespace(Minecraft mc, String dimension) {
        String identity;
        long worldSeed = Long.MIN_VALUE;
        String user = mc.getUser() == null ? "unknown-user" : mc.getUser().getProfileId().toString();
        if (mc.hasSingleplayerServer()) {
            var server = mc.getSingleplayerServer();
            if (server != null) {
                Path root = server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
                identity = "singleplayer\0" + root;
                try {
                    worldSeed = server.overworld().getSeed();
                } catch (Throwable ignored) {
                    worldSeed = Long.MIN_VALUE;
                }
            } else {
                identity = "singleplayer\0" + user;
            }
        } else {
            var currentServer = mc.getCurrentServer();
            if (currentServer == null) {
                identity = "multiplayer\0" + user;
            } else {
                String ip = currentServer.ip == null ? "" : currentServer.ip;
                identity = "multiplayer\0" + (ip.isBlank() ? "unknown-server\0" + user : ip)
                        + "\0protocol=" + currentServer.protocol;
            }
        }
        int dataVersion = SharedConstants.getCurrentVersion().dataVersion().version();
        return LodDiskCache.namespaceHash(identity, dimension, dataVersion, worldSeed);
    }
}
