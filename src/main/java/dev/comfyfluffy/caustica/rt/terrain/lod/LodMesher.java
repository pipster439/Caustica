package dev.comfyfluffy.caustica.rt.terrain.lod;

import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.ints.IntArrayList;

import java.util.Arrays;

/**
 * Pure-CPU greedy mesher for one far-terrain tile.
 *
 * <p>Cells are sampled from immutable chunk summaries. Top surfaces are rectangle-merged when their
 * height and material agree; merged top faces use the averaged terrain-gradient normal of their cells
 * unless slope normals are disabled. Water columns that sit above a solid floor emit both the water surface
 * and a separate solid seabed layer. Vertical faces are emitted only for real height discontinuities,
 * genuine data holes, and outer tile boundaries where no adjacent tile exists. Adjacent tiles share a
 * boundary context so exactly one side emits a cliff face and opposing coplanar walls are never
 * duplicated. Near-owned boundaries emit no LOD walls because full-detail terrain owns that space.
 */
public final class LodMesher {
    private static final float EPSILON = 1.0e-4f;
    private static final float MAX_SLOPE = 2.0f;
    private static final int FLAGS_MASK = 0xFF;
    private static final int METALNESS_SHIFT = 8;
    private static final int EMISSION_SHIFT = 16;
    private static final byte ABSENT = 0;
    private static final byte PRESENT = 1;
    private static final byte NEAR_OWNED = 2;
    private static final int DEFAULT_SEABED_ALBEDO = 0x7F7F7F;
    private static final int DEFAULT_SEABED_ROUGHNESS_Q = 217;
    private static final int HALO_GRID = 6;
    private static final int HALO_CELLS = HALO_GRID * HALO_GRID;

    private LodMesher() {
    }

    /** Mesh enrichment switches captured on the render thread before a tile build is dispatched. */
    public record Options(boolean emissive, boolean sideMaterials, boolean slopeNormals) {
        public static final Options DEFAULT = new Options(true, true, true);
    }

    /**
     * Neighbour-tile information for tile borders. The halo is a row-major 6x6 grid of chunk summaries:
     * the inner 4x4 cells are the tile itself and the one-chunk ring holds adjacent tile data sampled by
     * border walls. A stride of zero means no adjacent tile exists in that direction, so the border is
     * treated as an outer boundary skirt.
     */
    public record BoundaryContext(LodChunkSummary[] halo, int stridePosX, int strideNegX,
                                  int stridePosZ, int strideNegZ) {
        public static final BoundaryContext NONE = new BoundaryContext(null, 0, 0, 0, 0);

        public BoundaryContext {
            if (halo != null && halo.length != HALO_CELLS) {
                throw new IllegalArgumentException("Expected " + HALO_CELLS + " halo summaries, got "
                        + halo.length);
            }
        }

        int stride(int direction) {
            return switch (direction) {
                case 0 -> stridePosX;
                case 1 -> strideNegX;
                case 2 -> stridePosZ;
                default -> strideNegZ;
            };
        }

        LodChunkSummary summary(int haloX, int haloZ) {
            if (halo == null || haloX < 0 || haloX >= HALO_GRID || haloZ < 0 || haloZ >= HALO_GRID) {
                return null;
            }
            return halo[haloZ * HALO_GRID + haloX];
        }
    }

    /**
     * Build one tile mesh. {@code summaries} is row-major by tile-local chunk Z then X and must contain
     * exactly {@code TILE_CHUNKS²} entries; null entries are treated as unavailable cells.
     *
     * <p>This convenience overload uses {@code worldMinY = 0} for tests and tools that build synthetic
     * terrain. Production callers pass the level's minimum Y explicitly.
     */
    public static LodTileMesh build(LodTileKey tile, int stride, LodChunkSummary[] summaries,
                                    LodTileLayout.NearOwnership ownership) {
        return build(tile, stride, summaries, ownership, 0, 0, Integer.MAX_VALUE, 0,
                BoundaryContext.NONE);
    }

    /**
     * Build one tile using the supplied world minimum Y as the bottom of every open boundary skirt.
     */
    public static LodTileMesh build(LodTileKey tile, int stride, LodChunkSummary[] summaries,
                                    LodTileLayout.NearOwnership ownership, int worldMinY) {
        return build(tile, stride, summaries, ownership, 0, 0, Integer.MAX_VALUE, worldMinY,
                BoundaryContext.NONE);
    }

    /**
     * Build one tile while clipping cells that are not fully inside the configured maximum chunk
     * distance. Clipping at cell granularity prevents a tile from extending past the far boundary.
     * This convenience overload uses {@code worldMinY = 0} for tests and tools that build synthetic
     * terrain.
     */
    public static LodTileMesh build(LodTileKey tile, int stride, LodChunkSummary[] summaries,
                                    LodTileLayout.NearOwnership ownership,
                                    int playerChunkX, int playerChunkZ, int maxChunkDistance) {
        return build(tile, stride, summaries, ownership, playerChunkX, playerChunkZ, maxChunkDistance,
                0, BoundaryContext.NONE);
    }

    /**
     * Build one tile while clipping cells outside the maximum chunk distance and extending open
     * boundary skirts down to {@code worldMinY}.
     */
    public static LodTileMesh build(LodTileKey tile, int stride, LodChunkSummary[] summaries,
                                    LodTileLayout.NearOwnership ownership,
                                    int playerChunkX, int playerChunkZ, int maxChunkDistance,
                                    int worldMinY) {
        return build(tile, stride, summaries, ownership, playerChunkX, playerChunkZ, maxChunkDistance,
                worldMinY, BoundaryContext.NONE);
    }

    /**
     * Build one tile with adjacent-tile boundary information used to emit shared cliffs only once.
     */
    public static LodTileMesh build(LodTileKey tile, int stride, LodChunkSummary[] summaries,
                                    LodTileLayout.NearOwnership ownership,
                                    int playerChunkX, int playerChunkZ, int maxChunkDistance,
                                    int worldMinY, BoundaryContext boundary) {
        return build(tile, stride, summaries, ownership, playerChunkX, playerChunkZ, maxChunkDistance,
                worldMinY, boundary, Options.DEFAULT);
    }

    /**
     * Build one tile with adjacent-tile boundary information and explicit enrichment switches.
     */
    public static LodTileMesh build(LodTileKey tile, int stride, LodChunkSummary[] summaries,
                                    LodTileLayout.NearOwnership ownership,
                                    int playerChunkX, int playerChunkZ, int maxChunkDistance,
                                    int worldMinY, BoundaryContext boundary, Options options) {
        if (summaries.length != LodTileLayout.TILE_CHUNKS * LodTileLayout.TILE_CHUNKS) {
            throw new IllegalArgumentException("Expected " + (LodTileLayout.TILE_CHUNKS * LodTileLayout.TILE_CHUNKS)
                    + " tile summaries, got " + summaries.length);
        }
        BoundaryContext context = boundary == null ? BoundaryContext.NONE : boundary;
        Options activeOptions = options == null ? Options.DEFAULT : options;
        int cells = LodTileLayout.sampleCells(stride);
        int originX = tile.x() * LodTileLayout.TILE_BLOCKS;
        int originZ = tile.z() * LodTileLayout.TILE_BLOCKS;
        int tileChunkX = tile.x() * LodTileLayout.TILE_CHUNKS;
        int tileChunkZ = tile.z() * LodTileLayout.TILE_CHUNKS;

        int cellCount = cells * cells;
        byte[] states = new byte[cellCount];
        float[] heights = new float[cellCount];
        Arrays.fill(heights, Float.NaN);
        int[] albedos = new int[cellCount];
        int[] sideAlbedos = new int[cellCount];
        int[] roughness = new int[cellCount];
        int[] flags = new int[cellCount];
        boolean[] waterTops = new boolean[cellCount];
        boolean[] fluidTops = new boolean[cellCount];
        float[] floorHeights = new float[cellCount];
        Arrays.fill(floorHeights, Float.NaN);
        byte[] floorStates = new byte[cellCount];
        int[] floorAlbedos = new int[cellCount];
        int[] floorRoughness = new int[cellCount];
        int[] floorFlags = new int[cellCount];
        float minHeight = Float.POSITIVE_INFINITY;

        for (int gz = 0; gz < cells; gz++) {
            for (int gx = 0; gx < cells; gx++) {
                int cell = gz * cells + gx;
                int minX = originX + gx * stride;
                int minZ = originZ + gz * stride;
                int maxX = minX + stride - 1;
                int maxZ = minZ + stride - 1;
                if (maxChunkDistance < Integer.MAX_VALUE
                        && LodTileLayout.farthestChebyshev(playerChunkX, playerChunkZ,
                        minX >> 4, maxX >> 4, minZ >> 4, maxZ >> 4) > maxChunkDistance) {
                    continue;
                }
                if (ownership != null && overlapsNearOwnedChunk(minX, maxX, minZ, maxZ, ownership)) {
                    states[cell] = NEAR_OWNED;
                    continue;
                }
                int sampleX = minX + stride / 2;
                int sampleZ = minZ + stride / 2;
                int chunkX = sampleX >> 4;
                int chunkZ = sampleZ >> 4;
                int localChunkX = chunkX - tileChunkX;
                int localChunkZ = chunkZ - tileChunkZ;
                if (localChunkX < 0 || localChunkX >= LodTileLayout.TILE_CHUNKS
                        || localChunkZ < 0 || localChunkZ >= LodTileLayout.TILE_CHUNKS) {
                    continue;
                }
                LodChunkSummary summary = summaries[localChunkZ * LodTileLayout.TILE_CHUNKS + localChunkX];
                if (summary == null) {
                    continue;
                }
                int column = LodChunkSummary.columnIndex(sampleX, sampleZ);
                int surfaceQ = summary.surfaceYQ(column);
                int waterQ = summary.waterYQ(column);
                int columnFlags = summary.flags(column) & FLAGS_MASK;
                boolean fluidAbove = waterQ != LodChunkSummary.NO_WATER
                        && (surfaceQ == LodChunkSummary.NO_SURFACE || waterQ > surfaceQ);
                boolean lavaFluid = fluidAbove && (columnFlags & LodChunkSummary.FLAG_LAVA) != 0;
                boolean waterTop = fluidAbove && !lavaFluid;
                boolean lavaIgnored = lavaFluid && !activeOptions.emissive();
                if (lavaIgnored) {
                    lavaFluid = false;
                    waterTop = false;
                }
                int topQ = lavaIgnored ? surfaceQ : (lavaFluid || waterTop) ? waterQ : surfaceQ;
                if (topQ == LodChunkSummary.NO_SURFACE) {
                    continue;
                }
                states[cell] = PRESENT;
                float height = topQ / 16.0f;
                heights[cell] = height;
                minHeight = Math.min(minHeight, height);
                waterTops[cell] = waterTop;
                fluidTops[cell] = waterTop || lavaFluid;
                if (waterTop) {
                    columnFlags |= LodChunkSummary.FLAG_WATER;
                }
                int emissionQ = activeOptions.emissive() && !waterTop ? summary.emissionQ(column) : 0;
                if (emissionQ > 0) {
                    columnFlags |= LodChunkSummary.FLAG_EMISSIVE;
                }
                if (lavaIgnored) {
                    if (summary.hasSeabedMaterial(column)) {
                        albedos[cell] = summary.seabedAlbedo(column);
                        roughness[cell] = summary.seabedRoughnessQ(column);
                    } else {
                        albedos[cell] = DEFAULT_SEABED_ALBEDO;
                        roughness[cell] = DEFAULT_SEABED_ROUGHNESS_Q;
                    }
                    flags[cell] = 0;
                } else {
                    albedos[cell] = summary.albedo(column);
                    roughness[cell] = summary.roughnessQ(column);
                    flags[cell] = columnFlags
                            | (summary.metalnessQ(column) << METALNESS_SHIFT)
                            | (emissionQ << EMISSION_SHIFT);
                }
                if (!waterTop && !lavaFluid && !lavaIgnored && activeOptions.sideMaterials()
                        && summary.hasSideMaterial(column)) {
                    sideAlbedos[cell] = summary.sideAlbedo(column);
                } else {
                    sideAlbedos[cell] = albedos[cell];
                }
                if (waterTop && surfaceQ != LodChunkSummary.NO_SURFACE) {
                    floorStates[cell] = PRESENT;
                    floorHeights[cell] = surfaceQ / 16.0f;
                    if (summary.hasSeabedMaterial(column)) {
                        floorAlbedos[cell] = summary.seabedAlbedo(column);
                        floorRoughness[cell] = summary.seabedRoughnessQ(column);
                    } else {
                        floorAlbedos[cell] = DEFAULT_SEABED_ALBEDO;
                        floorRoughness[cell] = DEFAULT_SEABED_ROUGHNESS_Q;
                    }
                }
            }
        }
        if (cellCount == 0 || minHeight == Float.POSITIVE_INFINITY) {
            return LodTileMesh.EMPTY;
        }
        float[] normalX = new float[cellCount];
        float[] normalY = new float[cellCount];
        float[] normalZ = new float[cellCount];
        Arrays.fill(normalY, 1.0f);
        if (activeOptions.slopeNormals()) {
            computeSlopeNormals(cells, stride, states, heights, fluidTops,
                    normalX, normalY, normalZ);
        }
        int baseY = worldMinY;
        MeshBuilder mesh = new MeshBuilder();
        boolean[] used = new boolean[cellCount];
        emitTopSurfaces(mesh, cells, stride, baseY, states, heights, albedos, roughness, flags, used,
                normalX, normalY, normalZ);
        Arrays.fill(used, false);
        emitTopSurfaces(mesh, cells, stride, baseY, floorStates, floorHeights, floorAlbedos,
                floorRoughness, floorFlags, used, null, null, null);
        emitMainSides(mesh, tile, cells, stride, baseY, states, heights, albedos, sideAlbedos,
                roughness, flags, waterTops, floorHeights, context, ownership,
                playerChunkX, playerChunkZ, maxChunkDistance);
        emitFloorSides(mesh, tile, cells, stride, baseY, states, heights, waterTops, floorStates,
                floorHeights, floorAlbedos, floorRoughness, context, ownership,
                playerChunkX, playerChunkZ, maxChunkDistance);
        return mesh.build(originX, baseY, originZ);
    }

    private static boolean overlapsNearOwnedChunk(int minX, int maxX, int minZ, int maxZ,
                                                  LodTileLayout.NearOwnership ownership) {
        int minChunkX = minX >> 4;
        int maxChunkX = maxX >> 4;
        int minChunkZ = minZ >> 4;
        int maxChunkZ = maxZ >> 4;
        for (int chunkZ = minChunkZ; chunkZ <= maxChunkZ; chunkZ++) {
            for (int chunkX = minChunkX; chunkX <= maxChunkX; chunkX++) {
                if (ownership.nearOwned(chunkX, chunkZ)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void computeSlopeNormals(int cells, int stride, byte[] states, float[] heights,
                                            boolean[] fluidTops, float[] normalX, float[] normalY,
                                            float[] normalZ) {
        for (int gz = 0; gz < cells; gz++) {
            for (int gx = 0; gx < cells; gx++) {
                int cell = gz * cells + gx;
                if (states[cell] != PRESENT || fluidTops[cell]) {
                    continue;
                }
                float height = heights[cell];
                boolean hasLeft = gx > 0 && states[cell - 1] == PRESENT;
                boolean hasRight = gx + 1 < cells && states[cell + 1] == PRESENT;
                boolean hasBack = gz > 0 && states[cell - cells] == PRESENT;
                boolean hasFront = gz + 1 < cells && states[cell + cells] == PRESENT;
                float dhdx;
                if (hasLeft && hasRight) {
                    dhdx = (heights[cell + 1] - heights[cell - 1]) / (2.0f * stride);
                } else if (hasRight) {
                    dhdx = (heights[cell + 1] - height) / stride;
                } else if (hasLeft) {
                    dhdx = (height - heights[cell - 1]) / stride;
                } else {
                    dhdx = 0.0f;
                }
                float dhdz;
                if (hasBack && hasFront) {
                    dhdz = (heights[cell + cells] - heights[cell - cells]) / (2.0f * stride);
                } else if (hasFront) {
                    dhdz = (heights[cell + cells] - height) / stride;
                } else if (hasBack) {
                    dhdz = (height - heights[cell - cells]) / stride;
                } else {
                    dhdz = 0.0f;
                }
                dhdx = Math.clamp(dhdx, -MAX_SLOPE, MAX_SLOPE);
                dhdz = Math.clamp(dhdz, -MAX_SLOPE, MAX_SLOPE);
                float invLength = (float) (1.0 / Math.sqrt(dhdx * dhdx + 1.0f + dhdz * dhdz));
                normalX[cell] = -dhdx * invLength;
                normalY[cell] = invLength;
                normalZ[cell] = -dhdz * invLength;
            }
        }
    }

    private static void emitTopSurfaces(MeshBuilder mesh, int cells, int stride, int baseY,
                                        byte[] states, float[] heights, int[] albedos,
                                        int[] roughness, int[] flags, boolean[] used,
                                        float[] normalX, float[] normalY, float[] normalZ) {
        for (int gz = 0; gz < cells; gz++) {
            for (int gx = 0; gx < cells; gx++) {
                int cell = gz * cells + gx;
                if (states[cell] != PRESENT || used[cell]) {
                    continue;
                }
                int width = 1;
                while (gx + width < cells && canMergeTop(cell, cell + width, states, heights,
                        albedos, roughness, flags, used)) {
                    width++;
                }
                int depth = 1;
                while (gz + depth < cells && rowMatches(cell, gx, width, depth, cells, states, heights,
                        albedos, roughness, flags, used)) {
                    depth++;
                }
                float nx = 0.0f;
                float ny = 1.0f;
                float nz = 0.0f;
                if (normalX != null) {
                    float sumX = 0.0f;
                    float sumY = 0.0f;
                    float sumZ = 0.0f;
                    for (int dz = 0; dz < depth; dz++) {
                        for (int dx = 0; dx < width; dx++) {
                            int merged = (gz + dz) * cells + gx + dx;
                            sumX += normalX[merged];
                            sumY += normalY[merged];
                            sumZ += normalZ[merged];
                        }
                    }
                    float length = (float) Math.sqrt(sumX * sumX + sumY * sumY + sumZ * sumZ);
                    if (length > 1.0e-6f) {
                        nx = sumX / length;
                        ny = sumY / length;
                        nz = sumZ / length;
                    }
                }
                for (int dz = 0; dz < depth; dz++) {
                    for (int dx = 0; dx < width; dx++) {
                        used[(gz + dz) * cells + gx + dx] = true;
                    }
                }
                float x0 = gx * (float) stride;
                float x1 = (gx + width) * (float) stride;
                float z0 = gz * (float) stride;
                float z1 = (gz + depth) * (float) stride;
                float y = heights[cell] - baseY;
                mesh.quad(
                        x0, y, z0,
                        x0, y, z1,
                        x1, y, z1,
                        x1, y, z0,
                        nx, ny, nz,
                        albedos[cell], roughness[cell], flags[cell]);
            }
        }
    }

    private static boolean rowMatches(int firstCell, int gx, int width, int depth, int cells,
                                      byte[] states, float[] heights, int[] albedos,
                                      int[] roughness, int[] flags, boolean[] used) {
        int row = (firstCell / cells + depth) * cells + gx;
        for (int dx = 0; dx < width; dx++) {
            int cell = row + dx;
            if (!canMergeTop(firstCell, cell, states, heights, albedos, roughness, flags, used)) {
                return false;
            }
        }
        return true;
    }

    private static boolean canMergeTop(int firstCell, int cell, byte[] states, float[] heights,
                                       int[] albedos, int[] roughness, int[] flags, boolean[] used) {
        return states[cell] == PRESENT
                && !used[cell]
                && heights[cell] == heights[firstCell]
                && albedos[cell] == albedos[firstCell]
                && roughness[cell] == roughness[firstCell]
                && flags[cell] == flags[firstCell];
    }

    private static void emitMainSides(MeshBuilder mesh, LodTileKey tile, int cells, int stride,
                                      int baseY, byte[] states, float[] heights, int[] albedos,
                                      int[] sideAlbedos, int[] roughness, int[] flags,
                                      boolean[] waterTops, float[] floorHeights,
                                      BoundaryContext boundary,
                                      LodTileLayout.NearOwnership ownership,
                                      int playerChunkX, int playerChunkZ, int maxChunkDistance) {
        int originX = tile.x() * LodTileLayout.TILE_BLOCKS;
        int originZ = tile.z() * LodTileLayout.TILE_BLOCKS;
        int tileChunkX = tile.x() * LodTileLayout.TILE_CHUNKS;
        int tileChunkZ = tile.z() * LodTileLayout.TILE_CHUNKS;
        for (int gz = 0; gz < cells; gz++) {
            for (int gx = 0; gx < cells; gx++) {
                int cell = gz * cells + gx;
                if (states[cell] != PRESENT) {
                    continue;
                }
                float top = heights[cell];
                float x0 = gx * (float) stride;
                float x1 = (gx + 1) * (float) stride;
                float z0 = gz * (float) stride;
                float z1 = (gz + 1) * (float) stride;
                boolean ownWater = waterTops[cell];
                int sideAlbedo = ownWater ? albedos[cell] : sideAlbedos[cell];
                float ownWaterBottom = baseY;
                if (ownWater) {
                    float floor = floorHeights[cell];
                    ownWaterBottom = Float.isNaN(floor) ? baseY : Math.max(baseY, floor);
                }
                for (int direction = 0; direction < 4; direction++) {
                    int nx = gx + (direction == 0 ? 1 : direction == 1 ? -1 : 0);
                    int nz = gz + (direction == 2 ? 1 : direction == 3 ? -1 : 0);
                    boolean outside = nx < 0 || nx >= cells || nz < 0 || nz >= cells;
                    if (outside) {
                        emitBoundarySides(mesh, direction, top, ownWater, ownWaterBottom, baseY,
                                x0, x1, z0, z1, gx, gz, stride,
                                albedos[cell], sideAlbedo, roughness[cell], flags[cell],
                                tile, originX, originZ, tileChunkX, tileChunkZ,
                                boundary, ownership, playerChunkX, playerChunkZ, maxChunkDistance);
                    } else {
                        int neighbor = nz * cells + nx;
                        byte neighborState = states[neighbor];
                        if (neighborState == NEAR_OWNED) {
                            continue;
                        }
                        float bottom;
                        if (neighborState == PRESENT) {
                            if (ownWater) {
                                float neighborTop = heights[neighbor];
                                if (neighborTop >= top - EPSILON) {
                                    continue;
                                }
                                bottom = Math.max(ownWaterBottom, neighborTop);
                            } else {
                                float neighborSolid = solidHeight(neighbor, heights, waterTops, floorHeights);
                                if (Float.isNaN(neighborSolid)) {
                                    continue;
                                }
                                if (neighborSolid >= top - EPSILON) {
                                    continue;
                                }
                                bottom = Math.max(baseY, neighborSolid);
                            }
                        } else {
                            // Missing neighbour data (unloaded or partial tile) must not become a
                            // full-depth wall down to the world floor.
                            continue;
                        }
                        if (top - bottom < EPSILON) {
                            continue;
                        }
                        int alongStart = (direction < 2) ? gz * stride : gx * stride;
                        emitSideSegment(mesh, direction, top, bottom, baseY, x0, x1, z0, z1,
                                alongStart, alongStart + stride,
                                sideAlbedo, roughness[cell], flags[cell]);
                    }
                }
            }
        }
    }

    private static void emitBoundarySides(MeshBuilder mesh, int direction, float top,
                                          boolean ownWater, float ownWaterBottom, int baseY,
                                          float x0, float x1, float z0, float z1,
                                          int gx, int gz, int stride,
                                          int albedo, int sideAlbedo, int roughnessQ, int flags,
                                          LodTileKey tile, int originX, int originZ,
                                          int tileChunkX, int tileChunkZ,
                                          BoundaryContext boundary,
                                          LodTileLayout.NearOwnership ownership,
                                          int playerChunkX, int playerChunkZ, int maxChunkDistance) {
        int neighborStride = boundary.stride(direction);
        int alongStart = (direction < 2) ? gz * stride : gx * stride;
        int alongEnd = alongStart + stride;
        if (neighborStride <= 0 || boundary.halo() == null) {
            // Outer tile/max-distance boundary: leave the top surface open instead of dropping a
            // full-height skirt to the world floor, which reads as a separate floating chunk.
            return;
        }
        int segment = alongStart;
        while (segment < alongEnd) {
            int neighborCellStart = (segment / neighborStride) * neighborStride;
            int segmentEnd = Math.min(alongEnd, neighborCellStart + neighborStride);
            NeighborSample sample = sampleBoundary(direction, neighborStride, neighborCellStart,
                    tile, originX, originZ, tileChunkX, tileChunkZ, boundary, ownership,
                    playerChunkX, playerChunkZ, maxChunkDistance);
            if (sample.kind == NEAR_OWNED) {
                segment = segmentEnd;
                continue;
            }
            float bottom;
            if (sample.kind == ABSENT) {
                segment = segmentEnd;
                continue;
            } else if (ownWater) {
                if (sample.mainTop >= top - EPSILON) {
                    segment = segmentEnd;
                    continue;
                }
                bottom = Math.max(ownWaterBottom, sample.mainTop);
            } else {
                float neighborSolid = sample.solidTop;
                if (Float.isNaN(neighborSolid)) {
                    segment = segmentEnd;
                    continue;
                } else if (neighborSolid >= top - EPSILON) {
                    segment = segmentEnd;
                    continue;
                } else {
                    bottom = Math.max(baseY, neighborSolid);
                }
            }
            if (top - bottom >= EPSILON) {
                emitSideSegment(mesh, direction, top, bottom, baseY, x0, x1, z0, z1,
                        segment, segmentEnd, ownWater ? albedo : sideAlbedo, roughnessQ, flags);
            }
            segment = segmentEnd;
        }
    }

    private static void emitFloorSides(MeshBuilder mesh, LodTileKey tile, int cells, int stride,
                                       int baseY, byte[] states, float[] heights, boolean[] waterTops,
                                       byte[] floorStates, float[] floorHeights, int[] floorAlbedos,
                                       int[] floorRoughness, BoundaryContext boundary,
                                       LodTileLayout.NearOwnership ownership,
                                       int playerChunkX, int playerChunkZ, int maxChunkDistance) {
        int originX = tile.x() * LodTileLayout.TILE_BLOCKS;
        int originZ = tile.z() * LodTileLayout.TILE_BLOCKS;
        int tileChunkX = tile.x() * LodTileLayout.TILE_CHUNKS;
        int tileChunkZ = tile.z() * LodTileLayout.TILE_CHUNKS;
        for (int gz = 0; gz < cells; gz++) {
            for (int gx = 0; gx < cells; gx++) {
                int cell = gz * cells + gx;
                if (floorStates[cell] != PRESENT) {
                    continue;
                }
                float top = floorHeights[cell];
                float x0 = gx * (float) stride;
                float x1 = (gx + 1) * (float) stride;
                float z0 = gz * (float) stride;
                float z1 = (gz + 1) * (float) stride;
                for (int direction = 0; direction < 4; direction++) {
                    int nx = gx + (direction == 0 ? 1 : direction == 1 ? -1 : 0);
                    int nz = gz + (direction == 2 ? 1 : direction == 3 ? -1 : 0);
                    boolean outside = nx < 0 || nx >= cells || nz < 0 || nz >= cells;
                    int alongStart = (direction < 2) ? gz * stride : gx * stride;
                    int alongEnd = alongStart + stride;
                    if (outside) {
                        int neighborStride = boundary.stride(direction);
                        if (neighborStride <= 0 || boundary.halo() == null) {
                            continue;
                        }
                        int segment = alongStart;
                        while (segment < alongEnd) {
                            int neighborCellStart = (segment / neighborStride) * neighborStride;
                            int segmentEnd = Math.min(alongEnd, neighborCellStart + neighborStride);
                            NeighborSample sample = sampleBoundary(direction, neighborStride,
                                    neighborCellStart, tile, originX, originZ, tileChunkX, tileChunkZ,
                                    boundary, ownership, playerChunkX, playerChunkZ, maxChunkDistance);
                            if (sample.kind == NEAR_OWNED || sample.kind == ABSENT) {
                                segment = segmentEnd;
                                continue;
                            }
                            float bottom;
                            if (sample.waterTop) {
                                if (!sample.floorKnown) {
                                    segment = segmentEnd;
                                    continue;
                                }
                                bottom = Math.max(baseY, sample.floorHeight);
                            } else {
                                bottom = Math.max(baseY, sample.mainTop);
                            }
                            if (top - bottom >= EPSILON) {
                                emitSideSegment(mesh, direction, top, bottom, baseY, x0, x1, z0, z1,
                                        segment, segmentEnd, floorAlbedos[cell],
                                        floorRoughness[cell], 0);
                            }
                            segment = segmentEnd;
                        }
                    } else {
                        int neighbor = nz * cells + nx;
                        float bottom;
                        if (floorStates[neighbor] == PRESENT) {
                            float neighborFloor = floorHeights[neighbor];
                            if (neighborFloor >= top - EPSILON) {
                                continue;
                            }
                            bottom = Math.max(baseY, neighborFloor);
                        } else if (states[neighbor] == PRESENT) {
                            if (waterTops[neighbor]) {
                                // Neighbour water has no recorded floor: leave the seabed edge open
                                // instead of dropping a full-depth wall to the world floor.
                                continue;
                            } else {
                                float neighborLand = heights[neighbor];
                                if (neighborLand >= top - EPSILON) {
                                    continue;
                                }
                                bottom = Math.max(baseY, neighborLand);
                            }
                        } else if (states[neighbor] == NEAR_OWNED) {
                            continue;
                        } else {
                            // Missing neighbour data: leave the seabed edge open instead of a
                            // full-depth wall down to the world floor.
                            continue;
                        }
                        if (top - bottom < EPSILON) {
                            continue;
                        }
                        emitSideSegment(mesh, direction, top, bottom, baseY, x0, x1, z0, z1,
                                alongStart, alongEnd, floorAlbedos[cell], floorRoughness[cell], 0);
                    }
                }
            }
        }
    }

    private static float solidHeight(int cell, float[] heights, boolean[] waterTops,
                                     float[] floorHeights) {
        if (!waterTops[cell]) {
            return heights[cell];
        }
        float floor = floorHeights[cell];
        return Float.isNaN(floor) ? Float.NaN : floor;
    }

    private static NeighborSample sampleBoundary(int direction, int neighborStride,
                                                 int neighborCellStart,
                                                 LodTileKey tile, int originX, int originZ,
                                                 int tileChunkX, int tileChunkZ,
                                                 BoundaryContext boundary,
                                                 LodTileLayout.NearOwnership ownership,
                                                 int playerChunkX, int playerChunkZ,
                                                 int maxChunkDistance) {
        int sampleX;
        int sampleZ;
        int minX;
        int maxX;
        int minZ;
        int maxZ;
        int half = neighborStride / 2;
        if (direction == 0) {
            int plane = originX + LodTileLayout.TILE_BLOCKS;
            sampleX = plane + half;
            sampleZ = originZ + neighborCellStart + half;
            minX = plane;
            maxX = plane + neighborStride - 1;
            minZ = originZ + neighborCellStart;
            maxZ = minZ + neighborStride - 1;
        } else if (direction == 1) {
            int plane = originX;
            sampleX = plane - half;
            sampleZ = originZ + neighborCellStart + half;
            minX = plane - neighborStride;
            maxX = plane - 1;
            minZ = originZ + neighborCellStart;
            maxZ = minZ + neighborStride - 1;
        } else if (direction == 2) {
            int plane = originZ + LodTileLayout.TILE_BLOCKS;
            sampleZ = plane + half;
            sampleX = originX + neighborCellStart + half;
            minX = originX + neighborCellStart;
            maxX = minX + neighborStride - 1;
            minZ = plane;
            maxZ = plane + neighborStride - 1;
        } else {
            int plane = originZ;
            sampleZ = plane - half;
            sampleX = originX + neighborCellStart + half;
            minX = originX + neighborCellStart;
            maxX = minX + neighborStride - 1;
            minZ = plane - neighborStride;
            maxZ = plane - 1;
        }
        if (maxChunkDistance < Integer.MAX_VALUE
                && LodTileLayout.farthestChebyshev(playerChunkX, playerChunkZ,
                minX >> 4, maxX >> 4, minZ >> 4, maxZ >> 4) > maxChunkDistance) {
            return NeighborSample.ABSENT_SAMPLE;
        }
        if (ownership != null && overlapsNearOwnedChunk(minX, maxX, minZ, maxZ, ownership)) {
            return NeighborSample.NEAR_SAMPLE;
        }
        int haloX = (sampleX >> 4) - tileChunkX + 1;
        int haloZ = (sampleZ >> 4) - tileChunkZ + 1;
        LodChunkSummary summary = boundary.summary(haloX, haloZ);
        if (summary == null) {
            return NeighborSample.ABSENT_SAMPLE;
        }
        int column = LodChunkSummary.columnIndex(sampleX, sampleZ);
        int surfaceQ = summary.surfaceYQ(column);
        int waterQ = summary.waterYQ(column);
        boolean waterTop = waterQ != LodChunkSummary.NO_WATER
                && (surfaceQ == LodChunkSummary.NO_SURFACE || waterQ > surfaceQ);
        int topQ = waterTop ? waterQ : surfaceQ;
        if (topQ == LodChunkSummary.NO_SURFACE) {
            return NeighborSample.ABSENT_SAMPLE;
        }
        float mainTop = topQ / 16.0f;
        if (waterTop) {
            if (surfaceQ != LodChunkSummary.NO_SURFACE) {
                float floor = surfaceQ / 16.0f;
                return new NeighborSample(PRESENT, mainTop, floor, true, floor, true);
            }
            return new NeighborSample(PRESENT, mainTop, Float.NaN, true, Float.NaN, false);
        }
        return new NeighborSample(PRESENT, mainTop, mainTop, false, Float.NaN, false);
    }

    private static void emitSideSegment(MeshBuilder mesh, int direction, float top, float bottom,
                                        int baseY, float x0, float x1, float z0, float z1,
                                        int segmentStart, int segmentEnd,
                                        int albedo, int roughnessQ, int flags) {
        float yTop = top - baseY;
        float yBottom = bottom - baseY;
        switch (direction) {
            case 0 -> {
                float x = x1;
                mesh.quad(x, yTop, segmentEnd, x, yBottom, segmentEnd, x, yBottom, segmentStart,
                        x, yTop, segmentStart, 1.0f, 0.0f, 0.0f, albedo, roughnessQ, flags);
            }
            case 1 -> {
                float x = x0;
                mesh.quad(x, yTop, segmentStart, x, yBottom, segmentStart, x, yBottom, segmentEnd,
                        x, yTop, segmentEnd, -1.0f, 0.0f, 0.0f, albedo, roughnessQ, flags);
            }
            case 2 -> {
                float z = z1;
                mesh.quad(segmentStart, yTop, z, segmentStart, yBottom, z, segmentEnd, yBottom, z,
                        segmentEnd, yTop, z, 0.0f, 0.0f, 1.0f, albedo, roughnessQ, flags);
            }
            default -> {
                float z = z0;
                mesh.quad(segmentEnd, yTop, z, segmentEnd, yBottom, z, segmentStart, yBottom, z,
                        segmentStart, yTop, z, 0.0f, 0.0f, -1.0f, albedo, roughnessQ, flags);
            }
        }
    }

    public record LodTileMesh(float[] positions, int[] indices, int[] primWords,
                              int baseX, int baseY, int baseZ, int triangleCount,
                              int solidTriangleCount) {
        public static final LodTileMesh EMPTY = new LodTileMesh(
                new float[0], new int[0], new int[0], 0, 0, 0, 0, 0);

        public boolean isEmpty() {
            return triangleCount == 0;
        }
    }

    private record NeighborSample(int kind, float mainTop, float solidTop, boolean waterTop,
                                  float floorHeight, boolean floorKnown) {
        private static final NeighborSample ABSENT_SAMPLE =
                new NeighborSample(ABSENT, 0.0f, 0.0f, false, Float.NaN, false);
        private static final NeighborSample NEAR_SAMPLE =
                new NeighborSample(NEAR_OWNED, 0.0f, 0.0f, false, Float.NaN, false);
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
            positions.add(x0); positions.add(y0); positions.add(z0);
            positions.add(x1); positions.add(y1); positions.add(z1);
            positions.add(x2); positions.add(y2); positions.add(z2);
            positions.add(x3); positions.add(y3); positions.add(z3);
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

        LodTileMesh build(int baseX, int baseY, int baseZ) {
            if (indices.isEmpty()) {
                return LodTileMesh.EMPTY;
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
            // The LOD BLAS uses the same fixed geometry order as near terrain. Geometry 0 is solid and
            // geometry 3 is water; keeping the two index ranges contiguous lets the shader recover the
            // per-bucket primitive base from the section table.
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
            return new LodTileMesh(positions.toFloatArray(), sortedIndices, sortedPrims,
                    baseX, baseY, baseZ, triangleCount, solidCount);
        }
    }
}
