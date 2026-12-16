package dev.comfyfluffy.caustica.rt.terrain.lod;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class LodTileLayoutTest {
    @Test
    void fullDetailRadiusHonorsTheLodCapAndDisabledMode() {
        assertEquals(32, LodTileLayout.fullDetailRadius(32, true, 0));
        assertEquals(8, LodTileLayout.fullDetailRadius(32, true, 8));
        assertEquals(32, LodTileLayout.fullDetailRadius(32, true, 64));
        assertEquals(32, LodTileLayout.fullDetailRadius(32, false, 8));
        assertEquals(1, LodTileLayout.fullDetailRadius(0, true, 0));
    }

    @Test
    void sampleStrideChangesAtTheBandBoundaries() {
        int near = 4;
        assertEquals(2, LodTileLayout.sampleStride(near, near));
        assertEquals(2, LodTileLayout.sampleStride(near + 24, near));
        assertEquals(4, LodTileLayout.sampleStride(near + 25, near));
        assertEquals(4, LodTileLayout.sampleStride(near + 64, near));
        assertEquals(8, LodTileLayout.sampleStride(near + 65, near));
    }

    @Test
    void qualityTiersAdjustStrideBands() {
        int near = 4;
        assertEquals(4, LodTileLayout.sampleStride(near, near, LodTileLayout.QUALITY_LOW));
        assertEquals(8, LodTileLayout.sampleStride(near + 64, near, LodTileLayout.QUALITY_LOW));
        assertEquals(16, LodTileLayout.sampleStride(near + 65, near, LodTileLayout.QUALITY_LOW));
        assertEquals(2, LodTileLayout.sampleStride(near + 48, near, LodTileLayout.QUALITY_HIGH));
        assertEquals(4, LodTileLayout.sampleStride(near + 128, near, LodTileLayout.QUALITY_HIGH));
        assertEquals(8, LodTileLayout.sampleStride(near + 129, near, LodTileLayout.QUALITY_HIGH));
        assertEquals(2, LodTileLayout.sampleStride(near + 24, near, LodTileLayout.QUALITY_MEDIUM));
        assertEquals(4, LodTileLayout.sampleStride(near + 64, near, LodTileLayout.QUALITY_MEDIUM));
        assertEquals(8, LodTileLayout.sampleStride(near + 65, near, LodTileLayout.QUALITY_MEDIUM));
    }

    @Test
    void strideHysteresisKeepsResidentBandWithinTheMargin() {
        int near = 4;
        assertEquals(2, LodTileLayout.sampleStrideWithHysteresis(near + 25, near,
                LodTileLayout.QUALITY_MEDIUM, 2));
        assertEquals(2, LodTileLayout.sampleStrideWithHysteresis(near + 30, near,
                LodTileLayout.QUALITY_MEDIUM, 2));
        assertEquals(4, LodTileLayout.sampleStrideWithHysteresis(near + 31, near,
                LodTileLayout.QUALITY_MEDIUM, 2));

        assertEquals(4, LodTileLayout.sampleStrideWithHysteresis(near + 23, near,
                LodTileLayout.QUALITY_MEDIUM, 4));
        assertEquals(4, LodTileLayout.sampleStrideWithHysteresis(near + 19, near,
                LodTileLayout.QUALITY_MEDIUM, 4));
        assertEquals(2, LodTileLayout.sampleStrideWithHysteresis(near + 18, near,
                LodTileLayout.QUALITY_MEDIUM, 4));

        assertEquals(8, LodTileLayout.sampleStrideWithHysteresis(near + 64, near,
                LodTileLayout.QUALITY_MEDIUM, 8));
        assertEquals(8, LodTileLayout.sampleStrideWithHysteresis(near + 59, near,
                LodTileLayout.QUALITY_MEDIUM, 8));
        assertEquals(4, LodTileLayout.sampleStrideWithHysteresis(near + 58, near,
                LodTileLayout.QUALITY_MEDIUM, 8));
        assertEquals(4, LodTileLayout.sampleStrideWithHysteresis(near + 25, near,
                LodTileLayout.QUALITY_MEDIUM, 0));
        assertEquals(4, LodTileLayout.sampleStrideWithHysteresis(near + 25, near,
                LodTileLayout.QUALITY_MEDIUM, 3));
        assertTrue(LodTileLayout.isSupportedStride(2));
        assertTrue(LodTileLayout.isSupportedStride(16));
        assertFalse(LodTileLayout.isSupportedStride(1));
    }

    @Test
    void sampleCellCountsMatchTheFixedTileSize() {
        assertEquals(32, LodTileLayout.sampleCells(2));
        assertEquals(16, LodTileLayout.sampleCells(4));
        assertEquals(8, LodTileLayout.sampleCells(8));
        assertThrows(IllegalArgumentException.class, () -> LodTileLayout.sampleCells(3));
        assertThrows(IllegalArgumentException.class, () -> LodTileLayout.sampleCells(0));
    }

    @Test
    void desiredTilesCoverOnlyTheAnnulusAndNeverDuplicate() {
        List<LodTileLayout.DesiredTile> tiles = LodTileLayout.desiredTiles(0, 0, 4, 12);
        Set<Long> keys = new HashSet<>();
        for (LodTileLayout.DesiredTile tile : tiles) {
            assertTrue(keys.add(tile.key().packed()));
            assertTrue(tile.nearestChunkDistance() <= 12);
            assertTrue(tile.farthestChunkDistance() > 4);
        }
        assertFalse(keys.contains(new LodTileKey(0, 0).packed()));
        assertTrue(keys.contains(new LodTileKey(-2, 0).packed()));
        assertTrue(LodTileLayout.desiredTiles(0, 0, 12, 12).isEmpty());
    }

    @Test
    void nearOwnershipAndBoundaryOverlapUseChebyshevDistance() {
        LodTileLayout.NearOwnership ownership = LodTileLayout.nearSquare(10, -3, 2);
        assertTrue(ownership.nearOwned(10, -3));
        assertTrue(ownership.nearOwned(12, -5));
        assertFalse(ownership.nearOwned(13, -3));
        assertFalse(ownership.nearOwned(10, 0));

        assertEquals(0, LodTileLayout.nearestChebyshev(0, 0, -1, 1, -1, 1));
        assertEquals(3, LodTileLayout.nearestChebyshev(4, 0, -1, 1, -1, 1));
        assertEquals(5, LodTileLayout.farthestChebyshev(0, 0, -5, 2, -3, 4));
        assertEquals(4, LodTileLayout.farthestChebyshev(0, 0, -4, 2, -3, 4));

        LodTileLayout.DesiredTile boundary = new LodTileLayout.DesiredTile(
                new LodTileKey(0, 0), 5, 6);
        assertTrue(LodTileLayout.mayOverlapNearBoundary(boundary, 4));
        assertFalse(LodTileLayout.mayOverlapNearBoundary(
                new LodTileLayout.DesiredTile(new LodTileKey(1, 0), 7, 8), 4));
        assertFalse(LodTileLayout.mayOverlapNearBoundary(
                new LodTileLayout.DesiredTile(new LodTileKey(-1, 0), 1, 1), 4));
    }

    @Test
    void oldAndNewNearAndDistanceWindowsExposeStaleTileOwnership() {
        LodTileKey tile = new LodTileKey(-1, 0);
        assertTrue(LodTileLayout.tileIntersectsNearSquare(tile, 0, 0, 4));
        assertFalse(LodTileLayout.tileIntersectsNearSquare(tile, 100, 0, 4));
        assertFalse(LodTileLayout.tileIntersectsNearSquare(tile, 0, 0, -1));

        LodTileKey edge = new LodTileKey(64, 0);
        assertTrue(LodTileLayout.tileMayBeDistanceClipped(edge, 0, 0, 256));
        assertFalse(LodTileLayout.tileMayBeDistanceClipped(edge, 0, 0, 300));
        assertFalse(LodTileLayout.tileMayBeDistanceClipped(edge, 0, 0, -1));
    }

    @Test
    void dynamicNearOwnershipFillsCircularGapsAndRoundTripsHaloMask() {
        // Circular near coverage of radius 6 leaves corners of the [-6, 6] square uncovered.
        LodTileLayout.NearOwnership circular = (cx, cz) -> cx * cx + cz * cz <= 36;
        List<LodTileLayout.DesiredTile> tiles = LodTileLayout.desiredTiles(0, 0, 8, circular);
        Set<Long> keys = new HashSet<>();
        for (LodTileLayout.DesiredTile tile : tiles) {
            keys.add(tile.key().packed());
        }
        // Center tile (0,0) covers chunks [0..3]x[0..3] (max dist^2 = 18 <= 36): fully near-owned.
        assertFalse(keys.contains(new LodTileKey(0, 0).packed()));
        // Corner tile (1,1) covers chunks [4..7]x[4..7]: (5,5) has dist^2 = 50 > 36, so LOD fills it.
        assertTrue(keys.contains(new LodTileKey(1, 1).packed()));

        LodTileKey key = new LodTileKey(1, 1);
        long mask = LodTileLayout.nearHaloMask(key, circular);
        LodTileLayout.NearOwnership snapshot = LodTileLayout.ownershipFromHaloMask(key, mask);
        for (int cz = 3; cz <= 8; cz++) {
            for (int cx = 3; cx <= 8; cx++) {
                assertEquals(circular.nearOwned(cx, cz), snapshot.nearOwned(cx, cz));
            }
        }
        assertFalse(snapshot.nearOwned(0, 0));
    }
}
