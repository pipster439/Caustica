package dev.comfyfluffy.caustica.rt.terrain.lod;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class LodMesherTest {
    private static final int ALBEDO = 0x336699;

    @Test
    void flatTileMergesIntoOneTopRectangleWithoutOuterSkirts() {
        LodMesher.LodTileMesh mesh = LodMesher.build(
                new LodTileKey(0, 0), 8, summaries(64, 0), null, 0, 0, Integer.MAX_VALUE);

        assertFalse(mesh.isEmpty());
        assertEquals(2, mesh.triangleCount());
        assertEquals(mesh.triangleCount() * 3, mesh.indices().length);
        assertEquals(mesh.triangleCount() * 8, mesh.primWords().length);
        assertEquals(0, mesh.baseX());
        assertEquals(0, mesh.baseZ());
        assertEquals(0, mesh.baseY());
        assertEquals(2, countPrims(mesh, 0.0f, 1.0f));
        assertEquals(0, countPrims(mesh, 1.0f, 0.0f));
        assertEquals(0, countHorizontalPrims(mesh));
        assertEquals(0, countWaterPrims(mesh));
        assertEquals(0.0f, mesh.positions()[0], 1.0e-6f);
        assertEquals(64.0f, maxPosition(mesh, 0), 1.0e-6f);
        assertEquals(64.0f, maxPosition(mesh, 2), 1.0e-6f);
        assertEquals(64.0f, minPosition(mesh, 1), 1.0e-6f);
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
    void emissiveAndLavaColumnsCarryEmissionLaneAndRespectToggle() {
        LodChunkSummary[] tile = new LodChunkSummary[16];
        for (int localZ = 0; localZ < 4; localZ++) {
            for (int localX = 0; localX < 4; localX++) {
                LodChunkSummary.Builder builder = new LodChunkSummary.Builder(localX, localZ);
                for (int column = 0; column < LodChunkSummary.COLUMNS; column++) {
                    builder.setSurfaceYQ(column, LodChunkSummary.quantizeHeight(32.0f));
                    builder.setWaterYQ(column, LodChunkSummary.quantizeHeight(48.0f));
                    builder.setMaterial(column, 0xCC6600, 0.49f, 0.0f,
                            LodChunkSummary.FLAG_LAVA | LodChunkSummary.FLAG_EMISSIVE);
                    builder.setSeabedMaterial(column, 0x00FF8822, 1.0f);
                    builder.setEmission(column, 318.0f);
                }
                tile[localZ * 4 + localX] = builder.build();
            }
        }

        LodMesher.LodTileMesh lava = LodMesher.build(
                new LodTileKey(0, 0), 8, tile, null, 0, 0, Integer.MAX_VALUE, -64,
                LodMesher.BoundaryContext.NONE, new LodMesher.Options(true, false, false));
        assertFalse(lava.isEmpty());
        assertEquals(2, countHorizontalPrimsByWater(lava, false));
        assertEquals(0, countHorizontalPrimsByWater(lava, true));
        assertEquals(48.0f, maxPosition(lava, 1) - 64.0f, 1.0e-4f);
        int expectedEmissionQ = LodChunkSummary.quantizeEmission(318.0f);
        for (int prim = 0; prim < lava.primWords().length; prim += 8) {
            int flags = lava.primWords()[prim + 7];
            assertTrue((flags & LodChunkSummary.FLAG_LAVA) != 0);
            assertTrue((flags & LodChunkSummary.FLAG_EMISSIVE) != 0);
            assertEquals(expectedEmissionQ, (flags >>> 16) & 0xFFFF);
        }

        LodMesher.LodTileMesh disabled = LodMesher.build(
                new LodTileKey(0, 0), 8, tile, null, 0, 0, Integer.MAX_VALUE, -64,
                LodMesher.BoundaryContext.NONE, new LodMesher.Options(false, false, false));
        assertFalse(disabled.isEmpty());
        assertEquals(2, countHorizontalPrimsByWater(disabled, false));
        assertEquals(32.0f, maxPosition(disabled, 1) - 64.0f, 1.0e-4f);
        for (int prim = 0; prim < disabled.primWords().length; prim += 8) {
            int flags = disabled.primWords()[prim + 7];
            assertEquals(0, flags & LodChunkSummary.FLAG_LAVA);
            assertEquals(0, (flags >>> 16) & 0xFFFF);
            assertEquals(1.0f, Float.intBitsToFloat(disabled.primWords()[prim + 4]), 1.0e-6f);
            assertEquals(0x88 / 255.0f, Float.intBitsToFloat(disabled.primWords()[prim + 5]), 1.0e-6f);
            assertEquals(0x22 / 255.0f, Float.intBitsToFloat(disabled.primWords()[prim + 6]), 1.0e-6f);
        }
    }

    @Test
    void solidCliffWallsUseSideMaterialAndToggleRestoresTopMaterial() {
        int worldMinY = -64;
        int sideLinear = (LodChunkSummary.linearChannelFromSrgb8(132) << 16)
                | (LodChunkSummary.linearChannelFromSrgb8(99) << 8)
                | LodChunkSummary.linearChannelFromSrgb8(66);
        LodChunkSummary[] tile = summaries(64, 0);
        tile[0] = summaryWithSide(0, 0, 96, ALBEDO, sideLinear);

        LodMesher.LodTileMesh withSide = LodMesher.build(
                new LodTileKey(0, 0), 8, tile, null, 0, 0, Integer.MAX_VALUE, worldMinY,
                LodMesher.BoundaryContext.NONE, new LodMesher.Options(true, true, false));
        LodMesher.LodTileMesh withoutSide = LodMesher.build(
                new LodTileKey(0, 0), 8, tile, null, 0, 0, Integer.MAX_VALUE, worldMinY,
                LodMesher.BoundaryContext.NONE, new LodMesher.Options(true, false, false));

        assertEquals(verticalPrimCount(withSide), verticalPrimCount(withoutSide));
        assertTrue(verticalPrimCount(withSide) > 0);
        for (int prim = 0; prim < withSide.primWords().length; prim += 8) {
            float ny = Float.intBitsToFloat(withSide.primWords()[prim + 1]);
            int expected = Math.abs(ny) < 1.0e-5f ? sideLinear : ALBEDO;
            assertPrimAlbedo(withSide, prim, expected);
            assertPrimAlbedo(withoutSide, prim, ALBEDO);
        }
    }

    @Test
    void slopeNormalsTiltMergedTopFacesAlongHeightGradient() {
        LodChunkSummary[] tile = rampSummaries();
        LodMesher.LodTileMesh sloped = LodMesher.build(
                new LodTileKey(0, 0), 8, tile, null, 0, 0, Integer.MAX_VALUE, 0,
                LodMesher.BoundaryContext.NONE, new LodMesher.Options(true, true, true));
        LodMesher.LodTileMesh flat = LodMesher.build(
                new LodTileKey(0, 0), 8, tile, null, 0, 0, Integer.MAX_VALUE, 0,
                LodMesher.BoundaryContext.NONE, new LodMesher.Options(true, true, false));

        assertEquals(flat.triangleCount(), sloped.triangleCount());
        int topPrims = 0;
        for (int prim = 0; prim < sloped.primWords().length; prim += 8) {
            float ny = Float.intBitsToFloat(sloped.primWords()[prim + 1]);
            if (ny > 0.5f) {
                topPrims++;
                assertEquals(-0.4472136f, Float.intBitsToFloat(sloped.primWords()[prim]), 1.0e-3f);
                assertEquals(0.8944272f, ny, 1.0e-3f);
                assertEquals(0.0f, Float.intBitsToFloat(sloped.primWords()[prim + 2]), 1.0e-3f);
            }
            float flatNy = Float.intBitsToFloat(flat.primWords()[prim + 1]);
            if (flatNy > 0.5f) {
                assertEquals(0.0f, Float.intBitsToFloat(flat.primWords()[prim]), 1.0e-6f);
                assertEquals(1.0f, flatNy, 1.0e-6f);
                assertEquals(0.0f, Float.intBitsToFloat(flat.primWords()[prim + 2]), 1.0e-6f);
            }
        }
        assertTrue(topPrims > 0);
    }

    @Test
    void outerAndNearOwnedBoundariesEmitNoFullDepthSkirts() {
        int worldMinY = -64;
        LodMesher.LodTileMesh high = LodMesher.build(
                new LodTileKey(0, 0), 8, summaries(96, 0),
                LodTileLayout.nearSquare(0, 0, 1), 0, 0, Integer.MAX_VALUE, worldMinY);
        LodMesher.LodTileMesh low = LodMesher.build(
                new LodTileKey(1, 0), 8, summaries(24, 0),
                null, 0, 0, Integer.MAX_VALUE, worldMinY);

        assertEquals(worldMinY, high.baseY());
        assertEquals(worldMinY, low.baseY());
        assertFalse(hasVertexAt(high, 64.0f, worldMinY),
                "outer tile edge must not emit a full-depth skirt to worldMinY");
        assertFalse(hasVertexAt(high, 32.0f, worldMinY, 32.0f),
                "near-owned boundary must not emit a full-depth skirt that occludes near terrain");
        assertFalse(hasVertexAt(high, 32.0f, worldMinY, 48.0f));
        assertFalse(hasVertexAt(low, 64.0f, worldMinY),
                "outer tile edge must not emit a full-depth skirt to worldMinY");
        assertFalse(hasVertexInsetAtX(high, 64.0f));
        assertFalse(hasVertexInsetAtX(high, 32.0f));
        assertFalse(hasVertexInsetAtX(low, 64.0f));
        assertEquals(96.0f, minWorldY(high), 1.0e-5f);
        assertEquals(24.0f, minWorldY(low), 1.0e-5f);
    }

    @Test
    void adjacentTilesEmitExactlyOneSharedCliffWithoutBaseSkirt() {
        int worldMinY = -64;
        LodChunkSummary[] aSummaries = summaries(64, 0);
        LodChunkSummary[] bSummaries = summaries(96, 0);
        LodMesher.LodTileMesh a = LodMesher.build(
                new LodTileKey(0, 0), 8, aSummaries, null,
                0, 0, Integer.MAX_VALUE, worldMinY,
                new LodMesher.BoundaryContext(halo(64, 96, 64, 64, 64), 8, 8, 8, 8));
        LodMesher.LodTileMesh b = LodMesher.build(
                new LodTileKey(1, 0), 8, bSummaries, null,
                0, 0, Integer.MAX_VALUE, worldMinY,
                new LodMesher.BoundaryContext(halo(96, 96, 64, 96, 96), 8, 8, 8, 8));

        assertFalse(hasVertexAtPlaneXBelowY(a, 64.0f, 64.0f),
                "the lower tile must not emit an opposing shared-edge wall");
        assertTrue(hasVertexAt(a, 64.0f, worldMinY) == false,
                "shared tile edge is not an outer boundary and must not skirt to worldMinY");
        assertTrue(hasVertexAt(b, 64.0f, worldMinY) == false,
                "the taller tile cliff must stop at the lower neighbour height");
        assertEquals(2, a.triangleCount(), "equal-height boundaries need no vertical faces");
        assertEquals(64.0f, minWorldYAtPlaneX(b, 64.0f), 1.0e-4f,
                "the taller tile emits the single cliff from the neighbour height");
        assertTrue(countPrims(b, -1.0f, 0.0f) > 0,
                "the taller tile emits the shared cliff facing the lower tile");

        LodMesher.LodTileMesh equalA = LodMesher.build(
                new LodTileKey(0, 0), 8, summaries(64, 0), null,
                0, 0, Integer.MAX_VALUE, worldMinY,
                new LodMesher.BoundaryContext(halo(64, 64, 64, 64, 64), 8, 8, 8, 8));
        LodMesher.LodTileMesh equalB = LodMesher.build(
                new LodTileKey(1, 0), 8, summaries(64, 0), null,
                0, 0, Integer.MAX_VALUE, worldMinY,
                new LodMesher.BoundaryContext(halo(64, 64, 64, 64, 64), 8, 8, 8, 8));
        assertFalse(hasVertexAtPlaneXBelowY(equalA, 64.0f, 64.0f));
        assertFalse(hasVertexAtPlaneXBelowY(equalB, 64.0f, 64.0f));
        assertEquals(2, equalA.triangleCount());
        assertEquals(2, equalB.triangleCount());
    }

    @Test
    void differingStrideSharedCliffFollowsNeighbourSegments() {
        int worldMinY = -64;
        LodMesher.LodTileMesh mesh = LodMesher.build(
                new LodTileKey(0, 0), 8, summaries(64, 0), null,
                0, 0, Integer.MAX_VALUE, worldMinY,
                new LodMesher.BoundaryContext(halo(64, 32, 64, 64, 64), 2, 8, 8, 8));

        assertFalse(hasVertexAt(mesh, 64.0f, worldMinY),
                "neighbour-height cliff must not extend to worldMinY");
        assertEquals(32.0f, minWorldYAtPlaneX(mesh, 64.0f), 1.0e-4f);
        assertEquals(64, countPrims(mesh, 1.0f, 0.0f));
    }

    @Test
    void finerOwnStrideSeamFollowsCoarserNeighbourHeight() {
        int worldMinY = -64;
        LodMesher.LodTileMesh mesh = LodMesher.build(
                new LodTileKey(0, 0), 2, summaries(64, 0), null,
                0, 0, Integer.MAX_VALUE, worldMinY,
                new LodMesher.BoundaryContext(halo(64, 32, 64, 64, 64), 8, 8, 8, 8));

        assertFalse(hasVertexAt(mesh, 64.0f, worldMinY));
        assertEquals(32.0f, minWorldYAtPlaneX(mesh, 64.0f), 1.0e-4f);
        assertEquals(64, countPrims(mesh, 1.0f, 0.0f));
    }

    @Test
    void floorlessNeighbourWaterLeavesSeabedEdgeOpenWithoutFullDepthWall() {
        int worldMinY = -64;
        LodChunkSummary[] tile = waterSummaries(32, 48);
        LodChunkSummary[] floorless = new LodChunkSummary[16];
        for (int localZ = 0; localZ < 4; localZ++) {
            for (int localX = 0; localX < 4; localX++) {
                LodChunkSummary.Builder builder = new LodChunkSummary.Builder(localX, localZ);
                for (int column = 0; column < LodChunkSummary.COLUMNS; column++) {
                    builder.setWaterYQ(column, LodChunkSummary.quantizeHeight(48.0f));
                    builder.setMaterial(column, 0x3366CC, 0.6f, 0.0f, LodChunkSummary.FLAG_WATER);
                }
                floorless[localZ * 4 + localX] = builder.build();
            }
        }
        tile[1] = floorless[1];
        LodMesher.LodTileMesh interior = LodMesher.build(
                new LodTileKey(0, 0), 8, tile, null, 0, 0, Integer.MAX_VALUE, worldMinY);
        assertFalse(hasVertexAt(interior, 16.0f, worldMinY),
                "floorless water neighbour must not create a full-depth seabed wall");
        assertTrue(minWorldY(interior) >= 32.0f - 1.0e-4f);

        LodChunkSummary[] halo = new LodChunkSummary[36];
        for (int hz = 0; hz < 6; hz++) {
            for (int hx = 0; hx < 6; hx++) {
                int lx = hx - 1;
                int lz = hz - 1;
                if (lx >= 0 && lx < 4 && lz >= 0 && lz < 4) {
                    halo[hz * 6 + hx] = tile[lz * 4 + lx];
                } else if (lx == 4 && lz >= 0 && lz < 4) {
                    halo[hz * 6 + hx] = floorless[lz * 4];
                }
            }
        }
        LodMesher.LodTileMesh boundary = LodMesher.build(
                new LodTileKey(0, 0), 8, waterSummaries(32, 48), null,
                0, 0, Integer.MAX_VALUE, worldMinY,
                new LodMesher.BoundaryContext(halo, 8, 8, 8, 8));
        assertFalse(hasVertexAt(boundary, 64.0f, worldMinY),
                "floorless neighbour water across a tile seam must not create a full-depth wall");
        assertTrue(minWorldY(boundary) >= 32.0f - 1.0e-4f);
    }

    @Test
    void waterAboveFloorEmitsWaterSurfaceAndSolidSeabed() {
        int worldMinY = -64;
        LodChunkSummary[] tile = waterSummaries(32, 48);
        LodMesher.LodTileMesh mesh = LodMesher.build(
                new LodTileKey(0, 0), 8, tile, null, 0, 0, Integer.MAX_VALUE, worldMinY);

        assertFalse(mesh.isEmpty());
        assertEquals(2, countHorizontalPrimsByWater(mesh, true),
                "merged water surface at the water height");
        assertEquals(2, countHorizontalPrimsByWater(mesh, false),
                "merged solid seabed at the floor height");
        assertTrue(mesh.solidTriangleCount() > 0);
        assertTrue(mesh.triangleCount() - mesh.solidTriangleCount() > 0);
        assertTrue(hasVertexAt(mesh, 0.0f, 48.0f));
        assertTrue(hasVertexAt(mesh, 0.0f, 32.0f));
        assertEquals(48.0f - worldMinY, maxPosition(mesh, 1), 1.0e-5f);
        assertEquals(32.0f - worldMinY, minPosition(mesh, 1), 1.0e-5f);

        int solidHorizontalPrims = 0;
        for (int prim = 0; prim < mesh.primWords().length; prim += 8) {
            float ny = Float.intBitsToFloat(mesh.primWords()[prim + 1]);
            int flags = mesh.primWords()[prim + 7] & LodChunkSummary.FLAG_WATER;
            if (Math.abs(ny - 1.0f) < 1.0e-5f && flags == 0) {
                solidHorizontalPrims++;
                assertEquals(0xFF / 255.0f, Float.intBitsToFloat(mesh.primWords()[prim + 4]), 1.0e-5f);
                assertEquals(0x88 / 255.0f, Float.intBitsToFloat(mesh.primWords()[prim + 5]), 1.0e-5f);
                assertEquals(0x22 / 255.0f, Float.intBitsToFloat(mesh.primWords()[prim + 6]), 1.0e-5f);
                assertEquals(1.0f, Float.intBitsToFloat(mesh.primWords()[prim + 3]), 1.0e-5f);
            }
        }
        assertTrue(solidHorizontalPrims > 0);
    }

    @Test
    void missingSummaryLeavesOpenEdgeWithoutFullDepthSkirt() {
        int worldMinY = -64;
        LodChunkSummary[] tileSummaries = summaries(96, 0);
        tileSummaries[0] = null;

        LodMesher.LodTileMesh mesh = LodMesher.build(
                new LodTileKey(0, 0), 8, tileSummaries, null, worldMinY);

        assertFalse(mesh.isEmpty());
        assertEquals(worldMinY, mesh.baseY());
        assertFalse(hasVertexAt(mesh, 16.0f, worldMinY, 16.0f),
                "missing-summary boundary must not skirt to worldMinY");
        assertFalse(hasVertexInsetAtX(mesh, 16.0f));
        assertEquals(96.0f, minWorldY(mesh), 1.0e-5f);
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
        assertEquals(2, nearOnly.triangleCount());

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

    private static LodChunkSummary[] rampSummaries() {
        LodChunkSummary[] result = new LodChunkSummary[16];
        for (int localZ = 0; localZ < 4; localZ++) {
            for (int localX = 0; localX < 4; localX++) {
                LodChunkSummary.Builder builder = new LodChunkSummary.Builder(localX, localZ);
                for (int localColZ = 0; localColZ < 16; localColZ++) {
                    for (int localColX = 0; localColX < 16; localColX++) {
                        int worldX = localX * 16 + localColX;
                        float height = 64.0f + (worldX / 8) * 4.0f;
                        int column = LodChunkSummary.columnIndex(localColX, localColZ);
                        builder.setSurfaceYQ(column, LodChunkSummary.quantizeHeight(height));
                        builder.setMaterial(column, ALBEDO, 0.6f, 0.0f, 0);
                    }
                }
                result[localZ * 4 + localX] = builder.build();
            }
        }
        return result;
    }

    private static LodChunkSummary summaryWithSide(int chunkX, int chunkZ, int blockY,
                                                   int topAlbedo, int sideAlbedo) {
        LodChunkSummary.Builder builder = new LodChunkSummary.Builder(chunkX, chunkZ);
        for (int column = 0; column < LodChunkSummary.COLUMNS; column++) {
            builder.setSurfaceYQ(column, LodChunkSummary.quantizeHeight(blockY));
            builder.setMaterial(column, topAlbedo, 0.6f, 0.0f, 0);
            builder.setSideMaterial(column, sideAlbedo);
        }
        return builder.build();
    }

    private static int verticalPrimCount(LodMesher.LodTileMesh mesh) {
        int count = 0;
        for (int prim = 0; prim < mesh.primWords().length; prim += 8) {
            float ny = Float.intBitsToFloat(mesh.primWords()[prim + 1]);
            if (Math.abs(ny) < 1.0e-5f) {
                count++;
            }
        }
        return count;
    }

    private static void assertPrimAlbedo(LodMesher.LodTileMesh mesh, int prim, int expectedRgb) {
        assertEquals(((expectedRgb >>> 16) & 0xFF) / 255.0f,
                Float.intBitsToFloat(mesh.primWords()[prim + 4]), 1.0e-6f);
        assertEquals(((expectedRgb >>> 8) & 0xFF) / 255.0f,
                Float.intBitsToFloat(mesh.primWords()[prim + 5]), 1.0e-6f);
        assertEquals((expectedRgb & 0xFF) / 255.0f,
                Float.intBitsToFloat(mesh.primWords()[prim + 6]), 1.0e-6f);
    }

    private static LodChunkSummary[] waterSummaries(int surfaceY, int waterY) {
        LodChunkSummary[] result = new LodChunkSummary[16];
        for (int localZ = 0; localZ < 4; localZ++) {
            for (int localX = 0; localX < 4; localX++) {
                LodChunkSummary.Builder builder = new LodChunkSummary.Builder(localX, localZ);
                for (int column = 0; column < LodChunkSummary.COLUMNS; column++) {
                    builder.setSurfaceYQ(column, LodChunkSummary.quantizeHeight(surfaceY));
                    builder.setWaterYQ(column, LodChunkSummary.quantizeHeight(waterY));
                    builder.setMaterial(column, 0x3366CC, 0.6f, 0.0f, LodChunkSummary.FLAG_WATER);
                    builder.setSeabedMaterial(column, 0x00FF8822, 1.0f);
                }
                result[localZ * 4 + localX] = builder.build();
            }
        }
        return result;
    }

    private static LodChunkSummary[] halo(int centerY, int posXY, int negXY,
                                          int posZY, int negZY) {
        LodChunkSummary[] halo = new LodChunkSummary[36];
        for (int hz = 0; hz < 6; hz++) {
            for (int hx = 0; hx < 6; hx++) {
                int lx = hx - 1;
                int lz = hz - 1;
                int height = centerY;
                if (lx == 4) {
                    height = posXY;
                } else if (lx == -1) {
                    height = negXY;
                }
                if (lz == 4) {
                    height = posZY;
                } else if (lz == -1) {
                    height = negZY;
                }
                if ((lx == -1 || lx == 4) && (lz == -1 || lz == 4)) {
                    height = centerY;
                }
                halo[hz * 6 + hx] = summary(lx, lz, height, 0);
            }
        }
        return halo;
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

    private static int countHorizontalPrimsByWater(LodMesher.LodTileMesh mesh, boolean water) {
        int count = 0;
        for (int prim = 0; prim < mesh.primWords().length; prim += 8) {
            float ny = Float.intBitsToFloat(mesh.primWords()[prim + 1]);
            boolean isWater = (mesh.primWords()[prim + 7] & LodChunkSummary.FLAG_WATER) != 0;
            if (Math.abs(ny - 1.0f) < 1.0e-5f && isWater == water) {
                count++;
            }
        }
        return count;
    }

    private static boolean hasVertexAtPlaneXBelowY(LodMesher.LodTileMesh mesh, float worldX,
                                                   float belowWorldY) {
        for (int vertex = 0; vertex < mesh.positions().length; vertex += 3) {
            float x = mesh.baseX() + mesh.positions()[vertex];
            float y = mesh.baseY() + mesh.positions()[vertex + 1];
            if (Math.abs(x - worldX) < 1.0e-5f && y < belowWorldY - 1.0e-5f) {
                return true;
            }
        }
        return false;
    }

    private static float minWorldYAtPlaneX(LodMesher.LodTileMesh mesh, float worldX) {
        float min = Float.POSITIVE_INFINITY;
        for (int vertex = 0; vertex < mesh.positions().length; vertex += 3) {
            float x = mesh.baseX() + mesh.positions()[vertex];
            float y = mesh.baseY() + mesh.positions()[vertex + 1];
            if (Math.abs(x - worldX) < 1.0e-5f) {
                min = Math.min(min, y);
            }
        }
        return min;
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
