package dev.comfyfluffy.caustica.rt.material;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RtLabPbrTest {
    private static final float EPS = 1.0e-5f;

    @Test
    void decodesDielectricAndIgnoredEmission() {
        RtLabPbr.Specular value = RtLabPbr.decodeSpec(
                0.25f, 0.04f, 64.0f / 255.0f, 1.0f,
                0.7f, 0.6f, 0.5f);
        assertEquals(0.5625f, value.roughness(), EPS);
        assertEquals(0.0f, value.metalness(), EPS);
        assertEquals(0.04f, value.f0r(), EPS);
        assertEquals(0.0f, value.emission(), EPS);
        assertEquals(0.0f, value.sss(), EPS);
    }

    @Test
    void decodesGenericMetalEmissionAndSss() {
        RtLabPbr.Specular value = RtLabPbr.decodeSpec(
                0.5f, 1.0f, 1.0f, 127.0f / 255.0f,
                0.7f, 0.6f, 0.5f);
        assertEquals(0.25f, value.roughness(), EPS);
        assertEquals(1.0f, value.metalness(), EPS);
        assertEquals(0.7f, value.f0r(), EPS);
        assertEquals(0.6f, value.f0g(), EPS);
        assertEquals(0.5f, value.f0b(), EPS);
        assertEquals(0.5f, value.emission(), 0.002f);
        assertEquals(1.0f, value.sss(), EPS);
    }

    @Test
    void decodesPredefinedGoldWithoutUsingAlbedo() {
        RtLabPbr.Specular value = RtLabPbr.decodeSpec(
                1.0f, 231.0f / 255.0f, 0.0f, 1.0f,
                0.0f, 0.0f, 0.0f);
        assertEquals(0.0f, value.roughness(), EPS);
        assertEquals(1.0f, value.metalness(), EPS);
        assertEquals(0.944f, value.f0r(), 0.002f);
        assertEquals(0.776f, value.f0g(), 0.002f);
        assertEquals(0.373f, value.f0b(), 0.002f);
    }

    @Test
    void decodesSpecularGreenChannelMetalnessBoundaries() {
        RtLabPbr.Specular dielectricEdge = RtLabPbr.decodeSpec(
                0.5f, 229.0f / 255.0f, 0.0f, 1.0f, 0.8f, 0.7f, 0.6f);
        assertEquals(0.0f, dielectricEdge.metalness(), EPS);
        assertEquals(229.0f / 255.0f, dielectricEdge.f0r(), EPS);
        assertEquals(dielectricEdge.f0r(), dielectricEdge.f0g(), EPS);
        assertEquals(dielectricEdge.f0r(), dielectricEdge.f0b(), EPS);

        RtLabPbr.Specular firstPredefinedMetal = RtLabPbr.decodeSpec(
                0.5f, 230.0f / 255.0f, 0.0f, 1.0f, 0.0f, 0.0f, 0.0f);
        assertEquals(1.0f, firstPredefinedMetal.metalness(), EPS);
        assertEquals(0.531f, firstPredefinedMetal.f0r(), 0.002f);
        assertEquals(0.512f, firstPredefinedMetal.f0g(), 0.002f);
        assertEquals(0.496f, firstPredefinedMetal.f0b(), 0.002f);

        RtLabPbr.Specular lastPredefinedMetal = RtLabPbr.decodeSpec(
                0.5f, 237.0f / 255.0f, 0.0f, 1.0f, 0.0f, 0.0f, 0.0f);
        assertEquals(1.0f, lastPredefinedMetal.metalness(), EPS);
        assertTrue(lastPredefinedMetal.f0r() > 0.0f && lastPredefinedMetal.f0b() > 0.0f);

        RtLabPbr.Specular customMetal = RtLabPbr.decodeSpec(
                0.5f, 238.0f / 255.0f, 0.0f, 1.0f, 0.8f, 0.7f, 0.6f);
        assertEquals(1.0f, customMetal.metalness(), EPS);
        assertEquals(0.8f, customMetal.f0r(), EPS);
        assertEquals(0.7f, customMetal.f0g(), EPS);
        assertEquals(0.6f, customMetal.f0b(), EPS);
    }

    @Test
    void decodesEmissionAndSssChannelBoundaries() {
        RtLabPbr.Specular noEmission = RtLabPbr.decodeSpec(
                0.0f, 0.0f, 65.0f / 255.0f, 255.0f, 1.0f, 1.0f, 1.0f);
        assertEquals(1.0f, noEmission.roughness(), EPS);
        assertEquals(0.0f, noEmission.emission(), EPS);
        assertEquals(0.0f, noEmission.sss(), EPS);

        RtLabPbr.Specular fullEmission = RtLabPbr.decodeSpec(
                1.0f, 0.0f, 255.0f / 255.0f, 254.0f / 255.0f, 1.0f, 1.0f, 1.0f);
        assertEquals(0.0f, fullEmission.roughness(), EPS);
        assertEquals(1.0f, fullEmission.emission(), 0.005f);
        assertEquals(1.0f, fullEmission.sss(), EPS);
    }
}
