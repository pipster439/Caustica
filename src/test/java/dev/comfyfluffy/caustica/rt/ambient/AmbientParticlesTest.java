package dev.comfyfluffy.caustica.rt.ambient;

import dev.comfyfluffy.caustica.rt.light.dynamic.DynamicLightSourceId;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class AmbientParticlesTest {
    @Test
    void leafPathsRecognizeVanillaAndModdedLeaves() {
        assertTrue(AmbientParticles.isLeafPath("oak_leaves"));
        assertTrue(AmbientParticles.isLeafPath("cherry_leaves"));
        assertTrue(AmbientParticles.isLeafPath("flowering_azalea_leaves"));
        assertTrue(AmbientParticles.isLeafPath("leaves"));
        assertFalse(AmbientParticles.isLeafPath("potted_oak_sapling"));
        assertFalse(AmbientParticles.isLeafPath("oak_log"));
        assertFalse(AmbientParticles.isLeafPath("short_grass"));
        assertFalse(AmbientParticles.isLeafPath(null));
    }

    @Test
    void fireflyHostsCoverGrassAndFlowers() {
        assertTrue(AmbientParticles.isFireflyHostPath("short_grass"));
        assertTrue(AmbientParticles.isFireflyHostPath("tall_grass"));
        assertTrue(AmbientParticles.isFireflyHostPath("fern"));
        assertTrue(AmbientParticles.isFireflyHostPath("poppy"));
        assertTrue(AmbientParticles.isFireflyHostPath("cornflower"));
        assertFalse(AmbientParticles.isFireflyHostPath("stone"));
        assertFalse(AmbientParticles.isFireflyHostPath("potted_poppy"));
        assertFalse(AmbientParticles.isFireflyHostPath("azalea_leaves"));
        assertFalse(AmbientParticles.isFireflyHostPath("flowering_azalea_leaves"));
        assertFalse(AmbientParticles.isFireflyHostPath("lily_pad"));
        assertFalse(AmbientParticles.isFireflyHostPath(""));
    }

    @Test
    void leafSpeciesTintsAreDistinctAndFallBackToOak() {
        int oak = AmbientParticles.leafTintRgb("oak_leaves");
        int spruce = AmbientParticles.leafTintRgb("spruce_leaves");
        int birch = AmbientParticles.leafTintRgb("birch_leaves");
        int cherry = AmbientParticles.leafTintRgb("cherry_leaves");
        int pale = AmbientParticles.leafTintRgb("pale_oak_leaves");
        assertNotEquals(oak, spruce);
        assertNotEquals(oak, birch);
        assertNotEquals(birch, cherry);
        assertNotEquals(cherry, pale);
        assertNotEquals(AmbientParticles.leafTintRgb("azalea_leaves"),
                AmbientParticles.leafTintRgb("flowering_azalea_leaves"));
        assertEquals(0xB58BC9, AmbientParticles.leafTintRgb("flowering_azalea_leaves"));
        assertEquals(oak, AmbientParticles.leafTintRgb("custom_leaves"));
        assertEquals(0xFF000000 | oak, AmbientParticles.leafArgb("oak_leaves"));
    }

    @Test
    void fireflyPulseStaysWithinUnitRangeAndVaries() {
        float min = Float.MAX_VALUE;
        float max = -Float.MAX_VALUE;
        for (int i = 0; i < 256; i++) {
            float t = i * 0.07f;
            float p = AmbientParticles.fireflyPulse(t, 0.9f);
            assertTrue(p >= 0.08f && p <= 1.0f);
            min = Math.min(min, p);
            max = Math.max(max, p);
        }
        assertTrue(max - min > 0.3f);
    }

    @Test
    void leafFlutterIsBoundedAndRespondsToWind() {
        float[] calm = new float[3];
        float[] windy = new float[3];
        AmbientParticles.leafFlutter(1.3f, 0.4f, 0.0f, calm);
        AmbientParticles.leafFlutter(1.3f, 0.4f, 20.0f, windy);
        double calmMag = Math.sqrt(calm[0] * calm[0] + calm[1] * calm[1] + calm[2] * calm[2]);
        double windyMag = Math.sqrt(windy[0] * windy[0] + windy[1] * windy[1] + windy[2] * windy[2]);
        assertTrue(calmMag > 0.0 && calmMag < 0.4);
        assertTrue(windyMag > calmMag);
    }

    @Test
    void dripFallDistanceGrowsAndApproachesTerminalSpeed() {
        assertEquals(0.0f, AmbientParticles.dripFallDistance(0.0f), 1.0e-6f);
        float a = AmbientParticles.dripFallDistance(0.25f);
        float b = AmbientParticles.dripFallDistance(0.5f);
        float c = AmbientParticles.dripFallDistance(1.0f);
        assertTrue(a > 0.0f);
        assertTrue(b > a);
        assertTrue(c > b);
        float vApprox = (c - AmbientParticles.dripFallDistance(0.9f)) / 0.1f;
        assertTrue(vApprox > 3.0f && vApprox < 6.5f);
    }

    @Test
    void waterCoordinateWrapsIntoAnchorPeriod() {
        assertEquals(10.0, AmbientParticles.wrapWaterCoordinate(4096.0 + 10.0), 1.0e-6);
        assertEquals(4095.0, AmbientParticles.wrapWaterCoordinate(-1.0), 1.0e-6);
        assertEquals(0.0, AmbientParticles.wrapWaterCoordinate(8192.0), 1.0e-6);
        assertTrue(AmbientParticles.isWaterfallColumnPath("water"));
        assertFalse(AmbientParticles.isWaterfallColumnPath("stone"));
    }

    @Test
    void fireflySourceIdsAreDistinctAndNonZero() {
        long a = DynamicLightSourceId.firefly(0x46C0FFEE1234L, 0);
        long b = DynamicLightSourceId.firefly(0x46C0FFEE1234L, 1);
        assertNotEquals(0L, a);
        assertNotEquals(a, b);
    }

    @Test
    void ambientEffectsBufferLayoutMatchesShaderConstants() {
        assertEquals(16, RtAmbientEffectsBuffer.HEADER_BYTES);
        assertEquals(16, RtAmbientEffectsBuffer.RIPPLE_BASE);
        assertEquals(32, RtAmbientEffectsBuffer.MAX_RIPPLES);
        assertEquals(1040, RtAmbientEffectsBuffer.MIST_BASE);
        assertEquals(24, RtAmbientEffectsBuffer.MAX_MIST);
        assertEquals(1808, RtAmbientEffectsBuffer.BYTES);
    }
}
