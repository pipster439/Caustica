package dev.comfyfluffy.caustica.rt.terrain.lod;

import java.util.ArrayList;
import java.util.List;

/**
 * Fixed tile partition and distance-band rules for far terrain.
 *
 * <p>Every LOD tile covers four chunks (64 blocks) in each horizontal direction. This single partition
 * makes tiles non-overlapping regardless of distance; only the sampling stride changes between the
 * near, middle, and far bands. The near full-detail window remains a square, matching
 * {@code RtTerrain}'s desired-window shape.
 */
public final class LodTileLayout {
    public static final int TILE_CHUNKS = 4;
    public static final int TILE_BLOCKS = TILE_CHUNKS * 16;
    public static final int NEAR_BAND_CHUNKS = 24;
    public static final int MID_BAND_CHUNKS = 64;
    /** Distance margin in chunks that keeps a tile on its current stride band while the player moves. */
    public static final int STRIDE_HYSTERESIS_CHUNKS = 6;
    public static final int QUALITY_LOW = 0;
    public static final int QUALITY_MEDIUM = 1;
    public static final int QUALITY_HIGH = 2;
    public static final int DEFAULT_QUALITY = QUALITY_MEDIUM;

    private LodTileLayout() {
    }

    /** Effective near radius; zero configured full-detail means the vanilla effective render distance. */
    public static int fullDetailRadius(int effectiveRenderDistance, boolean lodEnabled, int configuredFullDetail) {
        int effective = Math.max(1, effectiveRenderDistance);
        if (!lodEnabled || configuredFullDetail <= 0) {
            return effective;
        }
        return Math.min(effective, configuredFullDetail);
    }

    public static int sampleStride(int nearestChunkDistance, int nearRadius) {
        return sampleStride(nearestChunkDistance, nearRadius, DEFAULT_QUALITY);
    }

    /**
     * Sample stride for a tile's nearest chunk distance. Low coarsens both bands, Medium uses the default
     * 2/4/8 stride bands, and High extends the finer bands further from the full-detail border.
     */
    public static int sampleStride(int nearestChunkDistance, int nearRadius, int quality) {
        if (quality <= QUALITY_LOW) {
            if (nearestChunkDistance <= nearRadius + NEAR_BAND_CHUNKS) {
                return 4;
            }
            if (nearestChunkDistance <= nearRadius + MID_BAND_CHUNKS) {
                return 8;
            }
            return 16;
        }
        if (quality >= QUALITY_HIGH) {
            if (nearestChunkDistance <= nearRadius + 48) {
                return 2;
            }
            if (nearestChunkDistance <= nearRadius + 128) {
                return 4;
            }
            return 8;
        }
        if (nearestChunkDistance <= nearRadius + NEAR_BAND_CHUNKS) {
            return 2;
        }
        if (nearestChunkDistance <= nearRadius + MID_BAND_CHUNKS) {
            return 4;
        }
        return 8;
    }

    public static boolean isSupportedStride(int stride) {
        return stride == 2 || stride == 4 || stride == 8 || stride == 16;
    }

    /**
     * Stride selection with distance hysteresis for an existing tile. A resident tile keeps its
     * current stride while the nearest-chunk distance stays within {@link #STRIDE_HYSTERESIS_CHUNKS}
     * of the band boundary that separates it from the newly desired stride, preventing repeated
     * rebuild churn when the player moves back and forth across a band edge. Explicit quality
     * changes bypass hysteresis by passing {@code currentStride <= 0} or a mismatched quality.
     */
    public static int sampleStrideWithHysteresis(int nearestChunkDistance, int nearRadius,
                                                 int quality, int currentStride) {
        int desired = sampleStride(nearestChunkDistance, nearRadius, quality);
        if (currentStride <= 0 || currentStride == desired || !isSupportedStride(currentStride)) {
            return desired;
        }
        if (currentStride < desired) {
            int shifted = Math.max(0, nearestChunkDistance - STRIDE_HYSTERESIS_CHUNKS);
            return sampleStride(shifted, nearRadius, quality) <= currentStride ? currentStride : desired;
        }
        int shifted = nearestChunkDistance + STRIDE_HYSTERESIS_CHUNKS;
        return sampleStride(shifted, nearRadius, quality) >= currentStride ? currentStride : desired;
    }

    public static int sampleCells(int stride) {
        if (stride <= 0 || TILE_BLOCKS % stride != 0) {
            throw new IllegalArgumentException("LOD stride must divide " + TILE_BLOCKS + ": " + stride);
        }
        return TILE_BLOCKS / stride;
    }

    /**
     * Enumerate the tiles whose chunk rectangles intersect the annulus
     * {@code nearRadius < distance <= maxDistance}. Tiles fully inside the near square are omitted;
     * tiles that straddle its boundary are kept and the mesher skips their near-owned cells.
     */
    public static List<DesiredTile> desiredTiles(int playerChunkX, int playerChunkZ,
                                                 int nearRadius, int maxDistance) {
        if (maxDistance <= nearRadius) {
            return List.of();
        }
        @SuppressWarnings("unchecked")
        ArrayList<DesiredTile>[] buckets = new ArrayList[maxDistance + 1];
        int minTileX = Math.floorDiv(playerChunkX - maxDistance, TILE_CHUNKS) - 1;
        int maxTileX = Math.floorDiv(playerChunkX + maxDistance, TILE_CHUNKS) + 1;
        int minTileZ = Math.floorDiv(playerChunkZ - maxDistance, TILE_CHUNKS) - 1;
        int maxTileZ = Math.floorDiv(playerChunkZ + maxDistance, TILE_CHUNKS) + 1;
        for (int tileX = minTileX; tileX <= maxTileX; tileX++) {
            int minChunkX = tileX * TILE_CHUNKS;
            int maxChunkX = minChunkX + TILE_CHUNKS - 1;
            for (int tileZ = minTileZ; tileZ <= maxTileZ; tileZ++) {
                int minChunkZ = tileZ * TILE_CHUNKS;
                int maxChunkZ = minChunkZ + TILE_CHUNKS - 1;
                int nearest = nearestChebyshev(playerChunkX, playerChunkZ,
                        minChunkX, maxChunkX, minChunkZ, maxChunkZ);
                int farthest = farthestChebyshev(playerChunkX, playerChunkZ,
                        minChunkX, maxChunkX, minChunkZ, maxChunkZ);
                if (nearest > maxDistance || farthest <= nearRadius) {
                    continue;
                }
                ArrayList<DesiredTile> bucket = buckets[nearest];
                if (bucket == null) {
                    bucket = new ArrayList<>();
                    buckets[nearest] = bucket;
                }
                bucket.add(new DesiredTile(new LodTileKey(tileX, tileZ), nearest, farthest));
            }
        }
        ArrayList<DesiredTile> result = new ArrayList<>();
        for (ArrayList<DesiredTile> bucket : buckets) {
            if (bucket != null) {
                result.addAll(bucket);
            }
        }
        return result;
    }

    /**
     * Enumerate every tile within {@code maxDistance} that has at least one chunk within
     * {@code maxDistance} not currently owned by near terrain. This fills gaps between circular or
     * partially streamed near-terrain footprints and the surrounding far-terrain grid.
     */
    public static List<DesiredTile> desiredTiles(int playerChunkX, int playerChunkZ,
                                                 int maxDistance, NearOwnership nearOwnership) {
        if (maxDistance <= 0) {
            return List.of();
        }
        @SuppressWarnings("unchecked")
        ArrayList<DesiredTile>[] buckets = new ArrayList[maxDistance + 1];
        int minTileX = Math.floorDiv(playerChunkX - maxDistance, TILE_CHUNKS) - 1;
        int maxTileX = Math.floorDiv(playerChunkX + maxDistance, TILE_CHUNKS) + 1;
        int minTileZ = Math.floorDiv(playerChunkZ - maxDistance, TILE_CHUNKS) - 1;
        int maxTileZ = Math.floorDiv(playerChunkZ + maxDistance, TILE_CHUNKS) + 1;
        for (int tileX = minTileX; tileX <= maxTileX; tileX++) {
            int minChunkX = tileX * TILE_CHUNKS;
            int maxChunkX = minChunkX + TILE_CHUNKS - 1;
            for (int tileZ = minTileZ; tileZ <= maxTileZ; tileZ++) {
                int minChunkZ = tileZ * TILE_CHUNKS;
                int maxChunkZ = minChunkZ + TILE_CHUNKS - 1;
                int nearest = nearestChebyshev(playerChunkX, playerChunkZ,
                        minChunkX, maxChunkX, minChunkZ, maxChunkZ);
                if (nearest > maxDistance) {
                    continue;
                }
                if (nearOwnership != null && tileFullyNearOwnedWithinMax(
                        minChunkX, minChunkZ, playerChunkX, playerChunkZ, maxDistance, nearOwnership)) {
                    continue;
                }
                int farthest = farthestChebyshev(playerChunkX, playerChunkZ,
                        minChunkX, maxChunkX, minChunkZ, maxChunkZ);
                ArrayList<DesiredTile> bucket = buckets[nearest];
                if (bucket == null) {
                    bucket = new ArrayList<>();
                    buckets[nearest] = bucket;
                }
                bucket.add(new DesiredTile(new LodTileKey(tileX, tileZ), nearest, farthest));
            }
        }
        ArrayList<DesiredTile> result = new ArrayList<>();
        for (ArrayList<DesiredTile> bucket : buckets) {
            if (bucket != null) {
                result.addAll(bucket);
            }
        }
        return result;
    }

    /** True when every chunk of the tile within {@code maxDistance} is already owned by near terrain. */
    public static boolean tileFullyNearOwnedWithinMax(int minChunkX, int minChunkZ,
                                                      int playerChunkX, int playerChunkZ,
                                                      int maxDistance, NearOwnership nearOwnership) {
        for (int localZ = 0; localZ < TILE_CHUNKS; localZ++) {
            int cz = minChunkZ + localZ;
            int dz = Math.abs(cz - playerChunkZ);
            for (int localX = 0; localX < TILE_CHUNKS; localX++) {
                int cx = minChunkX + localX;
                if (Math.max(Math.abs(cx - playerChunkX), dz) <= maxDistance
                        && !nearOwnership.nearOwned(cx, cz)) {
                    return false;
                }
            }
        }
        return true;
    }

    /** Bitmask of the 6x6 chunk halo (the 4x4 tile plus its 1-chunk border) owned by near terrain. */
    public static long nearHaloMask(LodTileKey tile, NearOwnership nearOwnership) {
        if (nearOwnership == null) {
            return 0L;
        }
        int baseX = tile.x() * TILE_CHUNKS - 1;
        int baseZ = tile.z() * TILE_CHUNKS - 1;
        long mask = 0L;
        for (int hz = 0; hz < 6; hz++) {
            int cz = baseZ + hz;
            for (int hx = 0; hx < 6; hx++) {
                if (nearOwnership.nearOwned(baseX + hx, cz)) {
                    mask |= 1L << (hz * 6 + hx);
                }
            }
        }
        return mask;
    }

    /** Immutable, worker-safe {@link NearOwnership} view backed by a 6x6 tile halo bitmask. */
    public static NearOwnership ownershipFromHaloMask(LodTileKey tile, long haloMask) {
        int baseX = tile.x() * TILE_CHUNKS - 1;
        int baseZ = tile.z() * TILE_CHUNKS - 1;
        return (chunkX, chunkZ) -> {
            int hx = chunkX - baseX;
            int hz = chunkZ - baseZ;
            if (hx < 0 || hx >= 6 || hz < 0 || hz >= 6) {
                return false;
            }
            return ((haloMask >>> (hz * 6 + hx)) & 1L) != 0L;
        };
    }

    public static NearOwnership nearSquare(int playerChunkX, int playerChunkZ, int radius) {
        return (chunkX, chunkZ) -> Math.abs(chunkX - playerChunkX) <= radius
                && Math.abs(chunkZ - playerChunkZ) <= radius;
    }

    public static int nearestChebyshev(int px, int pz, int minX, int maxX, int minZ, int maxZ) {
        int dx = px < minX ? minX - px : px > maxX ? px - maxX : 0;
        int dz = pz < minZ ? minZ - pz : pz > maxZ ? pz - maxZ : 0;
        return Math.max(dx, dz);
    }

    public static int farthestChebyshev(int px, int pz, int minX, int maxX, int minZ, int maxZ) {
        int dx = Math.max(Math.abs(px - minX), Math.abs(px - maxX));
        int dz = Math.max(Math.abs(pz - minZ), Math.abs(pz - maxZ));
        return Math.max(dx, dz);
    }

    /** True when a moving near window can change ownership inside this tile. */
    public static boolean mayOverlapNearBoundary(DesiredTile tile, int nearRadius) {
        int margin = 2;
        return tile.nearestChunkDistance() <= nearRadius + margin
                && tile.farthestChunkDistance() >= nearRadius - margin;
    }

    /**
     * True when the tile's chunk rectangle touches the near-owned square. A tile that touched the
     * previous near window may contain cells skipped by {@link LodMesher}, so movement or a near-radius
     * change must rebuild it even when it is no longer near the new boundary.
     */
    public static boolean tileIntersectsNearSquare(LodTileKey tile, int playerChunkX, int playerChunkZ,
                                                   int nearRadius) {
        if (nearRadius < 0) {
            return false;
        }
        int minChunkX = tile.x() * TILE_CHUNKS;
        int minChunkZ = tile.z() * TILE_CHUNKS;
        return nearestChebyshev(playerChunkX, playerChunkZ,
                minChunkX, minChunkX + TILE_CHUNKS - 1,
                minChunkZ, minChunkZ + TILE_CHUNKS - 1) <= nearRadius;
    }

    /**
     * True when the tile's rectangle reaches beyond the configured maximum distance, meaning at least
     * one sampled cell can be clipped. The check is used against both the previous and new player
     * position so a moved maximum-distance boundary also rebuilds a partially clipped tile.
     */
    public static boolean tileMayBeDistanceClipped(LodTileKey tile, int playerChunkX, int playerChunkZ,
                                                   int maxDistance) {
        if (maxDistance < 0) {
            return false;
        }
        int minChunkX = tile.x() * TILE_CHUNKS;
        int minChunkZ = tile.z() * TILE_CHUNKS;
        return farthestChebyshev(playerChunkX, playerChunkZ,
                minChunkX, minChunkX + TILE_CHUNKS - 1,
                minChunkZ, minChunkZ + TILE_CHUNKS - 1) > maxDistance;
    }

    public record DesiredTile(LodTileKey key, int nearestChunkDistance, int farthestChunkDistance) {
        public int sampleStride(int nearRadius) {
            return LodTileLayout.sampleStride(nearestChunkDistance, nearRadius);
        }

        public int sampleStride(int nearRadius, int quality) {
            return LodTileLayout.sampleStride(nearestChunkDistance, nearRadius, quality);
        }
    }

    @FunctionalInterface
    public interface NearOwnership {
        boolean nearOwned(int chunkX, int chunkZ);
    }
}
