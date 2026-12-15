package dev.comfyfluffy.caustica.rt.weather;

import dev.comfyfluffy.caustica.rt.weather.WeatherSystem.Tuning;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class WeatherSystemTest {
    private static final float EPSILON = 1.0e-5f;
    private static final double CAMERA_Y = 100.0;
    private static final int SEA_LEVEL = 63;

    @BeforeEach
    @AfterEach
    void resetWeatherState() {
        WeatherSystem.resetState();
    }

    @Test
    void offModeClearsPrecipitationThunderAndSnow() {
        WeatherState state = compute("off", 1.0f, 1.0f, true);

        assertEquals(0.0f, state.precipitation());
        assertEquals(0.0f, state.thunder());
        assertFalse(state.snow());
    }

    @Test
    void vanillaModeMirrorsAndClampsTheClientLevelValues() {
        WeatherState state = compute("vanilla", 0.73f, 0.42f, false);
        assertEquals(0.73f, state.precipitation(), EPSILON);
        assertEquals(0.42f, state.thunder(), EPSILON);

        WeatherState clamped = compute("VANILLA", 1.5f, -0.2f, false);
        assertEquals(1.0f, clamped.precipitation());
        assertEquals(0.0f, clamped.thunder());
    }

    @Test
    void manualModeUsesConfiguredWeatherInsteadOfVanillaValues() {
        Tuning tuning = tuning().manual(0.8f, 0.35f).build();
        WeatherState state = compute("manual", 0.1f, 0.05f, false, tuning);

        assertEquals(0.8f, state.precipitation(), EPSILON);
        assertEquals(0.35f, state.thunder(), EPSILON);

        WeatherState clamped = compute("manual", 0.0f, 0.0f, false, tuning().manual(2.0f, -1.0f).build());
        assertEquals(1.0f, clamped.precipitation());
        assertEquals(0.0f, clamped.thunder());
    }

    @Test
    void unknownModeFallsBackToVanilla() {
        WeatherState state = compute("storm-front", 0.31f, 0.17f, false);

        assertEquals(0.31f, state.precipitation(), EPSILON);
        assertEquals(0.17f, state.thunder(), EPSILON);
    }

    @Test
    void dynamicModeIsDeterministicAndCombinesVanillaWeatherValues() {
        for (long ticks : new long[]{0L, 1L, 12_345L, 95_999L, 192_002L}) {
            WeatherState clearInputs = compute("dynamic", 0.0f, 0.0f, false, ticks, 7L,
                    0.0, CAMERA_Y, 0.0, SEA_LEVEL, Tuning.defaults());
            WeatherState stormInputs = compute("DYNAMIC", 1.0f, 1.0f, false, ticks, 7L,
                    0.0, CAMERA_Y, 0.0, SEA_LEVEL, Tuning.defaults());
            WeatherState repeated = compute("dynamic", 1.0f, 1.0f, false, ticks, 7L,
                    0.0, CAMERA_Y, 0.0, SEA_LEVEL, Tuning.defaults());

            assertEquals(stormInputs, repeated, "dynamic weather must stay deterministic");
            assertTrue(stormInputs.precipitation() >= 1.0f - EPSILON);
            assertTrue(stormInputs.thunder() >= 1.0f - EPSILON);
            assertTrue(stormInputs.precipitation() >= clearInputs.precipitation());
            assertTrue(stormInputs.thunder() >= clearInputs.thunder());
        }
    }

    @Test
    void dynamicModeKeepsItsCycleWhenTheServerIsClearButHonorsExplicitRain() {
        WeatherState clear = compute("dynamic", 0.0f, 0.0f, false, 0L, 11L,
                0.0, CAMERA_Y, 0.0, SEA_LEVEL, Tuning.defaults());
        WeatherState serverRain = compute("dynamic", 0.55f, 0.0f, false, 0L, 11L,
                0.0, CAMERA_Y, 0.0, SEA_LEVEL, Tuning.defaults());
        WeatherState serverThunder = compute("dynamic", 0.0f, 0.4f, false, 0L, 11L,
                0.0, CAMERA_Y, 0.0, SEA_LEVEL, Tuning.defaults());

        assertEquals(clear.precipitation(), compute("dynamic", 0.0f, 0.0f, false, 0L, 11L,
                0.0, CAMERA_Y, 0.0, SEA_LEVEL, Tuning.defaults()).precipitation(), EPSILON);
        assertTrue(serverRain.precipitation() >= 0.55f - EPSILON);
        assertTrue(serverThunder.thunder() >= 0.4f - EPSILON);
        assertTrue(serverThunder.precipitation() >= serverThunder.thunder() - EPSILON);
    }

    @Test
    void dynamicModeProducesABoundedStormCycle() {
        float minimumRain = 1.0f;
        float maximumRain = 0.0f;
        for (long ticks = 0; ticks < 96_000; ticks += 250) {
            WeatherState state = compute("dynamic", 0.0f, 0.0f, false, ticks, 19L,
                    0.0, CAMERA_Y, 0.0, SEA_LEVEL, Tuning.defaults());
            float rain = state.precipitation();
            float thunder = state.thunder();

            assertTrue(rain >= 0.0f && rain <= 1.0f);
            assertTrue(thunder >= 0.0f && thunder <= rain + EPSILON);
            minimumRain = Math.min(minimumRain, rain);
            maximumRain = Math.max(maximumRain, rain);
        }

        assertTrue(minimumRain <= 0.01f, "the cycle must contain clear weather");
        assertTrue(maximumRain >= 0.5f, "the cycle must contain a substantial storm");
    }

    @Test
    void dynamicModeUsesTheDimensionSeed() {
        boolean foundDifference = false;
        for (long ticks = 0; ticks < 96_000; ticks += 500) {
            WeatherState first = compute("dynamic", 0.0f, 0.0f, false, ticks, 1L,
                    0.0, CAMERA_Y, 0.0, SEA_LEVEL, Tuning.defaults());
            WeatherState second = compute("dynamic", 0.0f, 0.0f, false, ticks, 2L,
                    0.0, CAMERA_Y, 0.0, SEA_LEVEL, Tuning.defaults());
            if (!first.equals(second)) {
                foundDifference = true;
                break;
            }
        }

        assertTrue(foundDifference, "dimension identity must shift the storm cycle");
    }

    @Test
    void stormIncreasesCloudsAndFogWhileReducingSunTransmission() {
        WeatherState clear = compute("vanilla", 0.0f, 0.0f, false);
        WeatherState storm = compute("vanilla", 1.0f, 1.0f, false);

        assertTrue(storm.cloudCoverage() > clear.cloudCoverage());
        assertTrue(storm.cloudDensity() > clear.cloudDensity());
        assertTrue(storm.fogDensity() > clear.fogDensity());
        assertTrue(storm.fogDensity() - clear.fogDensity() <= 0.01f);
        assertTrue(storm.sunTransmittance() < clear.sunTransmittance());
        assertTrue(storm.cloudCoverage() <= 1.0f);
        assertTrue(storm.cloudDensity() <= 1.0f);
    }

    @Test
    void stormDarkensSunAndSkyEvenWhenVolumetricCloudsAreDisabled() {
        Tuning tuning = tuning()
                .clouds(false)
                .fog(false)
                .storm(0.90f, 0.80f)
                .build();
        WeatherState clear = compute("vanilla", 0.0f, 0.0f, false, tuning);
        WeatherState fullStorm = compute("vanilla", 1.0f, 1.0f, false, tuning);

        assertEquals(1.0f, clear.stormSunTransmittance(), EPSILON);
        assertEquals(1.0f, clear.stormSkyScale(), EPSILON);
        assertEquals(0.10f, fullStorm.stormSunTransmittance(), EPSILON);
        assertEquals(0.20f, fullStorm.stormSkyScale(), EPSILON);
        assertTrue(fullStorm.stormSunTransmittance() < clear.stormSunTransmittance());
        assertTrue(fullStorm.stormSkyScale() < clear.stormSkyScale());
    }

    @Test
    void stormDimmingIsMonotonicAndClamped() {
        float previousSun = 2.0f;
        float previousSky = 2.0f;
        for (int step = 0; step <= 20; step++) {
            float intensity = step / 20.0f;
            WeatherState state = compute("vanilla", intensity, intensity, false,
                    tuning().storm(0.85f, 0.72f).build());
            assertTrue(state.stormSunTransmittance() >= 0.15f - EPSILON);
            assertTrue(state.stormSkyScale() >= 0.28f - EPSILON);
            assertTrue(state.stormSunTransmittance() <= previousSun + EPSILON);
            assertTrue(state.stormSkyScale() <= previousSky + EPSILON);
            previousSun = state.stormSunTransmittance();
            previousSky = state.stormSkyScale();
        }
    }

    @Test
    void cloudAndFogTogglesAreIndependentAndZeroTheirEffectiveDensity() {
        WeatherState noClouds = compute("vanilla", 1.0f, 1.0f, false,
                tuning().clouds(false).build());
        assertFalse(noClouds.cloudsEnabled());
        assertTrue(noClouds.fogEnabled());
        assertEquals(0.0f, noClouds.cloudCoverage());
        assertEquals(0.0f, noClouds.cloudDensity());
        assertTrue(noClouds.fogDensity() > 0.0f);
        assertEquals(1.0f, noClouds.sunTransmittance());

        WeatherState noFog = compute("vanilla", 1.0f, 1.0f, false,
                tuning().fog(false).build());
        assertTrue(noFog.cloudsEnabled());
        assertFalse(noFog.fogEnabled());
        assertTrue(noFog.cloudCoverage() > 0.0f);
        assertTrue(noFog.cloudDensity() > 0.0f);
        assertEquals(0.0f, noFog.fogDensity());
        assertTrue(noFog.sunTransmittance() < 1.0f);
    }

    @Test
    void snowRequiresASnowyBiomeAndPositivePrecipitation() {
        assertTrue(compute("vanilla", 0.2f, 0.0f, true).snow());
        assertTrue(compute("vanilla", 0.0001f, 0.0f, true).snow());
        assertFalse(compute("vanilla", 0.0f, 1.0f, true).snow());
        assertFalse(compute("vanilla", 0.2f, 0.0f, false).snow());
        assertFalse(compute("off", 1.0f, 1.0f, true).snow());

        Tuning manual = tuning().manual(0.3f, 1.0f).build();
        assertTrue(compute("manual", 0.0f, 0.0f, true, manual).snow());
    }

    @Test
    void snowSuppressesRainStreaksAndWetness() {
        WeatherState snow = compute("vanilla", 0.8f, 0.2f, true);
        WeatherState rain = compute("vanilla", 0.8f, 0.2f, false);

        assertTrue(snow.snow());
        // Snow precipitation stays available so the composite can render snow particles, while the
        // rain-streak and water-film outputs remain suppressed.
        assertEquals(0.8f, snow.precipitation(), EPSILON);
        assertEquals(0.8f, snow.snowResidual(), EPSILON);
        assertEquals(0.0f, snow.rainIntensity());
        assertEquals(0.0f, snow.wetness());
        assertEquals(0.0f, snow.puddleCoverage());
        assertFalse(snow.rain().rainActive());
        assertFalse(snow.rain().wetnessActive());
        assertEquals(0.8f, rain.rainIntensity(), EPSILON);
        assertEquals(0.8f, rain.wetness(), EPSILON);
        assertEquals(0.0f, rain.snowResidual(), EPSILON);
        assertFalse(rain.snow());
    }

    @Test
    void wetnessBuildsAndDriesAtTheConfiguredLinearRates() {
        assertEquals(0.25f, WeatherSystem.stepWetness(0.0f, 1.0f, 2.5f, 10.0f, 90.0f),
                EPSILON);
        assertEquals(0.25f, WeatherSystem.stepWetness(1.0f, 0.0f, 7.5f, 10.0f, 10.0f),
                EPSILON);
        assertEquals(0.50f, WeatherSystem.stepWetness(0.25f, 1.0f, 2.5f, 10.0f, 90.0f),
                EPSILON);
        assertEquals(0.95f, WeatherSystem.stepWetness(1.0f, 0.0f, 0.5f, 10.0f, 10.0f),
                EPSILON);
        assertEquals(0.0f, WeatherSystem.stepWetness(0.0f, 1.0f, 0.0f, 10.0f, 90.0f),
                EPSILON);
        assertEquals(1.0f, WeatherSystem.stepWetness(0.0f, 1.0f, 100.0f, 10.0f, 90.0f),
                EPSILON);
    }

    @Test
    void rainAndWetnessTogglesAreIndependent() {
        Tuning streaksOnly = tuning().rainWetness(false).build();
        WeatherState dryRain = compute("vanilla", 0.7f, 0.0f, false, streaksOnly);
        assertEquals(0.7f, dryRain.rainIntensity(), EPSILON);
        assertEquals(0.0f, dryRain.wetness());
        assertEquals(0.0f, dryRain.puddleCoverage());

        Tuning wetnessOnly = tuning().realisticRain(false).build();
        WeatherState rainlessWetness = compute("vanilla", 0.7f, 0.0f, false, wetnessOnly);
        assertEquals(0.0f, rainlessWetness.rainIntensity());
        assertEquals(0.7f, rainlessWetness.wetness(), EPSILON);
        assertTrue(rainlessWetness.puddleCoverage() > 0.0f);

        Tuning bothOff = tuning().realisticRain(false).rainWetness(false).build();
        WeatherState none = compute("vanilla", 0.7f, 0.0f, false, bothOff);
        assertEquals(0.0f, none.rainIntensity());
        assertEquals(0.0f, none.wetness());
        assertEquals(0.0f, none.puddleCoverage());
    }

    @Test
    void puddleCoverageScalesWithWetnessAndConfiguredCoverage() {
        Tuning tuning = tuning().puddleCoverage(0.40f).build();
        WeatherState light = compute("vanilla", 0.25f, 0.0f, false, tuning);
        WeatherState heavy = compute("vanilla", 0.75f, 0.0f, false, tuning);

        assertEquals(0.10f, light.puddleCoverage(), EPSILON);
        assertEquals(0.30f, heavy.puddleCoverage(), EPSILON);
        assertTrue(heavy.puddleCoverage() > light.puddleCoverage());

        WeatherState noWetness = compute("vanilla", 1.0f, 0.0f, false,
                tuning().rainWetness(false).puddleCoverage(1.0f).build());
        assertEquals(0.0f, noWetness.puddleCoverage());
    }

    @Test
    void rainTimeAndPreviousTimeTrackWorldTicks() {
        WeatherState state = compute("vanilla", 0.5f, 0.0f, false, 12_345L, 0L,
                0.0, CAMERA_Y, 0.0, SEA_LEVEL, Tuning.defaults());

        assertEquals(617.25f, state.rainTime(), EPSILON);
        assertEquals(state.rainTime(), state.previousRainTime(), EPSILON);
    }

    @Test
    void rainConfigIsClamped() {
        Tuning tuning = tuning()
                .rain(-1.0f, 1_000.0f, 100.0f, -2.0f, 10.0f, 1.0e6f)
                .wetness(-1.0f, 0.0f, -10.0f, 0.0f, 2.0f, 2.0f)
                .build();

        assertEquals(0.0f, tuning.rainDensity());
        assertEquals(64.0f, tuning.rainSpeed());
        assertEquals(8.0f, tuning.rainStreakLength());
        assertEquals(0.0f, tuning.rainSplashStrength());
        assertEquals(1.0f, tuning.rainSplashRadius());
        assertEquals(128.0f, tuning.rainMaxDistance());
        assertEquals(0.0f, tuning.wetnessStrength());
        assertEquals(0.05f, tuning.wetnessRoughness());
        assertEquals(0.0f, tuning.wetnessBuildSeconds());
        assertEquals(1.0f, tuning.wetnessDrySeconds());
        assertEquals(1.0f, tuning.puddleCoverage());
        assertEquals(1.0f, tuning.puddleRippleStrength());
    }

    @Test
    void highCloudDeckUsesItsOwnCoverageHeightThicknessAndDetail() {
        Tuning defaults = Tuning.defaults();
        WeatherState state = compute("vanilla", 0.0f, 0.0f, false, defaults);

        assertTrue(state.highCloudsEnabled());
        assertEquals(defaults.highCloudCoverage(), state.highCloudCoverage(), EPSILON);
        assertEquals(defaults.highCloudDensity(), state.highCloudDensity(), EPSILON);
        assertEquals((float) (SEA_LEVEL + defaults.highCloudBaseAltitude() - CAMERA_Y),
                state.highCloudBaseRelative(), EPSILON);
        assertEquals(defaults.highCloudThickness(), state.highCloudThickness(), EPSILON);
        assertEquals(defaults.highCloudDetail(), state.highCloudDetailScale(), EPSILON);

        Tuning custom = tuning()
                .highClouds(true)
                .highCloud(0.80f, 0.60f, 400, 90.0f, 3.0f)
                .build();
        WeatherState customState = compute("vanilla", 0.0f, 0.0f, false, custom);
        assertEquals(0.80f, customState.highCloudCoverage(), EPSILON);
        assertEquals(0.60f, customState.highCloudDensity(), EPSILON);
        assertEquals((float) (SEA_LEVEL + 400 - CAMERA_Y), customState.highCloudBaseRelative(), EPSILON);
        assertEquals(90.0f, customState.highCloudThickness(), EPSILON);
        assertEquals(3.0f, customState.highCloudDetailScale(), EPSILON);
    }

    @Test
    void cloudMasterSwitchAndHighDeckSwitchComposeAsOneFeature() {
        Tuning noHigh = tuning().highClouds(false).build();
        WeatherState state = compute("vanilla", 0.5f, 0.2f, false, noHigh);
        assertFalse(state.highCloudsEnabled());
        assertEquals(0.0f, state.highCloudCoverage());
        assertEquals(0.0f, state.highCloudDensity());
        assertTrue(state.cloudCoverage() > 0.0f);

        Tuning masterOff = tuning().clouds(false).highClouds(true).build();
        WeatherState noClouds = compute("vanilla", 0.5f, 0.2f, false, masterOff);
        assertFalse(noClouds.cloudsEnabled());
        assertFalse(noClouds.highCloudsEnabled());
        assertEquals(0.0f, noClouds.cloudCoverage());
        assertEquals(0.0f, noClouds.highCloudCoverage());

        Tuning highOnly = tuning().cloudCoverage(0.0f).highCloud(0.8f, 0.6f, 640, 96.0f, 2.0f).build();
        WeatherState highOnlyState = compute("vanilla", 0.0f, 0.0f, false, highOnly);
        assertTrue(highOnlyState.cloudsEnabled());
        assertEquals(0.0f, highOnlyState.cloudCoverage());
        assertTrue(highOnlyState.highCloudsEnabled());
        assertTrue(highOnlyState.highCloudCoverage() > 0.0f);
    }

    @Test
    void highCloudsThickenDuringStormsWithoutChangingTheirConfiguredBase() {
        Tuning tuning = tuning().highCloud(0.20f, 0.20f, 300, 48.0f, 1.5f).build();
        WeatherState clear = compute("vanilla", 0.0f, 0.0f, false, tuning);
        WeatherState storm = compute("vanilla", 1.0f, 1.0f, false, tuning);

        assertTrue(storm.highCloudCoverage() > clear.highCloudCoverage());
        assertTrue(storm.highCloudDensity() > clear.highCloudDensity());
        assertEquals(clear.highCloudBaseRelative(), storm.highCloudBaseRelative(), EPSILON);
        assertEquals(clear.highCloudThickness(), storm.highCloudThickness(), EPSILON);
    }

    @Test
    void overlappingDeckAltitudesKeepTheHighDeckAboveTheLowDeckTop() {
        Tuning overlapping = tuning()
                .cloudCoverage(0.5f)
                .cloudDensity(0.5f)
                .cloudBase(128)
                .cloudThickness(64.0f)
                .highCloud(0.5f, 0.4f, 150, 40.0f, 1.5f)
                .build();
        WeatherState state = compute("vanilla", 0.0f, 0.0f, false, overlapping);

        assertEquals(state.cloudBaseRelative() + state.cloudThickness() + 2.0f,
                state.highCloudBaseRelative(), EPSILON);

        Tuning lowDeckOff = tuning()
                .cloudCoverage(0.0f)
                .cloudDensity(0.0f)
                .cloudBase(128)
                .cloudThickness(64.0f)
                .highCloud(0.5f, 0.4f, 150, 40.0f, 1.5f)
                .build();
        WeatherState highOnly = compute("vanilla", 0.0f, 0.0f, false, lowDeckOff);
        assertEquals((float) (SEA_LEVEL + 150 - CAMERA_Y), highOnly.highCloudBaseRelative(), EPSILON);
    }

    @Test
    void layerHeightsAreRelativeToTheCamera() {
        Tuning tuning = tuning().cloudBase(128).fogBase(-12).highCloud(0.3f, 0.3f, 320, 56.0f, 1.5f).build();
        WeatherState state = compute("vanilla", 0.0f, 0.0f, false, tuning);

        assertEquals((float) (SEA_LEVEL + 128 - CAMERA_Y), state.cloudBaseRelative());
        assertEquals((float) (SEA_LEVEL - 12 - CAMERA_Y), state.fogBaseRelative());
        assertEquals((float) (SEA_LEVEL + 320 - CAMERA_Y), state.highCloudBaseRelative());
    }

    @Test
    void windUsesConfiguredSpeedAndDirection() {
        WeatherState northeast = compute("vanilla", 0.0f, 0.0f, false,
                tuning().wind(10.0f, 45.0f).build());
        assertEquals(10.0f * Math.sin(Math.toRadians(45.0)), northeast.windX(), EPSILON);
        assertEquals(-10.0f * Math.cos(Math.toRadians(45.0)), northeast.windZ(), EPSILON);
        assertEquals(10.0f, Math.hypot(northeast.windX(), northeast.windZ()), EPSILON);

        WeatherState east = compute("vanilla", 0.0f, 0.0f, false,
                tuning().wind(7.0f, 90.0f).build());
        assertEquals(7.0f, east.windX(), EPSILON);
        assertEquals(0.0f, east.windZ(), EPSILON);

        WeatherState wrapped = compute("vanilla", 0.0f, 0.0f, false,
                tuning().wind(4.0f, 360.0f).build());
        assertEquals(0.0f, wrapped.windX(), EPSILON);
        assertEquals(-4.0f, wrapped.windZ(), EPSILON);
    }

    @Test
    void anchorUsesFloorModuloAcrossNegativeCoordinates() {
        WeatherState state = compute("vanilla", 0.0f, 0.0f, false, 0L, 0L,
                4_097.75, CAMERA_Y, -0.01, SEA_LEVEL, Tuning.defaults());

        assertEquals(1.0f, state.anchorX());
        assertEquals(4_095.0f, state.anchorZ());
    }

    @Test
    void animationTimeTracksWorldTicksAndNeverGoesNegative() {
        WeatherState state = compute("vanilla", 0.0f, 0.0f, false, 12_345L, 0L,
                0.0, CAMERA_Y, 0.0, SEA_LEVEL, Tuning.defaults());
        assertEquals(617.25f, state.animationSeconds(), EPSILON);

        WeatherState clamped = compute("vanilla", 0.0f, 0.0f, false, -40L, 0L,
                0.0, CAMERA_Y, 0.0, SEA_LEVEL, Tuning.defaults());
        assertEquals(0.0f, clamped.animationSeconds());
    }

    @Test
    void sunTransmittanceFollowsCloudOpticalDepth() {
        Tuning tuning = tuning()
                .cloudCoverage(0.5f)
                .cloudDensity(0.5f)
                .cloudThickness(100.0f)
                .cloudShadowStrength(1.0f)
                .highClouds(false)
                .build();
        WeatherState state = compute("vanilla", 0.0f, 0.0f, false, tuning);
        float expected = (float) Math.exp(-0.5 * 0.5 * 100.0 * 1.0 * 0.05);

        assertEquals(expected, state.sunTransmittance(), EPSILON);
        for (float rain = 0.0f; rain <= 1.0f; rain += 0.1f) {
            WeatherState storm = compute("vanilla", rain, rain, false, tuning);
            assertTrue(storm.sunTransmittance() >= 0.0f);
            assertTrue(storm.sunTransmittance() <= 1.0f);
        }

        Tuning noShadow = tuning()
                .cloudCoverage(0.5f)
                .cloudDensity(0.5f)
                .cloudThickness(100.0f)
                .cloudShadowStrength(0.0f)
                .highClouds(false)
                .build();
        assertEquals(1.0f, compute("vanilla", 0.0f, 0.0f, false, noShadow).sunTransmittance());
    }

    @Test
    void cloudShadowStrengthCapsTheBroadTransmittanceReduction() {
        Tuning tuning = tuning()
                .cloudCoverage(1.0f)
                .cloudDensity(1.0f)
                .cloudThickness(200.0f)
                .cloudShadowStrength(0.6f)
                .highClouds(false)
                .build();
        WeatherState state = compute("vanilla", 0.0f, 0.0f, false, tuning);
        float denseExpected = 1.0f - 0.6f * (1.0f - (float) Math.exp(-10.0f));
        assertEquals(denseExpected, state.sunTransmittance(), EPSILON);

        Tuning partial = tuning().cloudCoverage(0.5f).cloudDensity(0.5f)
                .cloudThickness(100.0f).cloudShadowStrength(0.6f).highClouds(false).build();
        float rawDepth = 0.5f * 0.5f * 100.0f * 0.05f;
        float expected = 1.0f - 0.6f * (1.0f - (float) Math.exp(-rawDepth));
        assertEquals(expected, compute("vanilla", 0.0f, 0.0f, false, partial).sunTransmittance(),
                EPSILON);
    }

    @Test
    void highCloudDeckContributesToBroadSunTransmittance() {
        Tuning tuning = tuning()
                .cloudCoverage(0.0f)
                .cloudDensity(0.0f)
                .highCloud(0.6f, 0.5f, 640, 80.0f, 1.0f)
                .cloudShadowStrength(1.0f)
                .build();
        WeatherState state = compute("vanilla", 0.0f, 0.0f, false, tuning);
        float expected = (float) Math.exp(-0.6 * 0.5 * 80.0 * 0.05);

        assertEquals(expected, state.sunTransmittance(), EPSILON);
        assertTrue(state.sunTransmittance() < 1.0f);
    }

    @Test
    void weatherStateClampsNonFiniteAndOutOfRangeValues() {
        WeatherState state = new WeatherState(
                true, true,
                -1.0f, 2.0f,
                Float.NaN, Float.POSITIVE_INFINITY,
                Float.NEGATIVE_INFINITY, Float.NaN,
                8_193.5f, -1.5f,
                -5.0f, 0.1f, -3, 99,
                1.0f, Float.NaN, -1.0f, 1.0e6f,
                2.0f, -1.0f, Float.NaN, Float.NaN, Float.NaN, 2.0f, false, 2.0f,
                8_193.5f, -1.5f,
                true, -1.0f, 2.0f, Float.NaN, -5.0f, 99.0f, 2.0f, -1.0f,
                new WeatherState.Rain(true, true, 2.0f, -1.0f, 2.0f, Float.NaN,
                        -5.0f, 99.0f, 100.0f, 100.0f, -1.0f, 9.0f, 1.0e6f,
                        2.0f, -1.0f, 2.0f),
                -1.0f, 2.0f, Float.NaN);

        assertEquals(0.0f, state.cloudCoverage());
        assertEquals(1.0f, state.cloudDensity());
        assertEquals(0.0f, state.cloudBaseRelative());
        assertEquals(16.0f, state.cloudThickness());
        assertEquals(0.0f, state.windX());
        assertEquals(0.0f, state.windZ());
        assertEquals(1.5f, state.windOffsetX());
        assertEquals(4_094.5f, state.windOffsetZ());
        assertEquals(0.0f, state.animationSeconds());
        assertEquals(0.25f, state.cloudDetailScale());
        assertEquals(8, state.cloudSteps());
        assertEquals(16, state.cloudLightSteps());
        assertEquals(0.1f, state.fogDensity());
        assertEquals(0.0f, state.fogBaseRelative());
        assertEquals(0.0f, state.fogFalloff());
        assertEquals(2_048.0f, state.fogMaxDistance());
        assertEquals(1.0f, state.precipitation());
        assertEquals(0.0f, state.thunder());
        assertEquals(0.0f, state.lightning());
        assertEquals(1.0f, state.lightningDirX());
        assertEquals(0.0f, state.lightningDirZ());
        assertEquals(1.0f, state.sunTransmittance());
        assertEquals(1.0f, state.snowResidual());
        assertEquals(1.5f, state.anchorX());
        assertEquals(4_094.5f, state.anchorZ());
        assertEquals(0.0f, state.highCloudCoverage());
        assertEquals(1.0f, state.highCloudDensity());
        assertEquals(0.0f, state.highCloudBaseRelative());
        assertEquals(8.0f, state.highCloudThickness());
        assertEquals(4.0f, state.highCloudDetailScale());
        assertEquals(1.0f, state.stormSunTransmittance());
        assertEquals(0.0f, state.stormSkyScale());
        assertEquals(1.0f, state.rainIntensity());
        assertEquals(0.0f, state.wetness());
        assertEquals(0.0f, state.puddleCoverage());
        assertEquals(0.0f, state.rainTime());
        assertEquals(0.0f, state.previousRainTime());
        assertEquals(2.0f, state.rainDensity());
        assertEquals(64.0f, state.rainSpeed());
        assertEquals(8.0f, state.rainStreakLength());
        assertEquals(0.0f, state.rainSplashStrength());
        assertEquals(1.0f, state.rainSplashRadius());
        assertEquals(128.0f, state.rainMaxDistance());
        assertEquals(1.0f, state.wetnessStrength());
        assertEquals(0.05f, state.wetnessRoughness());
        assertEquals(1.0f, state.puddleRippleStrength());
        assertEquals(0.0f, state.cumulusWeight(), EPSILON);
        assertEquals(1.0f, state.stratusWeight(), EPSILON);
        assertEquals(0.0f, state.cumulonimbusWeight(), EPSILON);
    }

    @Test
    void allModesStayFiniteAndBoundedForExtremeInputs() {
        String[] modes = {null, "off", "vanilla", "dynamic", "manual", "unknown"};
        float[] levels = {Float.NaN, Float.POSITIVE_INFINITY, -1.0f, 0.0f, 0.5f, 1.0f, 2.0f};
        long[] ticks = {Long.MIN_VALUE, -96_000L, -1L, 0L, 1L, 95_999L, Long.MAX_VALUE};
        double[] coordinates = {
                Double.NEGATIVE_INFINITY, -1.0e200, -4096.25, -0.5, 0.0,
                0.5, 4097.75, 1.0e200, Double.POSITIVE_INFINITY, Double.NaN};
        int[] seaLevels = {Integer.MIN_VALUE, -64, 0, 63, 320, Integer.MAX_VALUE};

        for (int index = 0; index < 240; index++) {
            String mode = modes[index % modes.length];
            float rain = levels[(index * 3 + 1) % levels.length];
            float thunder = levels[(index * 5 + 2) % levels.length];
            boolean snowy = (index & 1) == 0;
            long worldTicks = ticks[(index * 7 + 3) % ticks.length];
            long seed = (index * 2_654_435_761L) ^ ticks[(index * 11 + 5) % ticks.length];
            double camX = coordinates[(index * 13 + 7) % coordinates.length];
            double camY = coordinates[(index * 17 + 11) % coordinates.length];
            double camZ = coordinates[(index * 19 + 13) % coordinates.length];
            int seaLevel = seaLevels[(index * 23 + 17) % seaLevels.length];

            WeatherState state = WeatherSystem.compute(mode, rain, thunder, snowy, worldTicks, seed,
                    camX, camY, camZ, seaLevel, Tuning.defaults());
            assertValidState(state);
        }
    }

    @Test
    void windAdvectionAndTimesWrapInDoublePrecisionForLongWorldTime() {
        Tuning tuning = tuning().wind(10.0f, 45.0f).build();
        long ticks = 20_000_000_600L;
        WeatherState state = compute("vanilla", 0.0f, 0.0f, false, ticks, 0L,
                0.0, CAMERA_Y, 0.0, SEA_LEVEL, tuning);
        double seconds = ticks / 20.0;
        double rawX = (double) state.windX() * seconds;
        double rawZ = (double) state.windZ() * seconds;
        float expectedFractionalX = (float) (rawX - Math.floor(rawX / 4096.0) * 4096.0);
        float expectedFractionalZ = (float) (rawZ - Math.floor(rawZ / 4096.0) * 4096.0);
        // The legacy path multiplies wind by an f32-truncated timestamp; at this timestamp its ULP is
        // 8 seconds, so the old offset diverges by tens of blocks from the double-precision wrap.
        float legacySeconds = (float) seconds;
        float legacyOffsetX = WeatherSystem.wrapPeriod(
                (double) state.windX() * (double) legacySeconds, 4096.0);

        assertEquals(expectedFractionalX, state.windOffsetX(), 0.01f);
        assertEquals(expectedFractionalZ, state.windOffsetZ(), 0.01f);
        assertTrue(Math.abs(legacyOffsetX - state.windOffsetX()) > 1.0f,
                "double-precision wrap must avoid the f32 time quantization present in the legacy path");
        assertTrue(state.windOffsetX() >= 0.0f && state.windOffsetX() < 4096.0f);
        assertTrue(state.windOffsetZ() >= 0.0f && state.windOffsetZ() < 4096.0f);
        assertTrue(state.animationSeconds() >= 0.0f
                && state.animationSeconds() < (float) (2000.0 * Math.PI));
        assertTrue(state.rainTime() >= 0.0f && state.rainTime() < 16_384.0f);

        WeatherState legacy = compute("vanilla", 0.0f, 0.0f, false, ticks, 0L,
                0.0, CAMERA_Y, 0.0, SEA_LEVEL, tuning().wind(10.0f, 45.0f).precisionWrap(false).build());
        assertTrue(Math.abs(legacy.windOffsetX() - state.windOffsetX()) > 1.0f,
                "disabling precision wrap must reproduce legacy f32 advection quantization");
        assertEquals((float) seconds, legacy.animationSeconds(), 1.0f);
    }

    @Test
    void cloudAnimationWrapKeepsEvolutionContinuous() {
        Tuning tuning = tuning().wind(10.0f, 45.0f).build();
        long periodTicks = (long) Math.floor(2000.0 * Math.PI * 20.0);
        WeatherState before = compute("vanilla", 0.0f, 0.0f, false, periodTicks - 1L, 0L,
                0.0, CAMERA_Y, 0.0, SEA_LEVEL, tuning);
        WeatherState after = compute("vanilla", 0.0f, 0.0f, false, periodTicks + 1L, 0L,
                0.0, CAMERA_Y, 0.0, SEA_LEVEL, tuning);

        assertTrue(before.animationSeconds() > after.animationSeconds(),
                "animation time must wrap at the configured period");
        double lowBefore = Math.sin(before.animationSeconds() * 0.013) * 0.55
                + Math.sin(before.animationSeconds() * 0.031 + 1.7) * 0.25;
        double lowAfter = Math.sin(after.animationSeconds() * 0.013) * 0.55
                + Math.sin(after.animationSeconds() * 0.031 + 1.7) * 0.25;
        assertEquals(lowBefore, lowAfter, 0.01);
        double highBefore = Math.sin(before.animationSeconds() * 0.009 + 0.7) * 0.45
                + Math.sin(before.animationSeconds() * 0.023 + 2.1) * 0.20;
        double highAfter = Math.sin(after.animationSeconds() * 0.009 + 0.7) * 0.45
                + Math.sin(after.animationSeconds() * 0.023 + 2.1) * 0.20;
        assertEquals(highBefore, highAfter, 0.01);
    }

    @Test
    void lightningFlashesDuringThunderAndRespectsStrengthAndToggle() {
        float maxIntensity = 0.0f;
        float maxDoubleStrength = 0.0f;
        int activeSamples = 0;
        int totalSamples = 0;
        for (int step = 0; step < 1500; step++) {
            double seconds = step * 0.02;
            var first = WeatherSystem.lightningAt(seconds, 1.0f, 12345L, 1.0f);
            var repeated = WeatherSystem.lightningAt(seconds, 1.0f, 12345L, 1.0f);
            var doubled = WeatherSystem.lightningAt(seconds, 1.0f, 12345L, 2.0f);
            assertEquals(first, repeated, "lightning must be deterministic");
            totalSamples++;
            if (first.intensity() > 0.0f) {
                activeSamples++;
            }
            maxIntensity = Math.max(maxIntensity, first.intensity());
            maxDoubleStrength = Math.max(maxDoubleStrength, doubled.intensity());
            assertTrue(first.intensity() >= 0.0f && first.intensity() <= 1.0f + EPSILON);
            assertTrue(doubled.intensity() <= 2.0f + EPSILON);
            assertEquals(1.0, Math.hypot(first.dirX(), first.dirZ()), 1.0e-3);
        }
        assertTrue(maxIntensity > 0.5f, "thunderstorm must produce a visible flash");
        assertTrue(maxDoubleStrength > 1.0f, "strength 2 must scale flash intensity above 1");
        assertTrue(activeSamples > totalSamples / 10, "flashes must recur regularly during thunder");

        assertEquals(0.0f, WeatherSystem.lightningAt(1.0, 0.0f, 12345L, 1.0f).intensity());
        assertEquals(0.0f, WeatherSystem.lightningAt(1.0, 1.0f, 12345L, 0.0f).intensity());

        Tuning enabled = tuning().manual(0.0f, 1.0f).lightning(true, 1.0f).build();
        Tuning disabled = tuning().manual(0.0f, 1.0f).lightning(false, 1.0f).build();
        boolean sawEnabledFlash = false;
        for (long tick = 0; tick < 800L; tick += 2L) {
            WeatherState on = compute("manual", 0.0f, 0.0f, false, tick, 0L,
                    0.0, CAMERA_Y, 0.0, SEA_LEVEL, enabled);
            WeatherState off = compute("manual", 0.0f, 0.0f, false, tick, 0L,
                    0.0, CAMERA_Y, 0.0, SEA_LEVEL, disabled);
            assertEquals(0.0f, off.lightning());
            sawEnabledFlash |= on.lightning() > 0.0f;
        }
        assertTrue(sawEnabledFlash, "enabled lightning config must emit flashes during manual thunder");
    }

    @Test
    void cloudSmoothingEasesCoverageDensityAndWeightsWithoutJumping() {
        Tuning tuning = tuning()
                .weatherTransition(0.0f)
                .cloudCoverage(0.30f)
                .cloudDensity(0.40f)
                .highCloud(0.20f, 0.25f, 320, 56.0f, 1.7f)
                .cloudType(0)
                .cloudSmoothTransitions(true)
                .cloudTransitionSeconds(20.0f)
                .build();
        long now = 1_000_000_000L;
        WeatherState clear = sampleState("vanilla", 0.0f, 0.0f, now, tuning);
        assertEquals(0.30f, clear.cloudCoverage(), EPSILON);
        assertEquals(0.40f, clear.cloudDensity(), EPSILON);
        assertEquals(0.20f, clear.highCloudCoverage(), EPSILON);
        assertEquals(0.25f, clear.highCloudDensity(), EPSILON);
        assertEquals(1.0f, clear.cumulusWeight(), EPSILON);
        assertEquals(0.0f, clear.stratusWeight(), EPSILON);
        assertEquals(0.0f, clear.cumulonimbusWeight(), EPSILON);

        now += 100_000_000L;
        WeatherState early = sampleState("vanilla", 1.0f, 0.8f, now, tuning);
        float targetCoverage = Math.clamp(0.30f + 0.38f + 0.16f * 0.8f, 0.0f, 1.0f);
        float targetDensity = Math.clamp(0.40f + 0.12f + 0.18f * 0.8f, 0.0f, 1.0f);
        float targetHighCoverage = Math.clamp(0.20f + 0.12f + 0.05f * 0.8f, 0.0f, 1.0f);
        float targetHighDensity = Math.clamp(0.25f + 0.04f + 0.06f * 0.8f, 0.0f, 1.0f);
        float alpha = (float) (1.0 - Math.exp(-3.0 * 0.1 / 20.0));
        assertEquals(0.30f + (targetCoverage - 0.30f) * alpha, early.cloudCoverage(), 1.0e-4f);
        assertEquals(0.40f + (targetDensity - 0.40f) * alpha, early.cloudDensity(), 1.0e-4f);
        assertEquals(0.20f + (targetHighCoverage - 0.20f) * alpha, early.highCloudCoverage(), 1.0e-4f);
        assertEquals(0.25f + (targetHighDensity - 0.25f) * alpha, early.highCloudDensity(), 1.0e-4f);
        assertEquals(1.0f - alpha, early.cumulusWeight(), 1.0e-4f);
        assertEquals(0.0f, early.stratusWeight(), EPSILON);
        assertEquals(alpha, early.cumulonimbusWeight(), 1.0e-4f);
        assertTrue(targetCoverage - early.cloudCoverage() > 0.2f,
                "one frame must not jump straight to the storm target");
        assertTrue(early.cumulusWeight() > 0.9f);
        assertTrue(early.cumulonimbusWeight() > 0.0f);
    }

    @Test
    void cloudSmoothingConvergesToTargets() {
        Tuning tuning = tuning()
                .weatherTransition(0.0f)
                .cloudCoverage(0.30f)
                .cloudDensity(0.40f)
                .highCloud(0.20f, 0.25f, 320, 56.0f, 1.7f)
                .cloudType(0)
                .cloudSmoothTransitions(true)
                .cloudTransitionSeconds(4.0f)
                .build();
        long now = 1_000_000_000L;
        sampleState("vanilla", 0.0f, 0.0f, now, tuning);
        float targetCoverage = Math.clamp(0.30f + 0.38f + 0.16f * 0.8f, 0.0f, 1.0f);
        float targetDensity = Math.clamp(0.40f + 0.12f + 0.18f * 0.8f, 0.0f, 1.0f);
        float targetHighCoverage = Math.clamp(0.20f + 0.12f + 0.05f * 0.8f, 0.0f, 1.0f);
        float targetHighDensity = Math.clamp(0.25f + 0.04f + 0.06f * 0.8f, 0.0f, 1.0f);
        WeatherState mid = null;
        WeatherState settled = null;
        for (int step = 0; step < 200; step++) {
            now += 100_000_000L;
            WeatherState state = sampleState("vanilla", 1.0f, 0.8f, now, tuning);
            if (step == 10) {
                mid = state;
            }
            settled = state;
        }
        assertTrue(mid.cumulusWeight() > 0.0f && mid.cumulusWeight() < 1.0f);
        assertTrue(mid.cumulonimbusWeight() > 0.0f && mid.cumulonimbusWeight() < 1.0f);
        assertEquals(1.0f, mid.cumulusWeight() + mid.stratusWeight() + mid.cumulonimbusWeight(),
                EPSILON);
        assertEquals(targetCoverage, settled.cloudCoverage(), 1.0e-4f);
        assertEquals(targetDensity, settled.cloudDensity(), 1.0e-4f);
        assertEquals(targetHighCoverage, settled.highCloudCoverage(), 1.0e-4f);
        assertEquals(targetHighDensity, settled.highCloudDensity(), 1.0e-4f);
        assertEquals(0.0f, settled.cumulusWeight(), 1.0e-4f);
        assertEquals(0.0f, settled.stratusWeight(), 1.0e-4f);
        assertEquals(1.0f, settled.cumulonimbusWeight(), 1.0e-4f);
    }

    @Test
    void explicitCloudTypeChangeEasesBetweenWeights() {
        Tuning cumulus = tuning().weatherTransition(0.0f).cloudType(1)
                .cloudSmoothTransitions(true).cloudTransitionSeconds(4.0f).build();
        Tuning stratus = tuning().weatherTransition(0.0f).cloudType(2)
                .cloudSmoothTransitions(true).cloudTransitionSeconds(4.0f).build();
        Tuning cumulonimbus = tuning().weatherTransition(0.0f).cloudType(3)
                .cloudSmoothTransitions(true).cloudTransitionSeconds(4.0f).build();
        long now = 1_000_000_000L;
        WeatherState initial = sampleState("vanilla", 0.0f, 0.0f, now, cumulus);
        assertEquals(1.0f, initial.cumulusWeight(), EPSILON);

        now += 250_000_000L;
        WeatherState blending = sampleState("vanilla", 0.0f, 0.0f, now, stratus);
        float expected = (float) (1.0 - Math.exp(-3.0 * 0.25 / 4.0));
        assertEquals(1.0f - expected, blending.cumulusWeight(), 1.0e-4f);
        assertEquals(expected, blending.stratusWeight(), 1.0e-4f);
        assertEquals(0.0f, blending.cumulonimbusWeight(), EPSILON);
        for (int step = 0; step < 200; step++) {
            now += 100_000_000L;
            blending = sampleState("vanilla", 0.0f, 0.0f, now, stratus);
        }
        assertEquals(0.0f, blending.cumulusWeight(), 1.0e-4f);
        assertEquals(1.0f, blending.stratusWeight(), 1.0e-4f);

        now += 250_000_000L;
        WeatherState toCumulonimbus = sampleState("vanilla", 0.0f, 0.0f, now, cumulonimbus);
        assertTrue(toCumulonimbus.stratusWeight() > 0.0f && toCumulonimbus.stratusWeight() < 1.0f);
        assertTrue(toCumulonimbus.cumulonimbusWeight() > 0.0f
                && toCumulonimbus.cumulonimbusWeight() < 1.0f);
        assertEquals(1.0f, toCumulonimbus.cumulusWeight() + toCumulonimbus.stratusWeight()
                + toCumulonimbus.cumulonimbusWeight(), EPSILON);
    }

    @Test
    void cloudSmoothingDisabledSnapsImmediately() {
        Tuning tuning = tuning().weatherTransition(0.0f).cloudType(2)
                .cloudSmoothTransitions(false).cloudTransitionSeconds(20.0f).build();
        long now = 1_000_000_000L;
        WeatherState clear = sampleState("vanilla", 0.0f, 0.0f, now, tuning);
        assertEquals(1.0f, clear.stratusWeight(), EPSILON);
        assertEquals(0.0f, clear.cumulusWeight(), EPSILON);

        now += 100_000_000L;
        WeatherState storm = sampleState("vanilla", 1.0f, 0.8f, now, tuning);
        assertEquals(1.0f, storm.stratusWeight(), EPSILON);
        assertEquals(Math.clamp(tuning.cloudCoverage() + 0.38f + 0.16f * 0.8f, 0.0f, 1.0f),
                storm.cloudCoverage(), EPSILON);
        assertEquals(Math.clamp(tuning.cloudDensity() + 0.12f + 0.18f * 0.8f, 0.0f, 1.0f),
                storm.cloudDensity(), EPSILON);

        Tuning zero = tuning().weatherTransition(0.0f).cloudType(1)
                .cloudSmoothTransitions(true).cloudTransitionSeconds(0.0f).build();
        WeatherSystem.resetState();
        now = 1_000_000_000L;
        sampleState("vanilla", 0.0f, 0.0f, now, zero);
        now += 100_000_000L;
        WeatherState jumped = sampleState("vanilla", 1.0f, 0.8f, now, zero);
        assertEquals(1.0f, jumped.cumulusWeight(), EPSILON);
    }

    @Test
    void dimensionChangeSnapsCloudSmoothing() {
        Tuning tuning = tuning().weatherTransition(0.0f).cloudType(1)
                .cloudSmoothTransitions(true).cloudTransitionSeconds(20.0f).build();
        long now = 1_000_000_000L;
        WeatherState first = WeatherSystem.sampleState("vanilla", 0.0f, 0.0f, false, 0L, 1,
                0.0, CAMERA_Y, 0.0, SEA_LEVEL, 0.0f, now, tuning);
        assertEquals(1.0f, first.cumulusWeight(), EPSILON);

        now += 100_000_000L;
        Tuning stratus = tuning().weatherTransition(0.0f).cloudType(2)
                .cloudSmoothTransitions(true).cloudTransitionSeconds(20.0f).build();
        WeatherState second = WeatherSystem.sampleState("vanilla", 1.0f, 0.8f, false, 0L, 2,
                0.0, CAMERA_Y, 0.0, SEA_LEVEL, 0.0f, now, stratus);
        assertEquals(1.0f, second.stratusWeight(), EPSILON);
        assertEquals(0.0f, second.cumulusWeight(), EPSILON);
    }

    @Test
    void computeProducesOneHotWeightsForConfiguredAndAutoCloudTypes() {
        Tuning auto = tuning().cloudType(0).build();
        WeatherState clear = compute("vanilla", 0.0f, 0.0f, false, auto);
        assertEquals(1.0f, clear.cumulusWeight(), EPSILON);
        assertEquals(0.0f, clear.stratusWeight(), EPSILON);
        assertEquals(0.0f, clear.cumulonimbusWeight(), EPSILON);

        WeatherState stratusStorm = compute("vanilla", 0.3f, 0.3f, false, auto);
        assertEquals(0.0f, stratusStorm.cumulusWeight(), EPSILON);
        assertEquals(1.0f, stratusStorm.stratusWeight(), EPSILON);
        assertEquals(0.0f, stratusStorm.cumulonimbusWeight(), EPSILON);

        WeatherState cbmStorm = compute("vanilla", 1.0f, 0.8f, false, auto);
        assertEquals(0.0f, cbmStorm.cumulusWeight(), EPSILON);
        assertEquals(0.0f, cbmStorm.stratusWeight(), EPSILON);
        assertEquals(1.0f, cbmStorm.cumulonimbusWeight(), EPSILON);

        Tuning explicit = tuning().cloudType(2).build();
        WeatherState explicitState = compute("vanilla", 1.0f, 1.0f, false, explicit);
        assertEquals(0.0f, explicitState.cumulusWeight(), EPSILON);
        assertEquals(1.0f, explicitState.stratusWeight(), EPSILON);
        assertEquals(0.0f, explicitState.cumulonimbusWeight(), EPSILON);
        assertEquals(explicitState, compute("vanilla", 1.0f, 1.0f, false, explicit));
    }

    @Test
    void cloudTransitionConfigIsClamped() {
        Tuning low = tuning().cloudTransitionSeconds(-5.0f).cloudType(-1).build();
        assertEquals(0.0f, low.cloudTransitionSeconds(), EPSILON);
        assertEquals(0, low.cloudType());
        Tuning high = tuning().cloudTransitionSeconds(500.0f).cloudType(9).build();
        assertEquals(120.0f, high.cloudTransitionSeconds(), EPSILON);
        assertEquals(3, high.cloudType());
    }

    private static WeatherState compute(String mode, float rain, float thunder, boolean snow) {
        return compute(mode, rain, thunder, snow, Tuning.defaults());
    }

    private static WeatherState compute(String mode, float rain, float thunder, boolean snow, Tuning tuning) {
        return compute(mode, rain, thunder, snow, 0L, 0L,
                0.0, CAMERA_Y, 0.0, SEA_LEVEL, tuning);
    }

    private static WeatherState compute(
            String mode,
            float rain,
            float thunder,
            boolean snow,
            long worldTicks,
            long dimensionSeed,
            double camX,
            double camY,
            double camZ,
            int seaLevel,
            Tuning tuning) {
        return WeatherSystem.compute(mode, rain, thunder, snow, worldTicks, dimensionSeed,
                camX, camY, camZ, seaLevel, tuning);
    }

    private static void assertValidState(WeatherState state) {
        assertTrue(state.cloudCoverage() >= 0.0f && state.cloudCoverage() <= 1.0f);
        assertTrue(state.cloudDensity() >= 0.0f && state.cloudDensity() <= 1.0f);
        assertTrue(Float.isFinite(state.cloudBaseRelative()));
        assertTrue(state.cloudThickness() >= 16.0f && state.cloudThickness() <= 256.0f);
        assertTrue(Float.isFinite(state.windX()));
        assertTrue(Float.isFinite(state.windZ()));
        assertTrue(state.windOffsetX() >= 0.0f && state.windOffsetX() < 4096.0f);
        assertTrue(state.windOffsetZ() >= 0.0f && state.windOffsetZ() < 4096.0f);
        assertTrue(Float.isFinite(state.animationSeconds()) && state.animationSeconds() >= 0.0f);
        assertTrue(state.cloudDetailScale() >= 0.25f && state.cloudDetailScale() <= 4.0f);
        assertTrue(state.cloudSteps() >= 8 && state.cloudSteps() <= 64);
        assertTrue(state.cloudLightSteps() >= 0 && state.cloudLightSteps() <= 16);
        assertTrue(state.fogDensity() >= 0.0f && state.fogDensity() <= 0.1f);
        assertTrue(Float.isFinite(state.fogBaseRelative()));
        assertTrue(state.fogFalloff() >= 0.0f && state.fogFalloff() <= 0.1f);
        assertTrue(state.fogMaxDistance() >= 32.0f && state.fogMaxDistance() <= 2048.0f);
        assertTrue(state.precipitation() >= 0.0f && state.precipitation() <= 1.0f);
        assertTrue(state.thunder() >= 0.0f && state.thunder() <= 1.0f);
        assertTrue(state.lightning() >= 0.0f && state.lightning() <= 2.0f);
        assertTrue(Float.isFinite(state.lightningDirX()));
        assertTrue(Float.isFinite(state.lightningDirZ()));
        assertTrue(Math.abs(Math.hypot(state.lightningDirX(), state.lightningDirZ()) - 1.0) < 1.0e-3);
        assertTrue(state.sunTransmittance() >= 0.0f && state.sunTransmittance() <= 1.0f);
        assertTrue(state.snowResidual() >= 0.0f && state.snowResidual() <= 1.0f);
        assertTrue(state.anchorX() >= 0.0f && state.anchorX() < 4096.0f);
        assertTrue(state.anchorZ() >= 0.0f && state.anchorZ() < 4096.0f);
        assertTrue(state.highCloudCoverage() >= 0.0f && state.highCloudCoverage() <= 1.0f);
        assertTrue(state.highCloudDensity() >= 0.0f && state.highCloudDensity() <= 1.0f);
        assertTrue(Float.isFinite(state.highCloudBaseRelative()));
        assertTrue(state.highCloudThickness() >= 8.0f && state.highCloudThickness() <= 128.0f);
        assertTrue(state.highCloudDetailScale() >= 0.25f && state.highCloudDetailScale() <= 4.0f);
        assertTrue(state.stormSunTransmittance() >= 0.0f && state.stormSunTransmittance() <= 1.0f);
        assertTrue(state.stormSkyScale() >= 0.0f && state.stormSkyScale() <= 1.0f);
        assertTrue(state.rainIntensity() >= 0.0f && state.rainIntensity() <= 1.0f);
        assertTrue(state.wetness() >= 0.0f && state.wetness() <= 1.0f);
        assertTrue(state.puddleCoverage() >= 0.0f && state.puddleCoverage() <= 1.0f);
        assertTrue(state.puddleCoverage() <= state.wetness() + EPSILON);
        assertTrue(Float.isFinite(state.rainTime()) && state.rainTime() >= 0.0f);
        assertTrue(Float.isFinite(state.previousRainTime())
                && state.previousRainTime() >= 0.0f
                && state.previousRainTime() <= state.rainTime());
        assertTrue(state.rainDensity() >= 0.0f && state.rainDensity() <= 2.0f);
        assertTrue(state.rainSpeed() >= 4.0f && state.rainSpeed() <= 64.0f);
        assertTrue(state.rainStreakLength() >= 0.1f && state.rainStreakLength() <= 8.0f);
        assertTrue(state.rainSplashStrength() >= 0.0f && state.rainSplashStrength() <= 1.0f);
        assertTrue(state.rainSplashRadius() >= 0.05f && state.rainSplashRadius() <= 1.0f);
        assertTrue(state.rainMaxDistance() >= 8.0f && state.rainMaxDistance() <= 128.0f);
        assertTrue(state.wetnessStrength() >= 0.0f && state.wetnessStrength() <= 1.0f);
        assertTrue(state.wetnessRoughness() >= 0.05f && state.wetnessRoughness() <= 1.0f);
        assertTrue(state.puddleRippleStrength() >= 0.0f
                && state.puddleRippleStrength() <= 1.0f);
        assertTrue(state.cumulusWeight() >= 0.0f && state.cumulusWeight() <= 1.0f);
        assertTrue(state.stratusWeight() >= 0.0f && state.stratusWeight() <= 1.0f);
        assertTrue(state.cumulonimbusWeight() >= 0.0f && state.cumulonimbusWeight() <= 1.0f);
        assertEquals(1.0f, state.cumulusWeight() + state.stratusWeight() + state.cumulonimbusWeight(),
                1.0e-4f);
    }

    private static WeatherState sampleState(
            String mode, float rain, float thunder, long nowNanos, Tuning tuning) {
        return WeatherSystem.sampleState(mode, rain, thunder, false, 0L, 7,
                0.0, CAMERA_Y, 0.0, SEA_LEVEL, 0.0f, nowNanos, tuning);
    }

    private static TuningBuilder tuning() {
        return new TuningBuilder();
    }

    private static final class TuningBuilder {
        private float manualRain;
        private float manualThunder;
        private boolean cloudsEnabled = true;
        private float cloudCoverage = 0.45f;
        private float cloudDensity = 0.55f;
        private int cloudBaseAltitude = 128;
        private float cloudThickness = 64.0f;
        private float cloudShadowStrength = 0.65f;
        private float windSpeed = 10.0f;
        private float windDirection = 45.0f;
        private boolean fogEnabled = true;
        private float fogDensity = 0.0012f;
        private int fogBaseAltitude;
        private float fogFalloff = 0.012f;
        private float fogMaxDistance = 512.0f;
        private boolean highCloudsEnabled = true;
        private float highCloudCoverage = 0.28f;
        private float highCloudDensity = 0.32f;
        private int highCloudBaseAltitude = 320;
        private float highCloudThickness = 56.0f;
        private float highCloudDetail = 1.7f;
        private float stormLightStrength = 0.85f;
        private float stormSkyDarkening = 0.72f;
        private boolean realisticRainEnabled = true;
        private boolean rainWetnessEnabled = true;
        private float rainDensity = 1.0f;
        private float rainSpeed = 18.0f;
        private float rainStreakLength = 1.5f;
        private float rainSplashStrength = 0.5f;
        private float rainSplashRadius = 0.35f;
        private float rainMaxDistance = 64.0f;
        private float wetnessStrength = 0.8f;
        private float wetnessRoughness = 0.35f;
        private float wetnessBuildSeconds = 3.0f;
        private float wetnessDrySeconds = 90.0f;
        private float puddleCoverage = 0.35f;
        private float puddleRippleStrength = 0.5f;
        private boolean precisionWrap = true;
        private boolean lightningEnabled = true;
        private float lightningStrength = 1.0f;
        private int cloudType = 0;
        private boolean cloudSmoothTransitions = true;
        private float cloudTransitionSeconds = 20.0f;
        private float transitionSeconds = 2.0f;

        private TuningBuilder manual(float rain, float thunder) {
            this.manualRain = rain;
            this.manualThunder = thunder;
            return this;
        }

        private TuningBuilder clouds(boolean enabled) {
            this.cloudsEnabled = enabled;
            return this;
        }

        private TuningBuilder cloudCoverage(float coverage) {
            this.cloudCoverage = coverage;
            return this;
        }

        private TuningBuilder cloudDensity(float density) {
            this.cloudDensity = density;
            return this;
        }

        private TuningBuilder cloudBase(int altitude) {
            this.cloudBaseAltitude = altitude;
            return this;
        }

        private TuningBuilder cloudThickness(float thickness) {
            this.cloudThickness = thickness;
            return this;
        }

        private TuningBuilder cloudShadowStrength(float strength) {
            this.cloudShadowStrength = strength;
            return this;
        }

        private TuningBuilder wind(float speed, float direction) {
            this.windSpeed = speed;
            this.windDirection = direction;
            return this;
        }

        private TuningBuilder fog(boolean enabled) {
            this.fogEnabled = enabled;
            return this;
        }

        private TuningBuilder fogBase(int altitude) {
            this.fogBaseAltitude = altitude;
            return this;
        }

        private TuningBuilder highClouds(boolean enabled) {
            this.highCloudsEnabled = enabled;
            return this;
        }

        private TuningBuilder highCloud(float coverage, float density, int baseAltitude,
                                        float thickness, float detail) {
            this.highCloudCoverage = coverage;
            this.highCloudDensity = density;
            this.highCloudBaseAltitude = baseAltitude;
            this.highCloudThickness = thickness;
            this.highCloudDetail = detail;
            return this;
        }

        private TuningBuilder storm(float lightStrength, float skyDarkening) {
            this.stormLightStrength = lightStrength;
            this.stormSkyDarkening = skyDarkening;
            return this;
        }

        private TuningBuilder realisticRain(boolean enabled) {
            this.realisticRainEnabled = enabled;
            return this;
        }

        private TuningBuilder rainWetness(boolean enabled) {
            this.rainWetnessEnabled = enabled;
            return this;
        }

        private TuningBuilder rain(float density, float speed, float streakLength,
                                   float splashStrength, float splashRadius, float maxDistance) {
            this.rainDensity = density;
            this.rainSpeed = speed;
            this.rainStreakLength = streakLength;
            this.rainSplashStrength = splashStrength;
            this.rainSplashRadius = splashRadius;
            this.rainMaxDistance = maxDistance;
            return this;
        }

        private TuningBuilder wetness(float strength, float roughness, float buildSeconds,
                                      float drySeconds, float puddleCoverage,
                                      float puddleRippleStrength) {
            this.wetnessStrength = strength;
            this.wetnessRoughness = roughness;
            this.wetnessBuildSeconds = buildSeconds;
            this.wetnessDrySeconds = drySeconds;
            this.puddleCoverage = puddleCoverage;
            this.puddleRippleStrength = puddleRippleStrength;
            return this;
        }

        private TuningBuilder puddleCoverage(float coverage) {
            this.puddleCoverage = coverage;
            return this;
        }

        private TuningBuilder precisionWrap(boolean enabled) {
            this.precisionWrap = enabled;
            return this;
        }

        private TuningBuilder lightning(boolean enabled, float strength) {
            this.lightningEnabled = enabled;
            this.lightningStrength = strength;
            return this;
        }

        private TuningBuilder cloudType(int type) {
            this.cloudType = type;
            return this;
        }

        private TuningBuilder cloudSmoothTransitions(boolean enabled) {
            this.cloudSmoothTransitions = enabled;
            return this;
        }

        private TuningBuilder cloudTransitionSeconds(float seconds) {
            this.cloudTransitionSeconds = seconds;
            return this;
        }

        private TuningBuilder weatherTransition(float seconds) {
            this.transitionSeconds = seconds;
            return this;
        }

        private Tuning build() {
            return new Tuning(
                    manualRain,
                    manualThunder,
                    transitionSeconds,
                    cloudsEnabled,
                    cloudCoverage,
                    cloudDensity,
                    cloudBaseAltitude,
                    cloudThickness,
                    1.0f,
                    24,
                    4,
                    windSpeed,
                    windDirection,
                    cloudShadowStrength,
                    fogEnabled,
                    fogDensity,
                    fogBaseAltitude,
                    fogFalloff,
                    fogMaxDistance,
                    highCloudsEnabled,
                    highCloudCoverage,
                    highCloudDensity,
                    highCloudBaseAltitude,
                    highCloudThickness,
                    highCloudDetail,
                    stormLightStrength,
                    stormSkyDarkening,
                    realisticRainEnabled,
                    rainWetnessEnabled,
                    rainDensity,
                    rainSpeed,
                    rainStreakLength,
                    rainSplashStrength,
                    rainSplashRadius,
                    rainMaxDistance,
                    wetnessStrength,
                    wetnessRoughness,
                    wetnessBuildSeconds,
                    wetnessDrySeconds,
                    puddleCoverage,
                    puddleRippleStrength,
                    precisionWrap,
                    lightningEnabled,
                    lightningStrength,
                    cloudType,
                    cloudSmoothTransitions,
                    cloudTransitionSeconds);
        }
    }
}
