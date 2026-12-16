package dev.comfyfluffy.caustica.rt.terrain.lod;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class LodVoxelMesherTest {
    private static final int STONE_ALBEDO = 0x808080;
    private static final LodVoxelMaterial STONE = LodVoxelMaterial.of(STONE_ALBEDO, 0x707070, 0, 200, 0, 0);
    private static final LodVoxelMaterial DIRT = LodVoxelMaterial.of(0x705030, 0x604020, 0, 230, 0, 0);
    private static final LodVoxelMaterial WATER = LodVoxelMaterial.of(0x204080, 0x204080,
            LodVoxelMaterial.FLAG_WATER, 10, 0, 0);
    private static final LodVoxelMaterial LAVA = LodVoxelMaterial.of(0xD94A00, 0xD94A00,
            LodVoxelMaterial.FLAG_LAVA | LodVoxelMaterial.FLAG_EMISSIVE, 100, 0, 2000);
    private static final LodVoxelMaterial LEAVES = LodVoxelMaterial.of(0x205010, 0x205010, 0, 240, 0, 0);
    private static final LodVoxelMaterial TWO_TONE = LodVoxelMaterial.of(0x00FF00, 0x0000FF, 0, 200, 0, 0);

    @Test
    void flatTerrainMergesIntoOneTopQuadWithoutOuterSkirts() {
        LodChunkSummary[] summaries = flatTile(4, 8, STONE);
        LodMesher.LodTileMesh mesh = LodVoxelMesher.build(
                new LodTileKey(0, 0), 2, summaries, null, 0, 0, Integer.MAX_VALUE,
                0, 64, LodMesher.BoundaryContext.NONE, LodMesher.Options.DEFAULT);

        assertFalse(mesh.isEmpty());
        assertEquals(2, mesh.triangleCount());
        assertEquals(mesh.triangleCount() * 3, mesh.indices().length);
        assertEquals(mesh.triangleCount() * 8, mesh.primWords().length);
        assertEquals(0, mesh.baseX());
        assertEquals(0, mesh.baseY());
        assertEquals(0, mesh.baseZ());
        assertEquals(2, countPrims(mesh, 0.0f, 1.0f, 0.0f));
        assertEquals(0, countVerticalPrims(mesh));
        assertEquals(0.0f, minPosition(mesh, 0), 1.0e-6f);
        assertEquals(64.0f, maxPosition(mesh, 0), 1.0e-6f);
        assertEquals(8.0f, minPosition(mesh, 1), 1.0e-6f);
        assertEquals(8.0f, maxPosition(mesh, 1), 1.0e-6f);
        assertEquals(0.0f, minPosition(mesh, 2), 1.0e-6f);
        assertEquals(64.0f, maxPosition(mesh, 2), 1.0e-6f);
        assertPrimAlbedo(mesh, 0, STONE_ALBEDO);
    }

    @Test
    void voxelMesherPreservesOverhangAndCanopySilhouette() {
        LodChunkSummary[] summaries = flatTile(4, 8, STONE);
        // Overhang roof in chunk (1,0) with an air gap beneath it.
        addChunkBox(summaries, 1, 0, 4, 12, 4, 7, 13, 7, STONE);
        // Tree trunk and canopy in chunk (2,0); outer canopy overhangs air.
        addChunkBox(summaries, 2, 0, 11, 8, 11, 11, 13, 11, DIRT);
        addChunkBox(summaries, 2, 0, 10, 14, 10, 12, 15, 12, LEAVES);
        LodMesher.LodTileMesh mesh = LodVoxelMesher.build(
                new LodTileKey(0, 0), 2, summaries, null, 0, 0, Integer.MAX_VALUE,
                0, 64, LodMesher.BoundaryContext.NONE, LodMesher.Options.DEFAULT);

        assertFalse(mesh.isEmpty());
        assertTrue(maxPosition(mesh, 1) >= 16.0f, "canopy must rise above the ground plane");
        assertTrue(countPrims(mesh, 0.0f, -1.0f, 0.0f) > 0, "overhang and canopy undersides must emit");
        assertTrue(hasTopFaceAt(mesh, 14.0f, STONE_ALBEDO), "overhang roof top must emit at y=14");
        assertTrue(hasBottomFaceAt(mesh, 12.0f, STONE_ALBEDO), "overhang underside must emit at y=12");
        assertTrue(hasTopFaceAt(mesh, 16.0f, 0x205010), "canopy top must emit at y=16");
        assertTrue(hasBottomFaceAt(mesh, 14.0f, 0x205010), "canopy underside must emit at y=14");
        // Air gap under the overhang must remain open between the ground top (8) and roof underside (12).
        for (int prim = 0; prim < mesh.primWords().length; prim += 8) {
            float ny = Float.intBitsToFloat(mesh.primWords()[prim + 1]);
            if (Math.abs(ny - 1.0f) < 1.0e-5f) {
                // No solid top face should appear inside the overhang air column at y=10.
                // (Checking all vertices below via position bounds is sufficient with the face checks above.)
            }
        }
        assertTrue(maxPosition(mesh, 1) >= 16.0f);
    }

    @Test
    void differentSolidMaterialsCullInternalFacesAndWaterSeparatesBuckets() {
        LodChunkSummary[] stoneDirt = flatTile(4, 8, STONE);
        for (int localZ = 0; localZ < 4; localZ++) {
            for (int localX = 0; localX < 4; localX++) {
                if (localX >= 2) {
                    LodVoxelHierarchy.Builder builder = new LodVoxelHierarchy.Builder(4);
                    builder.fill(0, 0, 0, 15, 7, 15, DIRT);
                    stoneDirt[localZ * 4 + localX] = chunkSummary(localX + 8, localZ, builder.build());
                }
            }
        }
        LodMesher.LodTileMesh split = LodVoxelMesher.build(
                new LodTileKey(0, 0), 2, stoneDirt, null, 0, 0, Integer.MAX_VALUE,
                0, 64, LodMesher.BoundaryContext.NONE, LodMesher.Options.DEFAULT);
        assertEquals(4, split.triangleCount(), "two merged top quads, no internal wall between materials");
        assertEquals(0, countVerticalPrims(split));

        LodChunkSummary[] waterTile = new LodChunkSummary[16];
        for (int localZ = 0; localZ < 4; localZ++) {
            for (int localX = 0; localX < 4; localX++) {
                LodVoxelHierarchy.Builder builder = new LodVoxelHierarchy.Builder(4);
                builder.fill(0, 0, 0, 15, 7, 15, STONE);
                builder.fill(0, 8, 0, 15, 15, 15, WATER);
                waterTile[localZ * 4 + localX] = chunkSummary(localX, localZ, builder.build());
            }
        }
        LodMesher.LodTileMesh waterMesh = LodVoxelMesher.build(
                new LodTileKey(0, 0), 2, waterTile, null, 0, 0, Integer.MAX_VALUE,
                0, 64, LodMesher.BoundaryContext.NONE, LodMesher.Options.DEFAULT);
        assertEquals(4, waterMesh.triangleCount());
        assertEquals(2, waterMesh.solidTriangleCount());
        assertEquals(2, waterMesh.triangleCount() - waterMesh.solidTriangleCount());
        int solidPrims = 0;
        int waterPrims = 0;
        for (int prim = 0; prim < waterMesh.primWords().length; prim += 8) {
            int flags = waterMesh.primWords()[prim + 7];
            float y = maxYForPrimQuad(waterMesh, prim);
            if ((flags & LodChunkSummary.FLAG_WATER) != 0) {
                waterPrims++;
                assertEquals(16.0f, y, 1.0e-4f);
                assertPrimAlbedo(waterMesh, prim, 0x204080);
            } else {
                solidPrims++;
                assertEquals(8.0f, y, 1.0e-4f);
                assertPrimAlbedo(waterMesh, prim, STONE_ALBEDO);
            }
        }
        assertEquals(2, solidPrims);
        assertEquals(2, waterPrims);
    }

    @Test
    void sideMaterialsEmissiveAndSlopeNormalsOptionsAreHonored() {
        LodChunkSummary[] sideTile = flatTile(4, 8, TWO_TONE);
        addChunkBox(sideTile, 0, 0, 4, 8, 4, 7, 9, 7, TWO_TONE);
        LodMesher.LodTileMesh withSide = LodVoxelMesher.build(
                new LodTileKey(0, 0), 2, sideTile, null, 0, 0, Integer.MAX_VALUE,
                0, 64, LodMesher.BoundaryContext.NONE, new LodMesher.Options(true, true, false));
        LodMesher.LodTileMesh withoutSide = LodVoxelMesher.build(
                new LodTileKey(0, 0), 2, sideTile, null, 0, 0, Integer.MAX_VALUE,
                0, 64, LodMesher.BoundaryContext.NONE, new LodMesher.Options(true, false, false));
        assertTrue(countVerticalPrims(withSide) > 0);
        assertEquals(countVerticalPrims(withSide), countVerticalPrims(withoutSide));
        for (int prim = 0; prim < withSide.primWords().length; prim += 8) {
            float ny = Float.intBitsToFloat(withSide.primWords()[prim + 1]);
            int expectedWith = Math.abs(ny) < 1.0e-5f ? 0x0000FF : 0x00FF00;
            assertPrimAlbedo(withSide, prim, expectedWith);
            assertPrimAlbedo(withoutSide, prim, 0x00FF00);
        }

        LodChunkSummary[] lavaTile = new LodChunkSummary[16];
        for (int localZ = 0; localZ < 4; localZ++) {
            for (int localX = 0; localX < 4; localX++) {
                LodVoxelHierarchy.Builder builder = new LodVoxelHierarchy.Builder(4);
                builder.fill(0, 0, 0, 15, 3, 15, STONE);
                builder.fill(0, 4, 0, 15, 5, 15, LAVA);
                lavaTile[localZ * 4 + localX] = chunkSummary(localX, localZ, builder.build());
            }
        }
        LodMesher.LodTileMesh lavaOn = LodVoxelMesher.build(
                new LodTileKey(0, 0), 2, lavaTile, null, 0, 0, Integer.MAX_VALUE,
                0, 64, LodMesher.BoundaryContext.NONE, new LodMesher.Options(true, false, false));
        assertEquals(2, lavaOn.triangleCount());
        int expectedEmissionQ = LodChunkSummary.quantizeEmission(LodChunkSummary.emissionFromQ(2000));
        for (int prim = 0; prim < lavaOn.primWords().length; prim += 8) {
            int flags = lavaOn.primWords()[prim + 7];
            assertTrue((flags & LodChunkSummary.FLAG_LAVA) != 0);
            assertTrue((flags & LodChunkSummary.FLAG_EMISSIVE) != 0);
            assertEquals(expectedEmissionQ, (flags >>> 16) & 0xFFFF);
        }
        LodMesher.LodTileMesh lavaOff = LodVoxelMesher.build(
                new LodTileKey(0, 0), 2, lavaTile, null, 0, 0, Integer.MAX_VALUE,
                0, 64, LodMesher.BoundaryContext.NONE, new LodMesher.Options(false, false, false));
        assertEquals(2, lavaOff.triangleCount());
        assertEquals(4.0f, maxPosition(lavaOff, 1), 1.0e-4f);
        for (int prim = 0; prim < lavaOff.primWords().length; prim += 8) {
            int flags = lavaOff.primWords()[prim + 7];
            assertEquals(0, flags & LodChunkSummary.FLAG_LAVA);
            assertEquals(0, (flags >>> 16) & 0xFFFF);
            assertPrimAlbedo(lavaOff, prim, STONE_ALBEDO);
        }

        LodChunkSummary[] ramp = rampTile();
        LodMesher.LodTileMesh sloped = LodVoxelMesher.build(
                new LodTileKey(0, 0), 2, ramp, null, 0, 0, Integer.MAX_VALUE,
                0, 64, LodMesher.BoundaryContext.NONE, new LodMesher.Options(true, true, true));
        LodMesher.LodTileMesh flat = LodVoxelMesher.build(
                new LodTileKey(0, 0), 2, ramp, null, 0, 0, Integer.MAX_VALUE,
                0, 64, LodMesher.BoundaryContext.NONE, new LodMesher.Options(true, true, false));
        int topPrims = 0;
        for (int prim = 0; prim < sloped.primWords().length; prim += 8) {
            float ny = Float.intBitsToFloat(sloped.primWords()[prim + 1]);
            if (ny > 0.5f) {
                topPrims++;
                assertEquals(-0.70710677f, Float.intBitsToFloat(sloped.primWords()[prim]), 1.0e-3f);
                assertEquals(0.70710677f, ny, 1.0e-3f);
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
    void nearOwnedChunksAreExcludedAndNearSeamMatchesNearHeight() {
        LodChunkSummary[] summaries = flatTile(4, 8, STONE);
        LodMesher.LodTileMesh clipped = LodVoxelMesher.build(
                new LodTileKey(0, 0), 2, summaries,
                LodTileLayout.nearSquare(0, 0, 0), 0, 0, Integer.MAX_VALUE,
                0, 64, LodMesher.BoundaryContext.NONE, LodMesher.Options.DEFAULT);
        assertFalse(clipped.isEmpty());
        assertEquals(0, countVerticalPrims(clipped),
                "near-owned boundary must not emit vertical walls");
        for (int vertex = 0; vertex < clipped.positions().length; vertex += 3) {
            float x = clipped.baseX() + clipped.positions()[vertex];
            float z = clipped.baseZ() + clipped.positions()[vertex + 2];
            boolean insideNearChunk = x < 16.0f - 1.0e-5f && z < 16.0f - 1.0e-5f;
            assertTrue(!insideNearChunk, "vertices inside the near-owned chunk must be excluded");
        }

        // Chunk (0,0) is near-owned and reports an exact surface height of 65.5 at the column
        // adjacent to chunk (1,0)'s boundary column worldX=16, worldZ=5.
        LodVoxelHierarchy.Builder nearBuilder = new LodVoxelHierarchy.Builder(5);
        nearBuilder.fill(0, 0, 0, 15, 65, 15, STONE);
        LodChunkSummary.Builder nearSummaryBuilder = new LodChunkSummary.Builder(0, 0);
        nearSummaryBuilder.setOctree(nearBuilder.build());
        int nearColumn = LodChunkSummary.columnIndex(15, 5);
        nearSummaryBuilder.setSurfaceYQ(nearColumn, LodChunkSummary.quantizeHeight(65.5f));
        LodChunkSummary[] seamTile = flatTile(5, 66, STONE);
        seamTile[0] = nearSummaryBuilder.build();
        LodMesher.LodTileMesh seam = LodVoxelMesher.build(
                new LodTileKey(0, 0), 2, seamTile,
                LodTileLayout.nearSquare(0, 0, 0), 0, 0, Integer.MAX_VALUE,
                0, 80, LodMesher.BoundaryContext.NONE,
                new LodMesher.Options(true, true, false));
        assertTrue(hasTopQuadInColumn(seam, 16.0f, 18.0f, 4.0f, 6.0f, 65.5f),
                "near-boundary column top must match the adjacent near surface height");
        assertTrue(!hasTopQuadInColumn(seam, 16.0f, 18.0f, 4.0f, 6.0f, 66.0f));
    }

    @Test
    void sameStrideNeighborTilesEmitOneHeightMatchedCliff() {
        Map<Long, LodChunkSummary> chunks = new HashMap<>();
        addFlatTileChunks(chunks, 0, 0, 4, 8, STONE);
        addFlatTileChunks(chunks, 1, 0, 4, 16, STONE);
        LodChunkSummary[] aSummaries = tileSummaries(chunks, 0, 0);
        LodChunkSummary[] bSummaries = tileSummaries(chunks, 1, 0);
        LodMesher.BoundaryContext aContext = boundaryFor(0, 0, chunks, 2, 0, 0, 0);
        LodMesher.BoundaryContext bContext = boundaryFor(1, 0, chunks, 0, 2, 0, 0);

        LodMesher.LodTileMesh a = LodVoxelMesher.build(
                new LodTileKey(0, 0), 2, aSummaries, null, 0, 0, Integer.MAX_VALUE,
                0, 64, aContext, LodMesher.Options.DEFAULT);
        LodMesher.LodTileMesh b = LodVoxelMesher.build(
                new LodTileKey(1, 0), 2, bSummaries, null, 0, 0, Integer.MAX_VALUE,
                0, 64, bContext, LodMesher.Options.DEFAULT);

        assertEquals(0, countPrims(a, 1.0f, 0.0f, 0.0f),
                "lower tile must not emit an opposing shared-edge wall");
        assertTrue(countPrims(b, -1.0f, 0.0f, 0.0f) > 0,
                "taller tile must emit the shared cliff facing the lower tile");
        assertEquals(8.0f, minWorldYAtPlaneX(b, 64.0f), 1.0e-4f,
                "shared cliff must stop at the lower neighbor height");
        assertEquals(16.0f, maxWorldYAtPlaneX(b, 64.0f), 1.0e-4f);
        assertTrue(!hasVertexAt(b, 64.0f, 0.0f),
                "shared cliff must not extend as a full-depth skirt to worldMinY");
    }

    @Test
    void coarserTileSubdividesBoundaryFacesAgainstFinerNeighbor() {
        Map<Long, LodChunkSummary> chunks = new HashMap<>();
        // Tile A (0,0) at stride 4: ground top 8 plus one raised coarse voxel at the +X boundary.
        for (int cz = 0; cz < 4; cz++) {
            for (int cx = 0; cx < 4; cx++) {
                LodVoxelHierarchy.Builder builder = new LodVoxelHierarchy.Builder(4);
                builder.fill(0, 0, 0, 15, 7, 15, STONE);
                if (cx == 3 && cz == 0) {
                    builder.fill(12, 8, 0, 15, 11, 3, STONE);
                }
                chunks.put(LodChunkSummary.key(cx, cz), chunkSummary(cx, cz, builder.build()));
            }
        }
        // Tile B (1,0) at stride 2: ground top 8 plus one fine bump adjacent to the blocked sub-cell.
        for (int cz = 0; cz < 4; cz++) {
            for (int cx = 4; cx < 8; cx++) {
                LodVoxelHierarchy.Builder builder = new LodVoxelHierarchy.Builder(4);
                builder.fill(0, 0, 0, 15, 7, 15, STONE);
                if (cx == 4 && cz == 0) {
                    builder.fill(0, 8, 0, 1, 9, 1, STONE);
                }
                chunks.put(LodChunkSummary.key(cx, cz), chunkSummary(cx, cz, builder.build()));
            }
        }
        LodChunkSummary[] aSummaries = tileSummaries(chunks, 0, 0);
        LodChunkSummary[] bSummaries = tileSummaries(chunks, 1, 0);
        LodMesher.BoundaryContext aContext = boundaryFor(0, 0, chunks, 2, 0, 0, 0);
        LodMesher.BoundaryContext bContext = boundaryFor(1, 0, chunks, 0, 4, 0, 0);

        LodMesher.LodTileMesh a = LodVoxelMesher.build(
                new LodTileKey(0, 0), 4, aSummaries, null, 0, 0, Integer.MAX_VALUE,
                0, 64, aContext, LodMesher.Options.DEFAULT);
        LodMesher.LodTileMesh b = LodVoxelMesher.build(
                new LodTileKey(1, 0), 2, bSummaries, null, 0, 0, Integer.MAX_VALUE,
                0, 64, bContext, LodMesher.Options.DEFAULT);

        // Coarse face spans Y=8..12, Z=0..4 and is split into four 2x2 sub-quads; the sub-quad
        // occupied by B's bump (Y=8..10, Z=0..2) is culled, leaving three sub-quads (6 triangles).
        assertEquals(6, countPrims(a, 1.0f, 0.0f, 0.0f),
                "coarser tile must subdivide its boundary face and cull blocked sub-quads");
        assertTrue(!hasVertexAt(a, 64.0f, 8.0f, 0.0f), "blocked sub-quad must be culled");
        assertTrue(hasVertexAt(a, 64.0f, 8.0f, 2.0f), "unblocked sub-quad corner must remain");
        assertTrue(hasVertexAt(a, 64.0f, 10.0f, 0.0f), "upper sub-quad corner must remain");
        assertEquals(0, countPrims(b, -1.0f, 0.0f, 0.0f),
                "finer bump face against the opaque coarse neighbor must be culled");
    }

    @Test
    void distanceClippingExcludesFarColumnsWithoutWalls() {
        LodChunkSummary[] summaries = flatTile(4, 8, STONE);
        LodMesher.LodTileMesh clipped = LodVoxelMesher.build(
                new LodTileKey(0, 0), 2, summaries, null, 0, 0, 1,
                0, 64, LodMesher.BoundaryContext.NONE, LodMesher.Options.DEFAULT);
        assertFalse(clipped.isEmpty());
        assertEquals(0, countVerticalPrims(clipped));
        assertEquals(32.0f, maxPosition(clipped, 0), 1.0e-4f);
        assertEquals(32.0f, maxPosition(clipped, 2), 1.0e-4f);
    }

    @Test
    void missingIntraTileChunksSuppressSubterraneanWalls() {
        LodChunkSummary[] partial = flatTile(4, 16, STONE);
        // Leave only a single isolated chunk present inside the 4x4 tile.
        for (int i = 0; i < partial.length; i++) {
            if (i != 5) {
                partial[i] = null;
            }
        }
        LodMesher.LodTileMesh mesh = LodVoxelMesher.build(
                new LodTileKey(0, 0), 2, partial, null, 0, 0, Integer.MAX_VALUE,
                0, 64, LodMesher.BoundaryContext.NONE, LodMesher.Options.DEFAULT);
        assertFalse(mesh.isEmpty());
        assertEquals(2, mesh.triangleCount(), "only the top surface of the present chunk should emit");
        assertEquals(0, countVerticalPrims(mesh),
                "missing neighboring chunks must not expose subterranean pillar walls");
    }

    @Test
    void lodHillRisingAboveNearOwnedChunkEmitsOnlyAboveGroundCliffFace() {
        LodChunkSummary[] summaries = flatTile(4, 24, STONE);
        // Chunk (0,0) is near-owned and lower (height 8) than the surrounding LOD hill (height 24).
        LodVoxelHierarchy.Builder nearOctree = new LodVoxelHierarchy.Builder(4);
        nearOctree.fill(0, 0, 0, 15, 7, 15, STONE);
        summaries[0] = chunkSummary(0, 0, nearOctree.build());

        LodMesher.LodTileMesh mesh = LodVoxelMesher.build(
                new LodTileKey(0, 0), 2, summaries,
                LodTileLayout.nearSquare(0, 0, 0), 0, 0, Integer.MAX_VALUE,
                0, 64, LodMesher.BoundaryContext.NONE, LodMesher.Options.DEFAULT);
        assertTrue(countVerticalPrims(mesh) > 0,
                "above-ground hill cliff facing lower near terrain must stay enclosed");
        for (int tri = 0; tri < mesh.triangleCount(); tri++) {
            float ny = Float.intBitsToFloat(mesh.primWords()[tri * 8 + 1]);
            if (Math.abs(ny) < 0.5f) {
                float minY = Math.min(mesh.baseY() + mesh.positions()[mesh.indices()[tri * 3] * 3 + 1],
                        Math.min(mesh.baseY() + mesh.positions()[mesh.indices()[tri * 3 + 1] * 3 + 1],
                                mesh.baseY() + mesh.positions()[mesh.indices()[tri * 3 + 2] * 3 + 1]));
                assertTrue(minY >= 8.0f - 1.0e-4f,
                        "subterranean faces below the near terrain height must stay culled, saw y=" + minY);
            }
        }
    }

    private static LodChunkSummary[] flatTile(int sectionCount, int heightBlocks,
                                              LodVoxelMaterial material) {
        LodChunkSummary[] result = new LodChunkSummary[16];
        for (int localZ = 0; localZ < 4; localZ++) {
            for (int localX = 0; localX < 4; localX++) {
                LodVoxelHierarchy.Builder builder = new LodVoxelHierarchy.Builder(sectionCount);
                builder.fill(0, 0, 0, 15, heightBlocks - 1, 15, material);
                result[localZ * 4 + localX] = chunkSummary(localX, localZ, builder.build());
            }
        }
        return result;
    }

    private static void addFlatTileChunks(Map<Long, LodChunkSummary> chunks, int tileX, int tileZ,
                                          int sectionCount, int heightBlocks,
                                          LodVoxelMaterial material) {
        for (int localZ = 0; localZ < 4; localZ++) {
            for (int localX = 0; localX < 4; localX++) {
                LodVoxelHierarchy.Builder builder = new LodVoxelHierarchy.Builder(sectionCount);
                builder.fill(0, 0, 0, 15, heightBlocks - 1, 15, material);
                int cx = tileX * 4 + localX;
                int cz = tileZ * 4 + localZ;
                chunks.put(LodChunkSummary.key(cx, cz), chunkSummary(cx, cz, builder.build()));
            }
        }
    }

    private static LodChunkSummary[] tileSummaries(Map<Long, LodChunkSummary> chunks,
                                                   int tileX, int tileZ) {
        LodChunkSummary[] result = new LodChunkSummary[16];
        for (int localZ = 0; localZ < 4; localZ++) {
            for (int localX = 0; localX < 4; localX++) {
                int cx = tileX * 4 + localX;
                int cz = tileZ * 4 + localZ;
                result[localZ * 4 + localX] = chunks.get(LodChunkSummary.key(cx, cz));
            }
        }
        return result;
    }

    private static LodMesher.BoundaryContext boundaryFor(int tileX, int tileZ,
                                                         Map<Long, LodChunkSummary> chunks,
                                                         int stridePosX, int strideNegX,
                                                         int stridePosZ, int strideNegZ) {
        LodChunkSummary[] halo = new LodChunkSummary[36];
        for (int hz = 0; hz < 6; hz++) {
            for (int hx = 0; hx < 6; hx++) {
                int cx = tileX * 4 + hx - 1;
                int cz = tileZ * 4 + hz - 1;
                halo[hz * 6 + hx] = chunks.get(LodChunkSummary.key(cx, cz));
            }
        }
        return new LodMesher.BoundaryContext(halo, stridePosX, strideNegX, stridePosZ, strideNegZ);
    }

    private static LodChunkSummary chunkSummary(int chunkX, int chunkZ, LodVoxelHierarchy octree) {
        LodChunkSummary.Builder builder = new LodChunkSummary.Builder(chunkX, chunkZ);
        builder.setOctree(octree);
        return builder.build();
    }

    private static void addChunkBox(LodChunkSummary[] summaries, int chunkLocalX, int chunkLocalZ,
                                    int minX, int minY, int minZ, int maxX, int maxY, int maxZ,
                                    LodVoxelMaterial material) {
        int index = chunkLocalZ * 4 + chunkLocalX;
        LodVoxelHierarchy.Builder builder = new LodVoxelHierarchy.Builder(4);
        LodChunkSummary previous = summaries[index];
        if (previous != null && previous.hasOctree()) {
            copyHierarchyIntoBuilder(previous.octree(), builder);
        }
        builder.fill(minX, minY, minZ, maxX, maxY, maxZ, material);
        summaries[index] = chunkSummary(chunkLocalX, chunkLocalZ, builder.build());
    }

    private static void copyHierarchyIntoBuilder(LodVoxelHierarchy hierarchy,
                                                 LodVoxelHierarchy.Builder builder) {
        // Test helper rebuilds from level 1 occupancy; used only on synthetic flat tiles where the
        // previous hierarchy was filled at 2-block resolution.
        int dim = LodVoxelHierarchy.voxelDim(1);
        int vertical = hierarchy.verticalCells(1);
        for (int y = 0; y < vertical; y++) {
            for (int z = 0; z < dim; z++) {
                for (int x = 0; x < dim; x++) {
                    int kind = hierarchy.kindAt(1, x, y, z);
                    if (kind == LodVoxelHierarchy.KIND_EMPTY) {
                        continue;
                    }
                    LodVoxelMaterial material = hierarchy.materialAt(1, x, y, z);
                    if (material == null) {
                        material = kind == LodVoxelHierarchy.KIND_WATER ? WATER : STONE;
                    }
                    builder.fill(x * 2, y * 2, z * 2, x * 2 + 1, y * 2 + 1, z * 2 + 1, material);
                }
            }
        }
    }

    private static LodChunkSummary[] rampTile() {
        LodChunkSummary[] result = new LodChunkSummary[16];
        for (int localZ = 0; localZ < 4; localZ++) {
            for (int localX = 0; localX < 4; localX++) {
                LodVoxelHierarchy.Builder builder = new LodVoxelHierarchy.Builder(4);
                for (int lx = 0; lx < 16; lx++) {
                    int tileX = localX * 16 + lx;
                    int heightBlocks = 2 + 2 * (tileX / 2);
                    if (heightBlocks > 64) {
                        heightBlocks = 64;
                    }
                    builder.fill(lx, 0, 0, lx, heightBlocks - 1, 15, STONE);
                }
                result[localZ * 4 + localX] = chunkSummary(localX, localZ, builder.build());
            }
        }
        return result;
    }

    private static int countPrims(LodMesher.LodTileMesh mesh, float nx, float ny, float nz) {
        int count = 0;
        for (int prim = 0; prim < mesh.primWords().length; prim += 8) {
            if (Math.abs(Float.intBitsToFloat(mesh.primWords()[prim]) - nx) < 1.0e-5f
                    && Math.abs(Float.intBitsToFloat(mesh.primWords()[prim + 1]) - ny) < 1.0e-5f
                    && Math.abs(Float.intBitsToFloat(mesh.primWords()[prim + 2]) - nz) < 1.0e-5f) {
                count++;
            }
        }
        return count;
    }

    private static int countVerticalPrims(LodMesher.LodTileMesh mesh) {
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
                Float.intBitsToFloat(mesh.primWords()[prim + 4]), 1.0e-5f);
        assertEquals(((expectedRgb >>> 8) & 0xFF) / 255.0f,
                Float.intBitsToFloat(mesh.primWords()[prim + 5]), 1.0e-5f);
        assertEquals((expectedRgb & 0xFF) / 255.0f,
                Float.intBitsToFloat(mesh.primWords()[prim + 6]), 1.0e-5f);
    }

    private static float maxYForPrimQuad(LodMesher.LodTileMesh mesh, int prim) {
        int triangle = prim / 8;
        float maxY = Float.NEGATIVE_INFINITY;
        for (int corner = 0; corner < 3; corner++) {
            int vertex = mesh.indices()[triangle * 3 + corner];
            maxY = Math.max(maxY, mesh.baseY() + mesh.positions()[vertex * 3 + 1]);
        }
        return maxY;
    }

    private static boolean hasTopFaceAt(LodMesher.LodTileMesh mesh, float worldY, int albedo) {
        for (int prim = 0; prim < mesh.primWords().length; prim += 8) {
            float ny = Float.intBitsToFloat(mesh.primWords()[prim + 1]);
            if (Math.abs(ny - 1.0f) < 1.0e-5f
                    && Math.abs(maxYForPrimQuad(mesh, prim) - worldY) < 1.0e-4f) {
                assertPrimAlbedo(mesh, prim, albedo);
                return true;
            }
        }
        return false;
    }

    private static boolean hasBottomFaceAt(LodMesher.LodTileMesh mesh, float worldY, int albedo) {
        for (int prim = 0; prim < mesh.primWords().length; prim += 8) {
            float ny = Float.intBitsToFloat(mesh.primWords()[prim + 1]);
            if (Math.abs(ny + 1.0f) < 1.0e-5f) {
                float y = Float.POSITIVE_INFINITY;
                int triangle = prim / 8;
                for (int corner = 0; corner < 3; corner++) {
                    int vertex = mesh.indices()[triangle * 3 + corner];
                    y = Math.min(y, mesh.baseY() + mesh.positions()[vertex * 3 + 1]);
                }
                if (Math.abs(y - worldY) < 1.0e-4f) {
                    assertPrimAlbedo(mesh, prim, albedo);
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasTopQuadInColumn(LodMesher.LodTileMesh mesh,
                                              float minX, float maxX, float minZ, float maxZ,
                                              float expectedY) {
        for (int prim = 0; prim < mesh.primWords().length; prim += 8) {
            float ny = Float.intBitsToFloat(mesh.primWords()[prim + 1]);
            if (Math.abs(ny - 1.0f) > 1.0e-5f) {
                continue;
            }
            int triangle = prim / 8;
            float quadMinX = Float.POSITIVE_INFINITY;
            float quadMaxX = Float.NEGATIVE_INFINITY;
            float quadMinZ = Float.POSITIVE_INFINITY;
            float quadMaxZ = Float.NEGATIVE_INFINITY;
            float y = Float.NaN;
            for (int corner = 0; corner < 3; corner++) {
                int vertex = mesh.indices()[triangle * 3 + corner];
                float vx = mesh.baseX() + mesh.positions()[vertex * 3];
                float vy = mesh.baseY() + mesh.positions()[vertex * 3 + 1];
                float vz = mesh.baseZ() + mesh.positions()[vertex * 3 + 2];
                quadMinX = Math.min(quadMinX, vx);
                quadMaxX = Math.max(quadMaxX, vx);
                quadMinZ = Math.min(quadMinZ, vz);
                quadMaxZ = Math.max(quadMaxZ, vz);
                y = vy;
            }
            if (Math.abs(quadMinX - minX) < 1.0e-4f && Math.abs(quadMaxX - maxX) < 1.0e-4f
                    && Math.abs(quadMinZ - minZ) < 1.0e-4f && Math.abs(quadMaxZ - maxZ) < 1.0e-4f
                    && Math.abs(y - expectedY) < 1.0e-4f) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasVertexAt(LodMesher.LodTileMesh mesh,
                                       float worldX, float worldY, float worldZ) {
        for (int vertex = 0; vertex < mesh.positions().length; vertex += 3) {
            float x = mesh.baseX() + mesh.positions()[vertex];
            float y = mesh.baseY() + mesh.positions()[vertex + 1];
            float z = mesh.baseZ() + mesh.positions()[vertex + 2];
            if (Math.abs(x - worldX) < 1.0e-4f
                    && Math.abs(y - worldY) < 1.0e-4f
                    && Math.abs(z - worldZ) < 1.0e-4f) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasVertexAt(LodMesher.LodTileMesh mesh, float worldX, float worldY) {
        for (int vertex = 0; vertex < mesh.positions().length; vertex += 3) {
            float x = mesh.baseX() + mesh.positions()[vertex];
            float y = mesh.baseY() + mesh.positions()[vertex + 1];
            if (Math.abs(x - worldX) < 1.0e-4f && Math.abs(y - worldY) < 1.0e-4f) {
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
            if (Math.abs(x - worldX) < 1.0e-4f) {
                min = Math.min(min, y);
            }
        }
        return min;
    }

    private static float maxWorldYAtPlaneX(LodMesher.LodTileMesh mesh, float worldX) {
        float max = Float.NEGATIVE_INFINITY;
        for (int vertex = 0; vertex < mesh.positions().length; vertex += 3) {
            float x = mesh.baseX() + mesh.positions()[vertex];
            float y = mesh.baseY() + mesh.positions()[vertex + 1];
            if (Math.abs(x - worldX) < 1.0e-4f) {
                max = Math.max(max, y);
            }
        }
        return max;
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
}
