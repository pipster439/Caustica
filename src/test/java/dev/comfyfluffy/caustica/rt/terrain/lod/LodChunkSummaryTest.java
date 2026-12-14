package dev.comfyfluffy.caustica.rt.terrain.lod;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class LodChunkSummaryTest {
    @Test
    void builderPacksHeightsMaterialsAndFlags() {
        LodChunkSummary.Builder builder = new LodChunkSummary.Builder(7, -3);
        int column = LodChunkSummary.columnIndex(15, 0);
        builder.setSurfaceYQ(column, 64 * 16);
        builder.setWaterYQ(column, 65 * 16 + 8);
        builder.setMaterial(column, 0x123456, 0.25f, 0.5f, LodChunkSummary.FLAG_WATER);

        LodChunkSummary summary = builder.build();

        assertEquals(7, summary.chunkX());
        assertEquals(-3, summary.chunkZ());
        assertTrue(summary.hasSurface(column));
        assertTrue(summary.hasWater(column));
        assertEquals(64.0f, summary.surfaceY(column), 1.0e-5f);
        assertEquals(65.5f, summary.waterY(column), 1.0e-5f);
        assertEquals(65.5f, summary.topY(column), 1.0e-5f);
        assertEquals(0x123456, summary.albedo(column));
        assertEquals(LodChunkSummary.FLAG_WATER, summary.flags(column));
        assertEquals(0.25f, summary.roughness(column), 1.0f / 255.0f);
        assertEquals(0.5f, summary.metalness(column), 1.0f / 255.0f);
        assertEquals(0x12 / 255.0f, summary.albedoRed(column), 1.0e-5f);
        assertEquals(0x34 / 255.0f, summary.albedoGreen(column), 1.0e-5f);
        assertEquals(0x56 / 255.0f, summary.albedoBlue(column), 1.0e-5f);
        assertFalse(summary.hasSurface(0));
        assertFalse(summary.hasWater(0));
        assertTrue(Float.isNaN(summary.surfaceY(0)));
        assertTrue(Float.isNaN(summary.waterY(0)));
        assertTrue(Float.isNaN(summary.topY(0)));
    }

    @Test
    void seabedMaterialPacksIntoUnusedWordBits() {
        LodChunkSummary.Builder builder = new LodChunkSummary.Builder(1, 2);
        builder.setSeabedMaterial(7, 0x00FF8822, 1.0f);
        builder.setMaterial(7, 0x123456, 0.25f, 0.5f, LodChunkSummary.FLAG_WATER);

        LodChunkSummary summary = builder.build();

        assertTrue(summary.hasSeabedMaterial(7));
        assertEquals(0x00FF8822, summary.seabedAlbedo(7));
        assertEquals(255, summary.seabedRoughnessQ(7));
        assertFalse(summary.hasSeabedMaterial(0));
        assertEquals(0, summary.seabedAlbedo(0));
        assertEquals(0, summary.seabedRoughnessQ(0));
        assertEquals(0x123456, summary.albedo(7));
        assertEquals(0.25f, summary.roughness(7), 1.0f / 255.0f);
    }

    @Test
    void emissionPacksIntoWordThreeAndClamps() {
        LodChunkSummary.Builder builder = new LodChunkSummary.Builder(3, -4);
        builder.setSurfaceYQ(9, 64 * 16);
        builder.setMaterial(9, 0xCC6600, 0.49f, 0.0f, LodChunkSummary.FLAG_LAVA | LodChunkSummary.FLAG_EMISSIVE);
        builder.setEmission(9, 318.0f);

        LodChunkSummary summary = builder.build();

        assertTrue(summary.hasEmission(9));
        assertEquals(LodChunkSummary.quantizeEmission(318.0f), summary.emissionQ(9));
        assertEquals(318.0f, summary.emission(9), 1.5f);
        assertEquals(0, summary.emissionQ(0));
        assertFalse(summary.hasEmission(0));
        assertEquals(0, LodChunkSummary.quantizeEmission(0.0f));
        assertEquals(0, LodChunkSummary.quantizeEmission(-5.0f));
        assertEquals(0, LodChunkSummary.quantizeEmission(Float.NaN));
        assertEquals(LodChunkSummary.MAX_EMISSION_Q, LodChunkSummary.quantizeEmission(1.0e9f));
        assertEquals(LodChunkSummary.MAX_EMISSION,
                LodChunkSummary.emissionFromQ(LodChunkSummary.MAX_EMISSION_Q), 1.0e-3f);
        assertEquals(0xCC6600, summary.albedo(9));
        assertEquals(0.49f, summary.roughness(9), 1.0f / 255.0f);
    }

    @Test
    void sideMaterialPacksIntoWordThreeUpperBits() {
        LodChunkSummary.Builder builder = new LodChunkSummary.Builder(0, 0);
        int sideLinear = (LodChunkSummary.linearChannelFromSrgb8(132) << 16)
                | (LodChunkSummary.linearChannelFromSrgb8(99) << 8)
                | LodChunkSummary.linearChannelFromSrgb8(66);
        builder.setMaterial(2, 0x112233, 0.5f, 0.0f, 0);
        builder.setEmission(2, 318.0f);
        builder.setSideMaterial(2, sideLinear);
        builder.setSideMaterial(4, 0xFFFFFF);
        builder.setSideMaterial(5, 0x000000);

        LodChunkSummary summary = builder.build();

        assertTrue(summary.hasSideMaterial(2));
        assertEquals(sideLinear, summary.sideAlbedo(2));
        assertEquals(LodChunkSummary.quantizeEmission(318.0f), summary.emissionQ(2));
        assertEquals(0x112233, summary.albedo(2));
        assertEquals(0xFFFFFF, summary.sideAlbedo(4));
        assertTrue(summary.hasSideMaterial(5));
        assertEquals(0, summary.sideAlbedo(5));
        assertFalse(summary.hasSideMaterial(3));
        assertEquals(0, summary.sideAlbedo(3));
    }

    @Test
    void heightQuantizationUsesFixedPointAndClampsSentinels() {
        assertEquals(0, LodChunkSummary.quantizeHeight(0.0f));
        assertEquals(17, LodChunkSummary.quantizeHeight(1.0625f));
        assertEquals(LodChunkSummary.NO_SURFACE, LodChunkSummary.quantizeHeight(Float.NaN));
        assertEquals(LodChunkSummary.NO_SURFACE, LodChunkSummary.quantizeHeight(-10000.0f));
        assertEquals(Short.MAX_VALUE, LodChunkSummary.quantizeHeight(10000.0f));
    }

    @Test
    void linearAlbedoConversionIsMonotonicAndPreservesWhite() {
        assertEquals(0, LodChunkSummary.linearRgbFromSrgb(0));
        assertEquals(0xFFFFFF, LodChunkSummary.linearRgbFromSrgb(0xFFFFFF));
        int dark = LodChunkSummary.linearRgbFromSrgb(0x404040);
        int mid = LodChunkSummary.linearRgbFromSrgb(0x808080);
        int light = LodChunkSummary.linearRgbFromSrgb(0xC0C0C0);
        assertTrue(dark < mid && mid < light);
        assertEquals(LodChunkSummary.linearChannelFromSrgb8(0x40),
                (dark >>> 16) & 0xFF);
        assertEquals(LodChunkSummary.linearChannelFromSrgb8(0x80),
                (mid >>> 8) & 0xFF);
    }

    @Test
    void columnsAndChunkKeysRoundTripAcrossNegativeCoordinates() {
        assertEquals(0, LodChunkSummary.columnIndex(16, 16));
        assertEquals(15, LodChunkSummary.columnIndex(-1, 0));
        assertEquals(255, LodChunkSummary.columnIndex(15, -1));

        long key = LodChunkSummary.key(-17, 23);
        assertEquals(-17, LodChunkSummary.keyX(key));
        assertEquals(23, LodChunkSummary.keyZ(key));
        assertEquals(key, LodChunkSummary.key(-17, 23));
        assertNotEquals(key, LodChunkSummary.key(-16, 23));
    }

    @Test
    void copyWordsIsDefensiveAndEqualityUsesPayload() {
        LodChunkSummary.Builder first = new LodChunkSummary.Builder(1, 2);
        first.setSurfaceYQ(3, 42);
        LodChunkSummary summary = first.build();
        int[] words = summary.copyWords();
        words[0] = 99;

        LodChunkSummary.Builder equivalentBuilder = new LodChunkSummary.Builder(1, 2);
        equivalentBuilder.setSurfaceYQ(3, 42);
        assertEquals(42, summary.surfaceYQ(3));
        assertEquals(summary, equivalentBuilder.build());
        assertNotEquals(summary, new LodChunkSummary.Builder(1, 2).build());
    }
}
