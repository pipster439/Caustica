package dev.comfyfluffy.caustica.rt.terrain.lod;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class LodMesherTest {
    private static final int ALBEDO = 0x336699;

    @Test
    void flatTileMergesIntoOneTopRectangleAndEmitsEdgeSkirts() {
        LodMesher.LodTileMesh mesh = LodMesher.build(
                new LodTileKey(0, 0), 8, summaries(64, 0), null, 0, 0, Integer.MAX_VALUE);

        assertFalse(mesh.isEmpty());
        assertEquals(66, mesh.triangleCount());
        assertEquals(mesh.triangleCount() * 3, mesh.indices().length);
        assertEquals(mesh.triangleCount() * 8, mesh.primWords().length);
        assertEquals(0, mesh.baseX());
        assertEquals(0, mesh.baseZ());
        assertEquals(0, mesh.baseY());
        assertEquals(2, countPrims(mesh, 0.0f, 1.0f));
        assertEquals(16, countPrims(mesh, 1.0f, 0.0f));
        assertEquals(64, countHorizontalPrims(mesh));
        assertEquals(0, countWaterPrims(mesh));
        assertEquals(0.0f, mesh.positions()[0], 1.0e-6f);
        assertEquals(64.0f, maxPosition(mesh, 0), 1.0e-6f);
        assertEquals(64.0f, maxPosition(mesh, 2), 1.0e-6f);
        assertEquals(0.0f, minPosition(mesh, 1), 1.0e-6f);
        assertEquals(64.0f, maxPosition(mesh, 1), 1.0e-6f);
    }

    @Test
    void waterFlagsAndMaterialsSurvivePacking() {
        LodChunkSummary[] summaries = summaries(64, LodChunkSummary.FLAG_WATER);
        LodMesher.LodTileMesh mesh = LodMesher.build(
                new LodTileKey(0, 0), 8, summaries, null, 0, 0, Integer.MAX_VALUE);

        assertTrue(mesh.triangleCount() > 0);
        for (int prim = 0; prim < mesh.primWords().length; prim += 8) {
            assertEquals(LodChunkSummary.FLAG_WATER, mesh.primWords()[prim + 7] & 0xFF);
            assertEquals(0.6f, Float.intBitsToFloat(mesh.primWords()[prim + 3]), 1.0e-6f);
            assertEquals(0x33 / 255.0f, Float.intBitsToFloat(mesh.primWords()[prim + 4]), 1.0e-6f);
            assertEquals(0x66 / 255.0f, Float.intBitsToFloat(mesh.primWords()[prim + 5]), 1.0e-6f);
            assertEquals(0x99 / 255.0f, Float.intBitsToFloat(mesh.primWords()[prim + 6]), 1.0e-6f);
        }
        assertEquals(mesh.triangleCount(), countWaterPrims(mesh));
    }

    @Test
    void metalnessOccupiesTheHighByteOfThePackedFlagsWord() {
        LodMesher.LodTileMesh mesh = LodMesher.build(
                new LodTileKey(0, 0), 8, summaries(64, LodChunkSummary.FLAG_WATER, 0.5f),
                null, 0, 0, Integer.MAX_VALUE);

        assertFalse(mesh.isEmpty());
        for (int prim = 0; prim < mesh.primWords().length; prim += 8) {
            int flags = mesh.primWords()[prim + 7];
            assertEquals(LodChunkSummary.FLAG_WATER, flags & 0xFF);
            assertEquals(128, (flags >>> 8) & 0xFF);
        }
    }

    @Test
    void tileAndNearOwnedBoundarySkirtsReachWorldMinimumWithoutInset() {
        int worldMinY = -64;
        LodMesher.LodTileMesh high = LodMesher.build(
                new LodTileKey(0, 0), 8, summaries(96, 0),
                LodTileLayout.nearSquare(0, 0, 1), 0, 0, Integer.MAX_VALUE, worldMinY);
        LodMesher.LodTileMesh low = LodMesher.build(
                new LodTileKey(1, 0), 8, summaries(24, 0),
                null, 0, 0, Integer.MAX_VALUE, worldMinY);

        assertEquals(worldMinY, high.baseY());
        assertEquals(worldMinY, low.baseY());
        assertTrue(hasVertexAt(high, 64.0f, worldMinY),
                "tile-edge skirt must reach worldMinY at the exact shared tile plane");
        assertTrue(hasVertexAt(high, 32.0f, worldMinY),
                "near-owned boundary skirt must reach worldMinY at the exact ownership plane");
        assertTrue(hasVertexAt(low, 64.0f, worldMinY),
                "adjacent tile skirt must reach worldMinY at the exact shared tile plane");
        assertFalse(hasVertexInsetAtX(high, 64.0f));
        assertFalse(hasVertexInsetAtX(high, 32.0f));
        assertFalse(hasVertexInsetAtX(low, 64.0f));
        assertEquals(worldMinY, minWorldY(high), 1.0e-5f);
        assertEquals(worldMinY, minWorldY(low), 1.0e-5f);
    }

    @Test
    void missingSummaryBoundarySkirtReachesWorldMinimumWithoutInset() {
        int worldMinY = -64;
        LodChunkSummary[] tileSummaries = summaries(96, 0);
        tileSummaries[0] = null;

        LodMesher.LodTileMesh mesh = LodMesher.build(
                new LodTileKey(0, 0), 8, tileSummaries, null, worldMinY);

        assertFalse(mesh.isEmpty());
        assertEquals(worldMinY, mesh.baseY());
        assertTrue(hasVertexAt(mesh, 16.0f, worldMinY, 16.0f),
                "missing-summary boundary skirt must reach worldMinY at the exact cell plane");
        assertFalse(hasVertexInsetAtX(mesh, 16.0f));
        assertEquals(worldMinY, minWorldY(mesh), 1.0e-5f);
    }

    @Test
    void nearOwnedCellsAreExcludedWithoutEmittingOverlappingGeometry() {
        LodMesher.LodTileMesh mesh = LodMesher.build(
                new LodTileKey(0, 0), 8, summaries(64, 0),
                LodTileLayout.nearSquare(0, 0, 1), 0, 0, Integer.MAX_VALUE);

        assertFalse(mesh.isEmpty());
        for (int vertex = 0; vertex < mesh.positions().length; vertex += 3) {
            float x = mesh.positions()[vertex];
            float z = mesh.positions()[vertex + 2];
            boolean insideNearSquare = x >= -16.0f && x <= 31.0f
                    && z >= -16.0f && z <= 31.0f;
            assertFalse(insideNearSquare, "vertex " + x + "," + z + " overlaps near terrain");
        }

        LodMesher.LodTileMesh fullyOwned = LodMesher.build(
                new LodTileKey(0, 0), 8, summaries(64, 0),
                (chunkX, chunkZ) -> true, 0, 0, Integer.MAX_VALUE);
        assertTrue(fullyOwned.isEmpty());
    }

    @Test
    void distanceClippingAndCliffsProduceBoundedFaces() {
        LodMesher.LodTileMesh clipped = LodMesher.build(
                new LodTileKey(0, 0), 8, summaries(64, 0), null, 0, 0, -1);
        assertTrue(clipped.isEmpty());

        LodMesher.LodTileMesh nearOnly = LodMesher.build(
                new LodTileKey(0, 0), 8, summaries(64, 0), null, 0, 0, 0);
        assertFalse(nearOnly.isEmpty());
        assertEquals(18, nearOnly.triangleCount());

        LodChunkSummary[] cliffSummaries = summaries(64, 0);
        cliffSummaries[0] = summary(0, 0, 32, 0);
        LodMesher.LodTileMesh cliff = LodMesher.build(
                new LodTileKey(0, 0), 8, cliffSummaries, null, 0, 0, Integer.MAX_VALUE);
        assertTrue(cliff.triangleCount() > 10);
        assertTrue(countHorizontalPrims(cliff) > 0);
        for (int vertex = 0; vertex < cliff.positions().length; vertex += 3) {
            float y = cliff.positions()[vertex + 1];
            assertTrue(y >= 0.0f);
            assertTrue(y <= 64.0f);
        }
    }

    private static LodChunkSummary[] summaries(int blockY, int flags) {
        return summaries(blockY, flags, 0.0f);
    }

    private static LodChunkSummary[] summaries(int blockY, int flags, float metalness) {
        LodChunkSummary[] result = new LodChunkSummary[16];
        for (int localZ = 0; localZ < 4; localZ++) {
            for (int localX = 0; localX < 4; localX++) {
                result[localZ * 4 + localX] = summary(localX, localZ, blockY, flags, metalness);
            }
        }
        return result;
    }

    private static LodChunkSummary summary(int chunkX, int chunkZ, int blockY, int flags) {
        return summary(chunkX, chunkZ, blockY, flags, 0.0f);
    }

    private static LodChunkSummary summary(int chunkX, int chunkZ, int blockY, int flags,
                                           float metalness) {
        LodChunkSummary.Builder builder = new LodChunkSummary.Builder(chunkX, chunkZ);
        for (int column = 0; column < LodChunkSummary.COLUMNS; column++) {
            builder.setSurfaceYQ(column, LodChunkSummary.quantizeHeight(blockY));
            builder.setMaterial(column, ALBEDO, 0.6f, metalness, flags);
        }
        return builder.build();
    }

    private static int countPrims(LodMesher.LodTileMesh mesh, float x, float y) {
        int count = 0;
        for (int prim = 0; prim < mesh.primWords().length; prim += 8) {
            float nx = Float.intBitsToFloat(mesh.primWords()[prim]);
            float ny = Float.intBitsToFloat(mesh.primWords()[prim + 1]);
            if (Math.abs(nx - x) < 1.0e-5f && Math.abs(ny - y) < 1.0e-5f) {
                count++;
            }
        }
        return count;
    }

    private static int countHorizontalPrims(LodMesher.LodTileMesh mesh) {
        int count = 0;
        for (int prim = 0; prim < mesh.primWords().length; prim += 8) {
            float ny = Float.intBitsToFloat(mesh.primWords()[prim + 1]);
            if (Math.abs(ny) < 1.0e-5f) {
                count++;
            }
        }
        return count;
    }

    private static int countWaterPrims(LodMesher.LodTileMesh mesh) {
        int count = 0;
        for (int prim = 0; prim < mesh.primWords().length; prim += 8) {
            if ((mesh.primWords()[prim + 7] & LodChunkSummary.FLAG_WATER) != 0) {
                count++;
            }
        }
        return count;
    }

    private static float maxPosition(LodMesher.LodTileMesh mesh, int component) {
        float max = Float.NEGATIVE_INFINITY;
        for (int vertex = component; vertex < mesh.positions().length; vertex += 3) {
            max = Math.max(max, mesh.positions()[vertex]);
        }
        return max;
    }

    private static float minPosition(LodMesher.LodTileMesh mesh, int component) {
        float min = Float.POSITIVE_INFINITY;
        for (int vertex = component; vertex < mesh.positions().length; vertex += 3) {
            min = Math.min(min, mesh.positions()[vertex]);
        }
        return min;
    }

    private static float minWorldY(LodMesher.LodTileMesh mesh) {
        float min = Float.POSITIVE_INFINITY;
        for (int vertex = 1; vertex < mesh.positions().length; vertex += 3) {
            min = Math.min(min, mesh.baseY() + mesh.positions()[vertex]);
        }
        return min;
    }

    private static boolean hasVertexAt(LodMesher.LodTileMesh mesh, float worldX, float worldY) {
        for (int vertex = 0; vertex < mesh.positions().length; vertex += 3) {
            float x = mesh.baseX() + mesh.positions()[vertex];
            float y = mesh.baseY() + mesh.positions()[vertex + 1];
            if (Math.abs(x - worldX) < 1.0e-5f && Math.abs(y - worldY) < 1.0e-5f) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasVertexAt(LodMesher.LodTileMesh mesh, float worldX, float worldY,
                                       float worldZ) {
        for (int vertex = 0; vertex < mesh.positions().length; vertex += 3) {
            float x = mesh.baseX() + mesh.positions()[vertex];
            float y = mesh.baseY() + mesh.positions()[vertex + 1];
            float z = mesh.baseZ() + mesh.positions()[vertex + 2];
            if (Math.abs(x - worldX) < 1.0e-5f && Math.abs(y - worldY) < 1.0e-5f
                    && Math.abs(z - worldZ) < 1.0e-5f) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasVertexInsetAtX(LodMesher.LodTileMesh mesh, float plane) {
        for (int vertex = 0; vertex < mesh.positions().length; vertex += 3) {
            float x = mesh.baseX() + mesh.positions()[vertex];
            if (x > plane - 0.05f && x < plane - 1.0e-5f
                    || x < plane + 0.05f && x > plane + 1.0e-5f) {
                return true;
            }
        }
        return false;
    }
}
