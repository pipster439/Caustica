package dev.comfyfluffy.caustica.rt.terrain.lod;

import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.ints.IntArrayList;

import java.util.Arrays;

/**
 * Pure-CPU greedy voxel mesher for one far-terrain tile.
 *
 * <p>Each chunk contributes its multi-level {@link LodVoxelHierarchy} at the level selected by the
 * tile stride ({@code 2, 4, 8, 16} blocks per voxel). The mesher gathers occupancy into a dense tile
 * grid, interns exposed materials into one tile palette, and emits greedy-merged quads only where an
 * opaque or fluid voxel borders air, water, or a neighboring tile's empty space. Water is routed to
 * the water triangle bucket; opaque and lava surfaces stay in the solid bucket.
 *
 * <p>Tile seams are neighbor-aware: same-stride and coarser-neighbor boundaries sample the adjacent
 * tile's hierarchy at the neighbor level, while a coarser tile bordering a finer tile subdivides its
 * boundary faces to the finer grid so mixed water/air or partial cliffs neither leak nor produce
 * coplanar internal faces. Faces toward near-owned chunks and distance-clipped space are suppressed,
 * and columns touching the full-detail near square snap their top face to the adjacent near column's
 * sampled height when it lies within one voxel step.
 */
public final class LodVoxelMesher {
    private static final float EPSILON = 1.0e-4f;
    private static final float MAX_SLOPE = 2.0f;
    private static final int DIR_POS_X = 0;
    private static final int DIR_NEG_X = 1;
    private static final int DIR_POS_Y = 2;
    private static final int DIR_NEG_Y = 3;
    private static final int DIR_POS_Z = 4;
    private static final int DIR_NEG_Z = 5;
    private static final int NEIGHBOR_OPEN = -1;
    private static final int NEIGHBOR_NEAR = -2;
    private static final int DEFAULT_ALBEDO = 0x7F7F7F;
    private static final int DEFAULT_ROUGHNESS_Q = 217;
    private static final long DEFAULT_META = LodVoxelMaterial.packMeta(
            DEFAULT_ALBEDO, DEFAULT_ALBEDO, 0, DEFAULT_ROUGHNESS_Q);
    private static final int DEFAULT_SHADE = LodVoxelMaterial.packShade(0, 0);

    private LodVoxelMesher() {
    }

    public static LodMesher.LodTileMesh build(LodTileKey tile, int stride,
                                              LodChunkSummary[] summaries,
                                              LodTileLayout.NearOwnership ownership,
                                              int playerChunkX, int playerChunkZ,
                                              int maxChunkDistance, int worldMinY, int worldHeight,
                                              LodMesher.BoundaryContext boundary,
                                              LodMesher.Options options) {
        if (summaries == null
                || summaries.length != LodTileLayout.TILE_CHUNKS * LodTileLayout.TILE_CHUNKS) {
            throw new IllegalArgumentException("Expected "
                    + (LodTileLayout.TILE_CHUNKS * LodTileLayout.TILE_CHUNKS) + " tile summaries");
        }
        int level = LodVoxelHierarchy.levelForStride(stride);
        LodMesher.BoundaryContext context = boundary == null ? LodMesher.BoundaryContext.NONE : boundary;
        LodMesher.Options activeOptions = options == null ? LodMesher.Options.DEFAULT : options;
        int sectionCount = worldHeight > 0 ? (worldHeight + 15) >>> 4 : 0;
        if (sectionCount <= 0) {
            for (LodChunkSummary summary : summaries) {
                if (summary != null && summary.hasOctree()) {
                    sectionCount = Math.max(sectionCount, summary.octree().sectionCount());
                }
            }
        }
        if (sectionCount <= 0) {
            return LodMesher.LodTileMesh.EMPTY;
        }
        BuildState state = new BuildState(tile, stride, level, summaries, ownership,
                playerChunkX, playerChunkZ, maxChunkDistance, worldMinY, sectionCount, context,
                activeOptions);
        return state.build();
    }

    private static boolean faceVisible(int ownKind, int neighborKind) {
        if (ownKind == LodVoxelHierarchy.KIND_WATER) {
            return neighborKind == LodVoxelHierarchy.KIND_EMPTY;
        }
        return neighborKind == LodVoxelHierarchy.KIND_EMPTY
                || neighborKind == LodVoxelHierarchy.KIND_WATER;
    }

    private static long clearEmissiveFlags(long meta) {
        int flags = LodVoxelMaterial.flagsOf(meta)
                & ~(LodVoxelHierarchy.FLAG_LAVA | LodVoxelHierarchy.FLAG_EMISSIVE);
        return (meta & 0x0000_FFFF_FFFF_FFFFL) | ((long) (flags & 0xFF) << 48);
    }

    private static int clearEmissionShade(int shade) {
        return shade & 0xFF;
    }

    private static final class BuildState {
        private final LodTileKey tile;
        private final int stride;
        private final int level;
        private final int dim;
        private final int tileDim;
        private final int vertical;
        private final int originX;
        private final int originZ;
        private final int tileChunkX;
        private final int tileChunkZ;
        private final int worldMinY;
        private final int playerChunkX;
        private final int playerChunkZ;
        private final int maxChunkDistance;
        private final LodChunkSummary[] summaries;
        private final LodTileLayout.NearOwnership ownership;
        private final LodMesher.BoundaryContext boundary;
        private final LodMesher.Options options;
        private final byte[] columnState;
        private final byte[] kind;
        private final int[] material;
        private final int[] topVoxelY;
        private final float[] topOverride;
        private float[] normalX;
        private float[] normalY;
        private float[] normalZ;
        private final LodMaterialPalette palette = new LodMaterialPalette(Integer.MAX_VALUE);
        private final int defaultMaterialId;
        private final MeshBuilder mesh = new MeshBuilder();

        BuildState(LodTileKey tile, int stride, int level, LodChunkSummary[] summaries,
                   LodTileLayout.NearOwnership ownership, int playerChunkX, int playerChunkZ,
                   int maxChunkDistance, int worldMinY, int sectionCount,
                   LodMesher.BoundaryContext boundary, LodMesher.Options options) {
            this.tile = tile;
            this.stride = stride;
            this.level = level;
            this.dim = 16 >> level;
            this.tileDim = LodTileLayout.TILE_CHUNKS * dim;
            this.vertical = sectionCount * dim;
            this.originX = tile.x() * LodTileLayout.TILE_BLOCKS;
            this.originZ = tile.z() * LodTileLayout.TILE_BLOCKS;
            this.tileChunkX = tile.x() * LodTileLayout.TILE_CHUNKS;
            this.tileChunkZ = tile.z() * LodTileLayout.TILE_CHUNKS;
            this.worldMinY = worldMinY;
            this.playerChunkX = playerChunkX;
            this.playerChunkZ = playerChunkZ;
            this.maxChunkDistance = maxChunkDistance;
            this.summaries = summaries;
            this.ownership = ownership;
            this.boundary = boundary;
            this.options = options;
            this.columnState = new byte[tileDim * tileDim];
            this.kind = new byte[tileDim * tileDim * vertical];
            this.material = new int[tileDim * tileDim * vertical];
            this.topVoxelY = new int[tileDim * tileDim];
            Arrays.fill(topVoxelY, -1);
            this.topOverride = new float[tileDim * tileDim];
            Arrays.fill(topOverride, Float.NaN);
            this.defaultMaterialId = palette.intern(DEFAULT_META, DEFAULT_SHADE) + 1;
        }

        LodMesher.LodTileMesh build() {
            markColumns();
            boolean anyOccupied = gatherChunks();
            if (!anyOccupied) {
                return LodMesher.LodTileMesh.EMPTY;
            }
            computeNearOverrides();
            if (options.slopeNormals()) {
                computeTopNormals();
            }
            emitGreedyFaces();
            emitSubdividedBoundaryFaces();
            emitOverrideSteps();
            return mesh.build(originX, worldMinY, originZ);
        }

        private void markColumns() {
            for (int tz = 0; tz < tileDim; tz++) {
                int minZ = originZ + tz * stride;
                int chunkZ = minZ >> 4;
                int localZ = chunkZ - tileChunkZ;
                for (int tx = 0; tx < tileDim; tx++) {
                    int minX = originX + tx * stride;
                    int chunkX = minX >> 4;
                    int localX = chunkX - tileChunkX;
                    byte state = 0;
                    if (maxChunkDistance < Integer.MAX_VALUE
                            && Math.max(Math.abs(chunkX - playerChunkX),
                            Math.abs(chunkZ - playerChunkZ)) > maxChunkDistance) {
                        state = 2;
                    } else if (ownership != null && ownership.nearOwned(chunkX, chunkZ)) {
                        state = 1;
                    } else {
                        LodChunkSummary summary = summaries[localZ * LodTileLayout.TILE_CHUNKS + localX];
                        if (summary == null || !summary.hasOctree()) {
                            state = 3;
                        }
                    }
                    columnState[tz * tileDim + tx] = state;
                }
            }
        }

        private boolean gatherChunks() {
            boolean anyOccupied = false;
            for (int localZ = 0; localZ < LodTileLayout.TILE_CHUNKS; localZ++) {
                for (int localX = 0; localX < LodTileLayout.TILE_CHUNKS; localX++) {
                    LodChunkSummary summary = summaries[localZ * LodTileLayout.TILE_CHUNKS + localX];
                    if (summary == null || !summary.hasOctree()) {
                        continue;
                    }
                    LodVoxelHierarchy hierarchy = summary.octree();
                    int copyVertical = Math.min(vertical, hierarchy.verticalCells(level));
                    int xBase = localX * dim;
                    int zBase = localZ * dim;
                    for (int y = 0; y < copyVertical; y++) {
                        int yTileBase = y * tileDim * tileDim;
                        for (int z = 0; z < dim; z++) {
                            int tz = zBase + z;
                            int zTileBase = yTileBase + tz * tileDim;
                            int zColBase = tz * tileDim;
                            for (int x = 0; x < dim; x++) {
                                int cellKind = hierarchy.kindAt(level, x, y, z);
                                if (cellKind == LodVoxelHierarchy.KIND_EMPTY) {
                                    continue;
                                }
                                if (!options.emissive() && cellKind == LodVoxelHierarchy.KIND_LAVA) {
                                    continue;
                                }
                                int tx = xBase + x;
                                int col = zColBase + tx;
                                if (columnState[col] != 0) {
                                    continue;
                                }
                                int tileIndex = zTileBase + tx;
                                kind[tileIndex] = (byte) cellKind;
                                if (y > topVoxelY[col]) {
                                    topVoxelY[col] = y;
                                }
                                anyOccupied = true;
                            }
                        }
                    }
                    int[] entries = hierarchy.entries(level);
                    int[] chunkToTile = new int[hierarchy.paletteCount()];
                    Arrays.fill(chunkToTile, -1);
                    for (int entry : entries) {
                        int x = LodVoxelHierarchy.entryX(entry);
                        int y = LodVoxelHierarchy.entryY(entry);
                        int z = LodVoxelHierarchy.entryZ(entry);
                        if (y >= copyVertical) {
                            continue;
                        }
                        int tx = xBase + x;
                        int tz = zBase + z;
                        int col = tz * tileDim + tx;
                        if (columnState[col] != 0) {
                            continue;
                        }
                        int tileIndex = (y * tileDim + tz) * tileDim + tx;
                        if (kind[tileIndex] == LodVoxelHierarchy.KIND_EMPTY) {
                            continue;
                        }
                        int paletteIndex = LodVoxelHierarchy.entryPaletteIndex(entry);
                        int mapped = chunkToTile[paletteIndex];
                        if (mapped < 0) {
                            long meta = hierarchy.paletteMeta(paletteIndex);
                            int shade = hierarchy.paletteShade(paletteIndex);
                            if (!options.emissive()) {
                                meta = clearEmissiveFlags(meta);
                                shade = clearEmissionShade(shade);
                            }
                            mapped = palette.intern(meta, shade) + 1;
                            chunkToTile[paletteIndex] = mapped;
                        }
                        material[tileIndex] = mapped;
                    }
                }
            }
            return anyOccupied;
        }

        private void computeNearOverrides() {
            if (ownership == null) {
                return;
            }
            for (int tz = 0; tz < tileDim; tz++) {
                int colMinZ = originZ + tz * stride;
                int chunkZ = colMinZ >> 4;
                for (int tx = 0; tx < tileDim; tx++) {
                    int col = tz * tileDim + tx;
                    if (columnState[col] != 0 || topVoxelY[col] < 0) {
                        continue;
                    }
                    int colMinX = originX + tx * stride;
                    int chunkX = colMinX >> 4;
                    int nearChunkX = 0;
                    int nearChunkZ = 0;
                    int nearWorldX = 0;
                    int nearWorldZ = 0;
                    boolean found = false;
                    if (colMinX + stride - 1 == (chunkX << 4) + 15
                            && ownership.nearOwned(chunkX + 1, chunkZ)) {
                        nearChunkX = chunkX + 1;
                        nearChunkZ = chunkZ;
                        nearWorldX = (chunkX + 1) << 4;
                        nearWorldZ = colMinZ + stride / 2;
                        found = true;
                    } else if (colMinX == (chunkX << 4)
                            && ownership.nearOwned(chunkX - 1, chunkZ)) {
                        nearChunkX = chunkX - 1;
                        nearChunkZ = chunkZ;
                        nearWorldX = (chunkX << 4) - 1;
                        nearWorldZ = colMinZ + stride / 2;
                        found = true;
                    } else if (colMinZ + stride - 1 == (chunkZ << 4) + 15
                            && ownership.nearOwned(chunkX, chunkZ + 1)) {
                        nearChunkX = chunkX;
                        nearChunkZ = chunkZ + 1;
                        nearWorldX = colMinX + stride / 2;
                        nearWorldZ = (chunkZ + 1) << 4;
                        found = true;
                    } else if (colMinZ == (chunkZ << 4)
                            && ownership.nearOwned(chunkX, chunkZ - 1)) {
                        nearChunkX = chunkX;
                        nearChunkZ = chunkZ - 1;
                        nearWorldX = colMinX + stride / 2;
                        nearWorldZ = (chunkZ << 4) - 1;
                        found = true;
                    }
                    if (!found) {
                        continue;
                    }
                    LodChunkSummary nearSummary = chunkSummaryFor(nearChunkX, nearChunkZ);
                    if (nearSummary == null) {
                        continue;
                    }
                    int nearColumn = LodChunkSummary.columnIndex(nearWorldX, nearWorldZ);
                    int topY = topVoxelY[col];
                    int topKind = kind[(topY * tileDim + tz) * tileDim + tx] & 0xFF;
                    float target = Float.NaN;
                    if (topKind == LodVoxelHierarchy.KIND_WATER) {
                        if (nearSummary.hasWater(nearColumn)) {
                            boolean surfaceAbove = nearSummary.hasSurface(nearColumn)
                                    && nearSummary.surfaceYQ(nearColumn) >= nearSummary.waterYQ(nearColumn);
                            if (!surfaceAbove) {
                                target = nearSummary.waterY(nearColumn);
                            }
                        }
                    } else if (nearSummary.hasSurface(nearColumn)) {
                        target = nearSummary.surfaceY(nearColumn);
                    }
                    if (!Float.isFinite(target)) {
                        continue;
                    }
                    float bottomWorld = worldMinY + topY * stride;
                    float topWorld = bottomWorld + stride;
                    if (target <= bottomWorld + EPSILON || target >= topWorld - EPSILON) {
                        continue;
                    }
                    topOverride[col] = target - worldMinY;
                }
            }
        }

        private LodChunkSummary chunkSummaryFor(int chunkX, int chunkZ) {
            int localX = chunkX - tileChunkX;
            int localZ = chunkZ - tileChunkZ;
            if (localX >= 0 && localX < LodTileLayout.TILE_CHUNKS
                    && localZ >= 0 && localZ < LodTileLayout.TILE_CHUNKS) {
                return summaries[localZ * LodTileLayout.TILE_CHUNKS + localX];
            }
            return boundary.summary(localX + 1, localZ + 1);
        }

        private void computeTopNormals() {
            int columns = tileDim * tileDim;
            normalX = new float[columns];
            normalY = new float[columns];
            normalZ = new float[columns];
            float[] topHeight = new float[columns];
            Arrays.fill(topHeight, Float.NaN);
            boolean[] topSolid = new boolean[columns];
            for (int tz = 0; tz < tileDim; tz++) {
                for (int tx = 0; tx < tileDim; tx++) {
                    int col = tz * tileDim + tx;
                    if (columnState[col] != 0 || topVoxelY[col] < 0) {
                        continue;
                    }
                    topHeight[col] = !Float.isNaN(topOverride[col])
                            ? topOverride[col]
                            : (topVoxelY[col] + 1) * (float) stride;
                    int topY = topVoxelY[col];
                    topSolid[col] = (kind[(topY * tileDim + tz) * tileDim + tx] & 0xFF)
                            == LodVoxelHierarchy.KIND_OPAQUE;
                }
            }
            for (int tz = 0; tz < tileDim; tz++) {
                for (int tx = 0; tx < tileDim; tx++) {
                    int col = tz * tileDim + tx;
                    if (!topSolid[col]) {
                        normalY[col] = 1.0f;
                        continue;
                    }
                    float height = topHeight[col];
                    boolean hasLeft = tx > 0 && columnState[col - 1] == 0
                            && !Float.isNaN(topHeight[col - 1]);
                    boolean hasRight = tx + 1 < tileDim && columnState[col + 1] == 0
                            && !Float.isNaN(topHeight[col + 1]);
                    boolean hasBack = tz > 0 && columnState[col - tileDim] == 0
                            && !Float.isNaN(topHeight[col - tileDim]);
                    boolean hasFront = tz + 1 < tileDim && columnState[col + tileDim] == 0
                            && !Float.isNaN(topHeight[col + tileDim]);
                    float dhdx;
                    if (hasLeft && hasRight) {
                        dhdx = (topHeight[col + 1] - topHeight[col - 1]) / (2.0f * stride);
                    } else if (hasRight) {
                        dhdx = (topHeight[col + 1] - height) / stride;
                    } else if (hasLeft) {
                        dhdx = (height - topHeight[col - 1]) / stride;
                    } else {
                        dhdx = 0.0f;
                    }
                    float dhdz;
                    if (hasBack && hasFront) {
                        dhdz = (topHeight[col + tileDim] - topHeight[col - tileDim])
                                / (2.0f * stride);
                    } else if (hasFront) {
                        dhdz = (topHeight[col + tileDim] - height) / stride;
                    } else if (hasBack) {
                        dhdz = (height - topHeight[col - tileDim]) / stride;
                    } else {
                        dhdz = 0.0f;
                    }
                    dhdx = Math.clamp(dhdx, -MAX_SLOPE, MAX_SLOPE);
                    dhdz = Math.clamp(dhdz, -MAX_SLOPE, MAX_SLOPE);
                    float invLength = (float) (1.0 / Math.sqrt(dhdx * dhdx + 1.0f + dhdz * dhdz));
                    normalX[col] = -dhdx * invLength;
                    normalY[col] = invLength;
                    normalZ[col] = -dhdz * invLength;
                }
            }
        }

        private void emitGreedyFaces() {
            for (int dir = 0; dir < 6; dir++) {
                int sliceCount = (dir == DIR_POS_Y || dir == DIR_NEG_Y) ? vertical : tileDim;
                int maskW = tileDim;
                int maskH = (dir == DIR_POS_Y || dir == DIR_NEG_Y) ? tileDim : vertical;
                long[] mask = new long[maskW * maskH];
                int boundaryDir = switch (dir) {
                    case DIR_POS_X -> 0;
                    case DIR_NEG_X -> 1;
                    case DIR_POS_Z -> 2;
                    case DIR_NEG_Z -> 3;
                    default -> -1;
                };
                int neighborStride = boundaryDir >= 0 ? boundary.stride(boundaryDir) : 0;
                boolean subdivideBoundary = boundaryDir >= 0
                        && neighborStride > 0 && neighborStride < stride && boundary.halo() != null;
                for (int slice = 0; slice < sliceCount; slice++) {
                    Arrays.fill(mask, 0L);
                    for (int v = 0; v < maskH; v++) {
                        for (int u = 0; u < maskW; u++) {
                            int x;
                            int y;
                            int z;
                            if (dir == DIR_POS_X || dir == DIR_NEG_X) {
                                x = slice;
                                y = v;
                                z = u;
                            } else if (dir == DIR_POS_Y || dir == DIR_NEG_Y) {
                                x = u;
                                y = slice;
                                z = v;
                            } else {
                                x = u;
                                y = v;
                                z = slice;
                            }
                            int col = z * tileDim + x;
                            if (columnState[col] != 0) {
                                continue;
                            }
                            int index = (y * tileDim + z) * tileDim + x;
                            int cellKind = kind[index] & 0xFF;
                            if (cellKind == LodVoxelHierarchy.KIND_EMPTY) {
                                continue;
                            }
                            int nx = x + (dir == DIR_POS_X ? 1 : dir == DIR_NEG_X ? -1 : 0);
                            int ny = y + (dir == DIR_POS_Y ? 1 : dir == DIR_NEG_Y ? -1 : 0);
                            int nz = z + (dir == DIR_POS_Z ? 1 : dir == DIR_NEG_Z ? -1 : 0);
                            boolean visible;
                            if (dir == DIR_POS_Y) {
                                if (ny >= vertical) {
                                    visible = true;
                                } else {
                                    int nk = kind[(ny * tileDim + z) * tileDim + x] & 0xFF;
                                    visible = faceVisible(cellKind, nk);
                                }
                            } else if (dir == DIR_NEG_Y) {
                                if (ny < 0) {
                                    continue;
                                }
                                int nk = kind[(ny * tileDim + z) * tileDim + x] & 0xFF;
                                visible = faceVisible(cellKind, nk);
                            } else {
                                boolean inside = nx >= 0 && nx < tileDim && nz >= 0 && nz < tileDim;
                                if (inside) {
                                    int neighborCol = nz * tileDim + nx;
                                    byte neighborState = columnState[neighborCol];
                                    if (neighborState == 0) {
                                        int nk = kind[(y * tileDim + nz) * tileDim + nx] & 0xFF;
                                        visible = faceVisible(cellKind, nk);
                                    } else if (neighborState == 1) {
                                        int nk = nearChunkKindAt(nx, y, nz);
                                        if (nk == NEIGHBOR_NEAR) {
                                            continue;
                                        }
                                        visible = faceVisible(cellKind, nk);
                                    } else {
                                        continue;
                                    }
                                } else {
                                    if (subdivideBoundary) {
                                        continue;
                                    }
                                    float worldX = originX + (x + 0.5f) * stride;
                                    float worldY = worldMinY + (y + 0.5f) * stride;
                                    float worldZ = originZ + (z + 0.5f) * stride;
                                    int nk = neighborKindAcrossBoundary(boundaryDir, neighborStride,
                                            worldX, worldY, worldZ);
                                    if (nk == NEIGHBOR_OPEN || nk == NEIGHBOR_NEAR) {
                                        continue;
                                    }
                                    visible = faceVisible(cellKind, nk);
                                }
                            }
                            if (!visible) {
                                continue;
                            }
                            int materialId = material[index];
                            if (materialId <= 0) {
                                materialId = defaultMaterialId;
                            }
                            long extra = 0L;
                            if (!Float.isNaN(topOverride[col]) && y == topVoxelY[col]
                                    && dir != DIR_NEG_Y) {
                                extra = Math.round(topOverride[col] * 16.0f) + 1L;
                            }
                            mask[v * maskW + u] = ((long) (materialId & 0xFFFFFFFFL) << 32)
                                    | (extra & 0xFFFFFFFFL);
                        }
                    }
                    greedyMerge(dir, slice, mask, maskW, maskH);
                }
            }
        }

        private void greedyMerge(int dir, int slice, long[] mask, int maskW, int maskH) {
            for (int v = 0; v < maskH; v++) {
                for (int u = 0; u < maskW; u++) {
                    long key = mask[v * maskW + u];
                    if (key == 0L) {
                        continue;
                    }
                    int width = 1;
                    while (u + width < maskW && mask[v * maskW + u + width] == key) {
                        width++;
                    }
                    int height = 1;
                    while (v + height < maskH) {
                        boolean matches = true;
                        for (int du = 0; du < width; du++) {
                            if (mask[(v + height) * maskW + u + du] != key) {
                                matches = false;
                                break;
                            }
                        }
                        if (!matches) {
                            break;
                        }
                        height++;
                    }
                    for (int dv = 0; dv < height; dv++) {
                        for (int du = 0; du < width; du++) {
                            mask[(v + dv) * maskW + u + du] = 0L;
                        }
                    }
                    emitGreedyQuad(dir, slice, u, v, width, height, key);
                }
            }
        }

        private void emitGreedyQuad(int dir, int slice, int u, int v, int width, int height,
                                    long key) {
            int materialId = (int) (key >>> 32);
            long extra = key & 0xFFFFFFFFL;
            float overrideRel = extra != 0L ? (extra - 1L) / 16.0f : Float.NaN;
            boolean verticalSide = dir == DIR_POS_X || dir == DIR_NEG_X
                    || dir == DIR_POS_Z || dir == DIR_NEG_Z;
            switch (dir) {
                case DIR_POS_X -> {
                    float x = (slice + 1) * (float) stride;
                    float z0 = u * (float) stride;
                    float z1 = (u + width) * (float) stride;
                    float y0 = v * (float) stride;
                    float y1 = !Float.isNaN(overrideRel) ? overrideRel : (v + height) * (float) stride;
                    emitQuad(materialId, 1.0f, 0.0f, 0.0f,
                            x, y1, z1, x, y0, z1, x, y0, z0, x, y1, z0, verticalSide);
                }
                case DIR_NEG_X -> {
                    float x = slice * (float) stride;
                    float z0 = u * (float) stride;
                    float z1 = (u + width) * (float) stride;
                    float y0 = v * (float) stride;
                    float y1 = !Float.isNaN(overrideRel) ? overrideRel : (v + height) * (float) stride;
                    emitQuad(materialId, -1.0f, 0.0f, 0.0f,
                            x, y1, z0, x, y0, z0, x, y0, z1, x, y1, z1, verticalSide);
                }
                case DIR_POS_Y -> {
                    float x0 = u * (float) stride;
                    float x1 = (u + width) * (float) stride;
                    float z0 = v * (float) stride;
                    float z1 = (v + height) * (float) stride;
                    float y = !Float.isNaN(overrideRel) ? overrideRel : (slice + 1) * (float) stride;
                    float nx = 0.0f;
                    float ny = 1.0f;
                    float nz = 0.0f;
                    if (normalX != null) {
                        float sumX = 0.0f;
                        float sumY = 0.0f;
                        float sumZ = 0.0f;
                        for (int dz = 0; dz < height; dz++) {
                            int z = v + dz;
                            for (int dx = 0; dx < width; dx++) {
                                int x = u + dx;
                                int col = z * tileDim + x;
                                int index = (slice * tileDim + z) * tileDim + x;
                                int cellKind = kind[index] & 0xFF;
                                if (topVoxelY[col] == slice
                                        && cellKind == LodVoxelHierarchy.KIND_OPAQUE) {
                                    sumX += normalX[col];
                                    sumY += normalY[col];
                                    sumZ += normalZ[col];
                                } else {
                                    sumY += 1.0f;
                                }
                            }
                        }
                        float length = (float) Math.sqrt(sumX * sumX + sumY * sumY + sumZ * sumZ);
                        if (length > 1.0e-6f) {
                            nx = sumX / length;
                            ny = sumY / length;
                            nz = sumZ / length;
                        }
                    }
                    emitQuad(materialId, nx, ny, nz,
                            x0, y, z0, x0, y, z1, x1, y, z1, x1, y, z0, false);
                }
                case DIR_NEG_Y -> {
                    float x0 = u * (float) stride;
                    float x1 = (u + width) * (float) stride;
                    float z0 = v * (float) stride;
                    float z1 = (v + height) * (float) stride;
                    float y = slice * (float) stride;
                    emitQuad(materialId, 0.0f, -1.0f, 0.0f,
                            x0, y, z0, x1, y, z0, x1, y, z1, x0, y, z1, false);
                }
                case DIR_POS_Z -> {
                    float z = (slice + 1) * (float) stride;
                    float x0 = u * (float) stride;
                    float x1 = (u + width) * (float) stride;
                    float y0 = v * (float) stride;
                    float y1 = !Float.isNaN(overrideRel) ? overrideRel : (v + height) * (float) stride;
                    emitQuad(materialId, 0.0f, 0.0f, 1.0f,
                            x0, y1, z, x0, y0, z, x1, y0, z, x1, y1, z, verticalSide);
                }
                default -> {
                    float z = slice * (float) stride;
                    float x0 = u * (float) stride;
                    float x1 = (u + width) * (float) stride;
                    float y0 = v * (float) stride;
                    float y1 = !Float.isNaN(overrideRel) ? overrideRel : (v + height) * (float) stride;
                    emitQuad(materialId, 0.0f, 0.0f, -1.0f,
                            x1, y1, z, x1, y0, z, x0, y0, z, x0, y1, z, verticalSide);
                }
            }
        }

        private void emitSubdividedBoundaryFaces() {
            for (int boundaryDir = 0; boundaryDir < 4; boundaryDir++) {
                int neighborStride = boundary.stride(boundaryDir);
                if (neighborStride <= 0 || neighborStride >= stride || boundary.halo() == null) {
                    continue;
                }
                int factor = stride / neighborStride;
                if (boundaryDir == 0 || boundaryDir == 1) {
                    boolean posX = boundaryDir == 0;
                    int x = posX ? tileDim - 1 : 0;
                    float planeX = posX ? tileDim * (float) stride : 0.0f;
                    for (int y = 0; y < vertical; y++) {
                        for (int z = 0; z < tileDim; z++) {
                            int col = z * tileDim + x;
                            if (columnState[col] != 0) {
                                continue;
                            }
                            int index = (y * tileDim + z) * tileDim + x;
                            int cellKind = kind[index] & 0xFF;
                            if (cellKind == LodVoxelHierarchy.KIND_EMPTY) {
                                continue;
                            }
                            int materialId = material[index] > 0 ? material[index] : defaultMaterialId;
                            for (int sy = 0; sy < factor; sy++) {
                                float y0 = y * stride + sy * neighborStride;
                                float y1 = y0 + neighborStride;
                                float worldY = worldMinY + y0 + neighborStride * 0.5f;
                                for (int sz = 0; sz < factor; sz++) {
                                    float z0 = z * stride + sz * neighborStride;
                                    float z1 = z0 + neighborStride;
                                    float worldZ = originZ + z0 + neighborStride * 0.5f;
                                    int nk = neighborKindAcrossBoundary(boundaryDir, neighborStride,
                                            originX + (x + 0.5f) * stride, worldY, worldZ);
                                    if (nk == NEIGHBOR_OPEN || nk == NEIGHBOR_NEAR
                                            || !faceVisible(cellKind, nk)) {
                                        continue;
                                    }
                                    if (posX) {
                                        emitQuad(materialId, 1.0f, 0.0f, 0.0f,
                                                planeX, y1, z1, planeX, y0, z1,
                                                planeX, y0, z0, planeX, y1, z0, true);
                                    } else {
                                        emitQuad(materialId, -1.0f, 0.0f, 0.0f,
                                                planeX, y1, z0, planeX, y0, z0,
                                                planeX, y0, z1, planeX, y1, z1, true);
                                    }
                                }
                            }
                        }
                    }
                } else {
                    boolean posZ = boundaryDir == 2;
                    int z = posZ ? tileDim - 1 : 0;
                    float planeZ = posZ ? tileDim * (float) stride : 0.0f;
                    for (int y = 0; y < vertical; y++) {
                        for (int x = 0; x < tileDim; x++) {
                            int col = z * tileDim + x;
                            if (columnState[col] != 0) {
                                continue;
                            }
                            int index = (y * tileDim + z) * tileDim + x;
                            int cellKind = kind[index] & 0xFF;
                            if (cellKind == LodVoxelHierarchy.KIND_EMPTY) {
                                continue;
                            }
                            int materialId = material[index] > 0 ? material[index] : defaultMaterialId;
                            for (int sy = 0; sy < factor; sy++) {
                                float y0 = y * stride + sy * neighborStride;
                                float y1 = y0 + neighborStride;
                                float worldY = worldMinY + y0 + neighborStride * 0.5f;
                                for (int sx = 0; sx < factor; sx++) {
                                    float x0 = x * stride + sx * neighborStride;
                                    float x1 = x0 + neighborStride;
                                    float worldX = originX + x0 + neighborStride * 0.5f;
                                    int nk = neighborKindAcrossBoundary(boundaryDir, neighborStride,
                                            worldX, worldY, originZ + (z + 0.5f) * stride);
                                    if (nk == NEIGHBOR_OPEN || nk == NEIGHBOR_NEAR
                                            || !faceVisible(cellKind, nk)) {
                                        continue;
                                    }
                                    if (posZ) {
                                        emitQuad(materialId, 0.0f, 0.0f, 1.0f,
                                                x0, y1, planeZ, x0, y0, planeZ,
                                                x1, y0, planeZ, x1, y1, planeZ, true);
                                    } else {
                                        emitQuad(materialId, 0.0f, 0.0f, -1.0f,
                                                x1, y1, planeZ, x1, y0, planeZ,
                                                x0, y0, planeZ, x0, y1, planeZ, true);
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        private void emitOverrideSteps() {
            if (ownership == null) {
                return;
            }
            for (int tz = 0; tz < tileDim; tz++) {
                for (int tx = 0; tx < tileDim; tx++) {
                    int col = tz * tileDim + tx;
                    float ourH = topOverride[col];
                    if (Float.isNaN(ourH)) {
                        continue;
                    }
                    int ourTopY = topVoxelY[col];
                    if (ourTopY < 0) {
                        continue;
                    }
                    int ourIndex = (ourTopY * tileDim + tz) * tileDim + tx;
                    int ourKind = kind[ourIndex] & 0xFF;
                    int ourMat = material[ourIndex] > 0 ? material[ourIndex] : defaultMaterialId;
                    for (int dir = 0; dir < 4; dir++) {
                        int nx = tx + (dir == 0 ? 1 : dir == 1 ? -1 : 0);
                        int nz = tz + (dir == 2 ? 1 : dir == 3 ? -1 : 0);
                        if (nx < 0 || nx >= tileDim || nz < 0 || nz >= tileDim) {
                            continue;
                        }
                        int nCol = nz * tileDim + nx;
                        if (columnState[nCol] != 0) {
                            continue;
                        }
                        int nTopY = topVoxelY[nCol];
                        if (nTopY < ourTopY) {
                            continue;
                        }
                        int nIndex = (nTopY * tileDim + nz) * tileDim + nx;
                        int nKind = kind[nIndex] & 0xFF;
                        int nMat = material[nIndex] > 0 ? material[nIndex] : defaultMaterialId;
                        boolean neighborHasOverride = !Float.isNaN(topOverride[nCol]);
                        float nbH = neighborHasOverride
                                ? topOverride[nCol]
                                : (nTopY + 1) * (float) stride;
                        if (nTopY == ourTopY) {
                            if (Math.abs(nbH - ourH) <= EPSILON) {
                                continue;
                            }
                            if (neighborHasOverride && ourH > nbH) {
                                continue;
                            }
                            boolean ourOpaque = ourKind == LodVoxelHierarchy.KIND_OPAQUE
                                    || ourKind == LodVoxelHierarchy.KIND_LAVA;
                            boolean nOpaque = nKind == LodVoxelHierarchy.KIND_OPAQUE
                                    || nKind == LodVoxelHierarchy.KIND_LAVA;
                            if (ourOpaque && nOpaque) {
                                if (ourH > nbH) {
                                    emitOverrideStep(tx, tz, dir, ourMat, nbH, ourH, false);
                                } else {
                                    emitOverrideStep(tx, tz, dir, nMat, ourH, nbH, true);
                                }
                            } else if (ourKind == LodVoxelHierarchy.KIND_WATER
                                    && nKind == LodVoxelHierarchy.KIND_WATER) {
                                if (ourH > nbH) {
                                    emitOverrideStep(tx, tz, dir, ourMat, nbH, ourH, false);
                                } else {
                                    emitOverrideStep(tx, tz, dir, nMat, ourH, nbH, true);
                                }
                            } else if (nKind == LodVoxelHierarchy.KIND_WATER
                                    && nbH > ourH + EPSILON) {
                                emitOverrideStep(tx, tz, dir, nMat, ourH, nbH, true);
                            }
                        } else {
                            float topWorld = (ourTopY + 1) * (float) stride;
                            if (ourH >= topWorld - EPSILON) {
                                continue;
                            }
                            boolean ourOpaque = ourKind == LodVoxelHierarchy.KIND_OPAQUE
                                    || ourKind == LodVoxelHierarchy.KIND_LAVA;
                            boolean nOpaque = nKind == LodVoxelHierarchy.KIND_OPAQUE
                                    || nKind == LodVoxelHierarchy.KIND_LAVA;
                            if (ourOpaque && nOpaque) {
                                emitOverrideStep(tx, tz, dir, nMat, ourH, topWorld, true);
                            } else if (nKind == LodVoxelHierarchy.KIND_WATER) {
                                emitOverrideStep(tx, tz, dir, nMat, ourH, topWorld, true);
                            }
                        }
                    }
                }
            }
        }

        private void emitOverrideStep(int tx, int tz, int neighborDir, int materialId,
                                      float yBottom, float yTop, boolean fromNeighbor) {
            if (yTop - yBottom <= EPSILON) {
                return;
            }
            float x0 = tx * (float) stride;
            float x1 = (tx + 1) * (float) stride;
            float z0 = tz * (float) stride;
            float z1 = (tz + 1) * (float) stride;
            if (neighborDir == 0 || neighborDir == 1) {
                boolean neighborPosX = neighborDir == 0;
                float planeX = neighborPosX ? x1 : x0;
                boolean normalPosX = neighborPosX != fromNeighbor;
                if (normalPosX) {
                    emitQuad(materialId, 1.0f, 0.0f, 0.0f,
                            planeX, yTop, z1, planeX, yBottom, z1,
                            planeX, yBottom, z0, planeX, yTop, z0, true);
                } else {
                    emitQuad(materialId, -1.0f, 0.0f, 0.0f,
                            planeX, yTop, z0, planeX, yBottom, z0,
                            planeX, yBottom, z1, planeX, yTop, z1, true);
                }
            } else {
                boolean neighborPosZ = neighborDir == 2;
                float planeZ = neighborPosZ ? z1 : z0;
                boolean normalPosZ = neighborPosZ != fromNeighbor;
                if (normalPosZ) {
                    emitQuad(materialId, 0.0f, 0.0f, 1.0f,
                            x0, yTop, planeZ, x0, yBottom, planeZ,
                            x1, yBottom, planeZ, x1, yTop, planeZ, true);
                } else {
                    emitQuad(materialId, 0.0f, 0.0f, -1.0f,
                            x1, yTop, planeZ, x1, yBottom, planeZ,
                            x0, yBottom, planeZ, x0, yTop, planeZ, true);
                }
            }
        }

        private int neighborKindAcrossBoundary(int boundaryDir, int neighborStride,
                                               float worldX, float worldY, float worldZ) {
            int dx = boundaryDir == 0 ? 1 : boundaryDir == 1 ? -1 : 0;
            int dz = boundaryDir == 2 ? 1 : boundaryDir == 3 ? -1 : 0;
            int neighborOriginX = (tile.x() + dx) * LodTileLayout.TILE_BLOCKS;
            int neighborOriginZ = (tile.z() + dz) * LodTileLayout.TILE_BLOCKS;
            int sampleStride = neighborStride > 0 ? neighborStride : stride;
            if (sampleStride < 2 || sampleStride > 16 || Integer.bitCount(sampleStride) != 1) {
                return NEIGHBOR_OPEN;
            }
            int neighborLevel = Integer.numberOfTrailingZeros(sampleStride);
            int neighborDim = 16 >> neighborLevel;
            int neighborTileDim = LodTileLayout.TILE_CHUNKS * neighborDim;
            int nx;
            int nz;
            float sampleWorldX;
            float sampleWorldZ;
            if (boundaryDir == 0) {
                nx = 0;
                sampleWorldX = neighborOriginX + sampleStride * 0.5f;
                nz = (int) Math.floor((worldZ - neighborOriginZ) / sampleStride);
                sampleWorldZ = neighborOriginZ + (nz + 0.5f) * sampleStride;
            } else if (boundaryDir == 1) {
                nx = neighborTileDim - 1;
                sampleWorldX = neighborOriginX + (nx + 0.5f) * sampleStride;
                nz = (int) Math.floor((worldZ - neighborOriginZ) / sampleStride);
                sampleWorldZ = neighborOriginZ + (nz + 0.5f) * sampleStride;
            } else if (boundaryDir == 2) {
                nz = 0;
                sampleWorldZ = neighborOriginZ + sampleStride * 0.5f;
                nx = (int) Math.floor((worldX - neighborOriginX) / sampleStride);
                sampleWorldX = neighborOriginX + (nx + 0.5f) * sampleStride;
            } else {
                nz = neighborTileDim - 1;
                sampleWorldZ = neighborOriginZ + (nz + 0.5f) * sampleStride;
                nx = (int) Math.floor((worldX - neighborOriginX) / sampleStride);
                sampleWorldX = neighborOriginX + (nx + 0.5f) * sampleStride;
            }
            int ny = (int) Math.floor((worldY - worldMinY) / sampleStride);
            int chunkX = Math.floorDiv((int) Math.floor(sampleWorldX), 16);
            int chunkZ = Math.floorDiv((int) Math.floor(sampleWorldZ), 16);
            boolean neighborNear = ownership != null && ownership.nearOwned(chunkX, chunkZ);
            if (!neighborNear && maxChunkDistance < Integer.MAX_VALUE
                    && Math.max(Math.abs(chunkX - playerChunkX),
                    Math.abs(chunkZ - playerChunkZ)) > maxChunkDistance) {
                return NEIGHBOR_OPEN;
            }
            if ((!neighborNear && neighborStride <= 0) || boundary.halo() == null) {
                return neighborNear ? NEIGHBOR_NEAR : NEIGHBOR_OPEN;
            }
            if (ny < 0) {
                return LodVoxelHierarchy.KIND_EMPTY;
            }
            if (nx < 0 || nx >= neighborTileDim || nz < 0 || nz >= neighborTileDim) {
                return neighborNear ? NEIGHBOR_NEAR : NEIGHBOR_OPEN;
            }
            int haloX = chunkX - tileChunkX + 1;
            int haloZ = chunkZ - tileChunkZ + 1;
            LodChunkSummary summary = boundary.summary(haloX, haloZ);
            if (summary == null || !summary.hasOctree()) {
                return neighborNear ? NEIGHBOR_NEAR : NEIGHBOR_OPEN;
            }
            LodVoxelHierarchy hierarchy = summary.octree();
            if (ny >= hierarchy.verticalCells(neighborLevel)) {
                return LodVoxelHierarchy.KIND_EMPTY;
            }
            int worldVoxelX = neighborOriginX + nx * sampleStride;
            int worldVoxelZ = neighborOriginZ + nz * sampleStride;
            int localX = (worldVoxelX & 15) >> neighborLevel;
            int localZ = (worldVoxelZ & 15) >> neighborLevel;
            int neighborKind = hierarchy.kindAt(neighborLevel, localX, ny, localZ);
            if (!options.emissive() && neighborKind == LodVoxelHierarchy.KIND_LAVA) {
                neighborKind = LodVoxelHierarchy.KIND_EMPTY;
            }
            return neighborKind;
        }

        private int nearChunkKindAt(int nx, int y, int nz) {
            int localChunkX = nx / dim;
            int localChunkZ = nz / dim;
            LodChunkSummary summary = summaries[localChunkZ * LodTileLayout.TILE_CHUNKS + localChunkX];
            if (summary == null || !summary.hasOctree()) {
                return NEIGHBOR_NEAR;
            }
            LodVoxelHierarchy hierarchy = summary.octree();
            if (y >= hierarchy.verticalCells(level)) {
                return LodVoxelHierarchy.KIND_EMPTY;
            }
            int neighborKind = hierarchy.kindAt(level, nx - localChunkX * dim, y,
                    nz - localChunkZ * dim);
            if (!options.emissive() && neighborKind == LodVoxelHierarchy.KIND_LAVA) {
                neighborKind = LodVoxelHierarchy.KIND_EMPTY;
            }
            return neighborKind;
        }

        private void emitQuad(int materialId, float nx, float ny, float nz,
                              float x0, float y0, float z0,
                              float x1, float y1, float z1,
                              float x2, float y2, float z2,
                              float x3, float y3, float z3,
                              boolean verticalSide) {
            int index = materialId > 0 ? materialId - 1 : defaultMaterialId - 1;
            long meta = palette.meta(index);
            int shade = palette.shade(index);
            int albedo = LodVoxelMaterial.albedoOf(meta);
            int faceAlbedo = verticalSide && options.sideMaterials()
                    ? LodVoxelMaterial.sideAlbedoOf(meta)
                    : albedo;
            int flags = LodVoxelMaterial.flagsOf(meta);
            int roughnessQ = LodVoxelMaterial.roughnessQOf(meta);
            int primFlags = (flags & 0xFF)
                    | ((LodVoxelMaterial.metalnessQOf(shade) & 0xFF) << 8)
                    | ((LodVoxelMaterial.emissionQOf(shade) & 0xFFFF) << 16);
            mesh.quad(x0, y0, z0, x1, y1, z1, x2, y2, z2, x3, y3, z3,
                    nx, ny, nz, faceAlbedo, roughnessQ, primFlags);
        }
    }

    private static final class MeshBuilder {
        private final FloatArrayList positions = new FloatArrayList();
        private final IntArrayList indices = new IntArrayList();
        private final IntArrayList prims = new IntArrayList();
        private int vertexBase;

        void quad(float x0, float y0, float z0,
                  float x1, float y1, float z1,
                  float x2, float y2, float z2,
                  float x3, float y3, float z3,
                  float nx, float ny, float nz,
                  int albedo, int roughnessQ, int flags) {
            positions.add(x0);
            positions.add(y0);
            positions.add(z0);
            positions.add(x1);
            positions.add(y1);
            positions.add(z1);
            positions.add(x2);
            positions.add(y2);
            positions.add(z2);
            positions.add(x3);
            positions.add(y3);
            positions.add(z3);
            indices.add(vertexBase);
            indices.add(vertexBase + 1);
            indices.add(vertexBase + 2);
            indices.add(vertexBase);
            indices.add(vertexBase + 2);
            indices.add(vertexBase + 3);
            vertexBase += 4;
            prim(nx, ny, nz, albedo, roughnessQ, flags);
            prim(nx, ny, nz, albedo, roughnessQ, flags);
        }

        private void prim(float nx, float ny, float nz, int albedo, int roughnessQ, int flags) {
            prims.add(Float.floatToRawIntBits(nx));
            prims.add(Float.floatToRawIntBits(ny));
            prims.add(Float.floatToRawIntBits(nz));
            prims.add(Float.floatToRawIntBits(roughnessQ / 255.0f));
            prims.add(Float.floatToRawIntBits(((albedo >>> 16) & 0xFF) / 255.0f));
            prims.add(Float.floatToRawIntBits(((albedo >>> 8) & 0xFF) / 255.0f));
            prims.add(Float.floatToRawIntBits((albedo & 0xFF) / 255.0f));
            prims.add(flags);
        }

        LodMesher.LodTileMesh build(int baseX, int baseY, int baseZ) {
            if (indices.isEmpty()) {
                return LodMesher.LodTileMesh.EMPTY;
            }
            int[] sourceIndices = indices.toIntArray();
            int[] sourcePrims = prims.toIntArray();
            int triangleCount = sourceIndices.length / 3;
            int solidCount = 0;
            for (int triangle = 0; triangle < triangleCount; triangle++) {
                if ((sourcePrims[triangle * 8 + 7] & LodChunkSummary.FLAG_WATER) == 0) {
                    solidCount++;
                }
            }
            int[] sortedIndices = new int[sourceIndices.length];
            int[] sortedPrims = new int[sourcePrims.length];
            int solidCursor = 0;
            int waterCursor = solidCount;
            for (int triangle = 0; triangle < triangleCount; triangle++) {
                boolean water = (sourcePrims[triangle * 8 + 7] & LodChunkSummary.FLAG_WATER) != 0;
                int destination = water ? waterCursor++ : solidCursor++;
                System.arraycopy(sourceIndices, triangle * 3, sortedIndices, destination * 3, 3);
                System.arraycopy(sourcePrims, triangle * 8, sortedPrims, destination * 8, 8);
            }
            return new LodMesher.LodTileMesh(positions.toFloatArray(), sortedIndices, sortedPrims,
                    baseX, baseY, baseZ, triangleCount, solidCount);
        }
    }
}
