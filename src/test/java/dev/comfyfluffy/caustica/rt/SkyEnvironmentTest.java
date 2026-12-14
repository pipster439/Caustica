package dev.comfyfluffy.caustica.rt;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class SkyEnvironmentTest {
    @Test
    void skyModeMapsDimensionIdentifiersAndNullToEarth() {
        assertEquals(SkyEnvironment.EARTH, SkyEnvironment.skyMode(null));
        assertEquals(SkyEnvironment.EARTH, SkyEnvironment.skyMode("minecraft:overworld"));
        assertEquals(SkyEnvironment.NETHER, SkyEnvironment.skyMode("minecraft:the_nether"));
        assertEquals(SkyEnvironment.END, SkyEnvironment.skyMode("minecraft:the_end"));
        assertEquals(SkyEnvironment.EARTH, SkyEnvironment.skyMode("custom:dimension"));
        assertEquals(SkyEnvironment.EARTH, SkyEnvironment.skyMode("MINECRAFT:THE_NETHER"));
    }

    @Test
    void skyModeNamesAndNonEarthPredicateMatchModes() {
        assertEquals("earth", SkyEnvironment.skyModeName(SkyEnvironment.EARTH));
        assertEquals("nether", SkyEnvironment.skyModeName(SkyEnvironment.NETHER));
        assertEquals("end", SkyEnvironment.skyModeName(SkyEnvironment.END));
        assertEquals("earth", SkyEnvironment.skyModeName(42));

        assertFalse(SkyEnvironment.isNonEarth(SkyEnvironment.EARTH));
        assertTrue(SkyEnvironment.isNonEarth(SkyEnvironment.NETHER));
        assertTrue(SkyEnvironment.isNonEarth(SkyEnvironment.END));
    }

    @Test
    void cloudsAndGodRaysAreDisabledOnlyForNonEarth() {
        assertTrue(SkyEnvironment.cloudsAllowed(SkyEnvironment.EARTH));
        assertFalse(SkyEnvironment.cloudsAllowed(SkyEnvironment.NETHER));
        assertFalse(SkyEnvironment.cloudsAllowed(SkyEnvironment.END));

        assertTrue(SkyEnvironment.godRaysAllowed(SkyEnvironment.EARTH));
        assertFalse(SkyEnvironment.godRaysAllowed(SkyEnvironment.NETHER));
        assertFalse(SkyEnvironment.godRaysAllowed(SkyEnvironment.END));
    }

    @Test
    void earthWeatherPolicyPassesConfiguredValuesThrough() {
        assertTrue(SkyEnvironment.effectiveFogEnabled(SkyEnvironment.EARTH, true));
        assertFalse(SkyEnvironment.effectiveFogEnabled(SkyEnvironment.EARTH, false));
        assertEquals(0.0012f, SkyEnvironment.effectiveFogDensity(SkyEnvironment.EARTH, 0.0012f));
        assertEquals(0.012f, SkyEnvironment.effectiveFogFalloff(SkyEnvironment.EARTH, 0.012f));
        assertEquals(0.7f, SkyEnvironment.effectiveFogOcclusion(SkyEnvironment.EARTH, 0.7f));
        assertEquals(0.012f, SkyEnvironment.effectiveCaveDustDensity(SkyEnvironment.EARTH, true, 0.012f));
        assertEquals(0f, SkyEnvironment.effectiveCaveDustDensity(SkyEnvironment.EARTH, false, 0.012f));
        assertTrue(SkyEnvironment.needRoofHeightmap(SkyEnvironment.EARTH, true));
        assertFalse(SkyEnvironment.needRoofHeightmap(SkyEnvironment.EARTH, false));
    }

    @Test
    void netherForcesUniformCrimsonHazeWithoutRoofSuppressionOrCaveDust() {
        assertTrue(SkyEnvironment.effectiveFogEnabled(SkyEnvironment.NETHER, false));
        assertEquals(SkyEnvironment.NETHER_MIN_FOG_DENSITY,
                SkyEnvironment.effectiveFogDensity(SkyEnvironment.NETHER, 0.0001f));
        assertEquals(0.02f, SkyEnvironment.effectiveFogDensity(SkyEnvironment.NETHER, 0.02f));
        assertEquals(0f, SkyEnvironment.effectiveFogFalloff(SkyEnvironment.NETHER, 0.012f));
        assertEquals(0f, SkyEnvironment.effectiveFogOcclusion(SkyEnvironment.NETHER, 1f));
        assertEquals(0f, SkyEnvironment.effectiveCaveDustDensity(SkyEnvironment.NETHER, true, 0.012f));
        assertFalse(SkyEnvironment.needRoofHeightmap(SkyEnvironment.NETHER, true));
    }

    @Test
    void endDisablesFogCaveDustAndRoofHeightmap() {
        assertFalse(SkyEnvironment.effectiveFogEnabled(SkyEnvironment.END, true));
        assertEquals(0f, SkyEnvironment.effectiveFogDensity(SkyEnvironment.END, 0.05f));
        assertEquals(0f, SkyEnvironment.effectiveFogFalloff(SkyEnvironment.END, 0.012f));
        assertEquals(0f, SkyEnvironment.effectiveFogOcclusion(SkyEnvironment.END, 1f));
        assertEquals(0f, SkyEnvironment.effectiveCaveDustDensity(SkyEnvironment.END, true, 0.012f));
        assertFalse(SkyEnvironment.needRoofHeightmap(SkyEnvironment.END, true));
    }
}
