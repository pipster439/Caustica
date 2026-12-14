package dev.comfyfluffy.caustica.rt.terrain.lod;

import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.ints.IntArrayList;

/**
 * Pure-CPU greedy mesher for one far-terrain tile.
 *
 * <p>Cells are sampled from immutable chunk summaries. Top surfaces are rectangle-merged when their
 * height and material agree; vertical faces are emitted only toward lower neighbours or missing/near
 * ownership. Tile edges, missing summaries, and near-owned boundaries extend their side faces to the
 * world minimum Y so adjacent tiles cannot expose a vertical slit at their shared edge.
 */
public final class LodMesher {
    private static final float EPSILON = 1.0e-4f;
    private static final int FLAGS_MASK = 0xFF;
    private static final int METALNESS_SHIFT = 8;
    private static final byte ABSENT = 0;
    private static final byte PRESENT = 1;
    private static final byte NEAR_OWNED = 2;

    private LodMesher() {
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
        return build(tile, stride, summaries, ownership, 0, 0, Integer.MAX_VALUE, 0);
    }

    /**
     * Build one tile using the supplied world minimum Y as the bottom of every open boundary skirt.
     */
    public static LodTileMesh build(LodTileKey tile, int stride, LodChunkSummary[] summaries,
                                    LodTileLayout.NearOwnership ownership, int worldMinY) {
        return build(tile, stride, summaries, ownership, 0, 0, Integer.MAX_VALUE, worldMinY);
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
        return build(tile, stride, summaries, ownership, playerChunkX, playerChunkZ, maxChunkDistance, 0);
    }

    /**
     * Build one tile while clipping cells outside the maximum chunk distance and extending open
     * boundary skirts down to {@code worldMinY}.
     */
    public static LodTileMesh build(LodTileKey tile, int stride, LodChunkSummary[] summaries,
                                    LodTileLayout.NearOwnership ownership,
                                    int playerChunkX, int playerChunkZ, int maxChunkDistance,
                                    int worldMinY) {
        if (summaries.length != LodTileLayout.TILE_CHUNKS * LodTileLayout.TILE_CHUNKS) {
            throw new IllegalArgumentException("Expected " + (LodTileLayout.TILE_CHUNKS * LodTileLayout.TILE_CHUNKS)
                    + " tile summaries, got " + summaries.length);
        }
        int cells = LodTileLayout.sampleCells(stride);
        int originX = tile.x() * LodTileLayout.TILE_BLOCKS;
        int originZ = tile.z() * LodTileLayout.TILE_BLOCKS;
        int tileChunkX = tile.x() * LodTileLayout.TILE_CHUNKS;
        int tileChunkZ = tile.z() * LodTileLayout.TILE_CHUNKS;

        byte[] states = new byte[cells * cells];
        float[] heights = new float[cells * cells];
        int[] albedos = new int[cells * cells];
        int[] roughness = new int[cells * cells];
        int[] flags = new int[cells * cells];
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
                int topQ = surfaceQ;
                if (waterQ != LodChunkSummary.NO_WATER
                        && (topQ == LodChunkSummary.NO_SURFACE || waterQ > topQ)) {
                    topQ = waterQ;
                }
                if (topQ == LodChunkSummary.NO_SURFACE) {
                    continue;
                }
                states[cell] = PRESENT;
                float height = topQ / 16.0f;
                heights[cell] = height;
                minHeight = Math.min(minHeight, height);
                albedos[cell] = summary.albedo(column);
                roughness[cell] = summary.roughnessQ(column);
                flags[cell] = (summary.flags(column) & FLAGS_MASK)
                        | (summary.metalnessQ(column) << METALNESS_SHIFT);
            }
        }
        if (states.length == 0 || minHeight == Float.POSITIVE_INFINITY) {
            return LodTileMesh.EMPTY;
        }
        int baseY = worldMinY;
        MeshBuilder mesh = new MeshBuilder();
        boolean[] used = new boolean[cells * cells];
        emitTopSurfaces(mesh, cells, stride, baseY, states, heights, albedos, roughness, flags, used);
        emitSides(mesh, cells, stride, baseY, states, heights, albedos, roughness, flags);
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

    private static void emitTopSurfaces(MeshBuilder mesh, int cells, int stride, int baseY,
                                        byte[] states, float[] heights, int[] albedos,
                                        int[] roughness, int[] flags, boolean[] used) {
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
                        0.0f, 1.0f, 0.0f,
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

    private static void emitSides(MeshBuilder mesh, int cells, int stride, int baseY,
                                  byte[] states, float[] heights, int[] albedos,
                                  int[] roughness, int[] flags) {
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
                for (int direction = 0; direction < 4; direction++) {
                    int nx = gx + (direction == 0 ? 1 : direction == 1 ? -1 : 0);
                    int nz = gz + (direction == 2 ? 1 : direction == 3 ? -1 : 0);
                    boolean outside = nx < 0 || nx >= cells || nz < 0 || nz >= cells;
                    float bottom;
                    if (outside) {
                        bottom = baseY;
                    } else {
                        int neighbor = nz * cells + nx;
                        if (states[neighbor] == PRESENT) {
                            if (heights[neighbor] >= top - EPSILON) {
                                continue;
                            }
                            bottom = Math.max(baseY, heights[neighbor]);
                        } else {
                            bottom = baseY;
                        }
                    }
                    if (top - bottom < EPSILON) {
                        continue;
                    }
                    float yTop = top - baseY;
                    float yBottom = bottom - baseY;
                    switch (direction) {
                        case 0 -> {
                            float x = x1;
                            mesh.quad(x, yTop, z1, x, yBottom, z1, x, yBottom, z0, x, yTop, z0,
                                    1.0f, 0.0f, 0.0f, albedos[cell], roughness[cell], flags[cell]);
                        }
                        case 1 -> {
                            float x = x0;
                            mesh.quad(x, yTop, z0, x, yBottom, z0, x, yBottom, z1, x, yTop, z1,
                                    -1.0f, 0.0f, 0.0f, albedos[cell], roughness[cell], flags[cell]);
                        }
                        case 2 -> {
                            float z = z1;
                            mesh.quad(x0, yTop, z, x0, yBottom, z, x1, yBottom, z, x1, yTop, z,
                                    0.0f, 0.0f, 1.0f, albedos[cell], roughness[cell], flags[cell]);
                        }
                        default -> {
                            float z = z0;
                            mesh.quad(x1, yTop, z, x1, yBottom, z, x0, yBottom, z, x0, yTop, z,
                                    0.0f, 0.0f, -1.0f, albedos[cell], roughness[cell], flags[cell]);
                        }
                    }
                }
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
