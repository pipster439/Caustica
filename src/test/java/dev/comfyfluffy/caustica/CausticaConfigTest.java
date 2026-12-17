package dev.comfyfluffy.caustica;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class CausticaConfigTest {
    @Test
    void invalidPeakNitsFallsBackToDefault() {
        CausticaConfig.IntSetting setting = CausticaConfig.Rt.Hdr.PEAK_NITS;
        int previous = setting.value();
        try {
            setting.set(2000);
            assertEquals(2000, setting.value());

            setting.set(900);
            assertEquals(1000, setting.value());
        } finally {
            setting.set(previous);
        }
    }

    @Test
    void malformedConfigLoadFailsWithoutChangingTheFile(@TempDir Path tempDir) throws IOException {
        Path path = tempDir.resolve("caustica.toml");
        String malformed = "[weather\nmanual-rain = 0.4\n";
        Files.writeString(path, malformed);

        CausticaConfig.LoadedFile loaded = CausticaConfig.loadFile(path);
        try {
            assertTrue(loaded.existed());
            assertFalse(loaded.loaded());
            assertEquals(malformed, Files.readString(path));
            assertTrue(loaded.config().valueMap().isEmpty());
        } finally {
            loaded.config().close();
        }
    }

    @Test
    void wrongTomlValueTypesDoNotThrowAndMarkTheSnapshot(@TempDir Path tempDir) throws IOException {
        CausticaConfig.ensureRegistered();
        Path path = tempDir.resolve("caustica.toml");
        String wrongTypes = """
                [weather]
                manual-rain = "0.5"
                mode = 5

                [clouds]
                enabled = 1
                """;
        Files.writeString(path, wrongTypes);

        CausticaConfig.LoadedFile loaded = CausticaConfig.loadFile(path);
        try {
            assertTrue(loaded.loaded());
            assertDoesNotThrow(() -> CausticaConfig.Rt.Weather.MANUAL_RAIN.resolveFrom(loaded.config()));
            assertDoesNotThrow(() -> CausticaConfig.Rt.Weather.MODE.resolveFrom(loaded.config()));
            assertDoesNotThrow(() -> CausticaConfig.Rt.Weather.CLOUDS_ENABLED.resolveFrom(loaded.config()));
            assertDoesNotThrow(() -> {
                for (CausticaConfig.RuntimeSetting<?> setting : CausticaConfig.settings()) {
                    setting.resolveFrom(loaded.config());
                }
            });
            assertTrue(CausticaConfig.hasTypeError(loaded.config()));
            assertEquals(wrongTypes, Files.readString(path));
        } finally {
            loaded.config().close();
        }
    }

    @Test
    void scalarWhereTableExpectedIsMarkedAsATypeError(@TempDir Path tempDir) throws IOException {
        CausticaConfig.ensureRegistered();
        Path path = tempDir.resolve("caustica.toml");
        String wrongTable = "clouds = 5\n";
        Files.writeString(path, wrongTable);

        CausticaConfig.LoadedFile loaded = CausticaConfig.loadFile(path);
        try {
            assertTrue(loaded.loaded());
            assertDoesNotThrow(() -> {
                for (CausticaConfig.RuntimeSetting<?> setting : CausticaConfig.settings()) {
                    setting.resolveFrom(loaded.config());
                }
            });
            assertTrue(CausticaConfig.hasTypeError(loaded.config()));
            assertEquals(wrongTable, Files.readString(path));
        } finally {
            loaded.config().close();
        }
    }

    @Test
    void validNestedTablesAreNotMarkedAsTypeErrors(@TempDir Path tempDir) throws IOException {
        CausticaConfig.ensureRegistered();
        Path path = tempDir.resolve("caustica.toml");
        String valid = """
                [clouds]
                coverage = 0.5

                [clouds.high]
                enabled = true
                """;
        Files.writeString(path, valid);

        CausticaConfig.LoadedFile loaded = CausticaConfig.loadFile(path);
        try {
            assertDoesNotThrow(() -> {
                for (CausticaConfig.RuntimeSetting<?> setting : CausticaConfig.settings()) {
                    setting.resolveFrom(loaded.config());
                }
            });
            assertFalse(CausticaConfig.hasTypeError(loaded.config()));
            assertEquals(valid, Files.readString(path));
        } finally {
            loaded.config().close();
        }
    }

    @Test
    void systemPropertyOverrideDoesNotHideAFileTypeError(@TempDir Path tempDir) throws IOException {
        CausticaConfig.ensureRegistered();
        Path path = tempDir.resolve("caustica.toml");
        Files.writeString(path, "[clouds]\ncoverage = \"0.5\"\n");

        CausticaConfig.LoadedFile loaded = CausticaConfig.loadFile(path);
        String propertyKey = CausticaConfig.Rt.Weather.CLOUD_COVERAGE.key();
        String previousProperty = System.getProperty(propertyKey);
        try {
            System.setProperty(propertyKey, "0.2");
            assertEquals(0.2f,
                    CausticaConfig.Rt.Weather.CLOUD_COVERAGE.resolveFrom(loaded.config()), 0.0f);
            assertTrue(CausticaConfig.hasTypeError(loaded.config()));
        } finally {
            if (previousProperty == null) {
                System.clearProperty(propertyKey);
            } else {
                System.setProperty(propertyKey, previousProperty);
            }
            loaded.config().close();
        }
    }

    @Test
    void reloadRejectsWrongTomlValueTypesWithoutChangingLiveValues(@TempDir Path tempDir) throws IOException {
        CausticaConfig.ensureRegistered();
        Path path = tempDir.resolve("caustica.toml");
        String wrongTypes = """
                [weather]
                manual-rain = "0.5"
                mode = 5

                [clouds]
                enabled = 1
                """;
        Files.writeString(path, wrongTypes);

        CausticaConfig.FloatSetting coverage = CausticaConfig.Rt.Weather.CLOUD_COVERAGE;
        CausticaConfig.StringSetting mode = CausticaConfig.Rt.Weather.MODE;
        float previousCoverage = coverage.value();
        String previousMode = mode.get();
        try {
            CausticaConfig.resetLoadFailureForTests();
            coverage.set(0.37f);
            mode.set("manual");

            assertFalse(CausticaConfig.reload(path));
            assertEquals(0.37f, coverage.value());
            assertEquals("manual", mode.get());
            assertTrue(CausticaConfig.hasLoadFailure());
            assertEquals(wrongTypes, Files.readString(path));
        } finally {
            coverage.set(previousCoverage);
            mode.set(previousMode);
            CausticaConfig.resetLoadFailureForTests();
        }
    }

    @Test
    void missingConfigLoadsEmptyAndIsEligibleForDefaultCreation(@TempDir Path tempDir) {
        Path path = tempDir.resolve("caustica.toml");

        CausticaConfig.LoadedFile loaded = CausticaConfig.loadFile(path);
        try {
            assertFalse(loaded.existed());
            assertTrue(loaded.loaded());
            assertTrue(Files.exists(path));
            assertTrue(loaded.config().valueMap().isEmpty());
        } finally {
            loaded.config().close();
        }
    }

    @Test
    void ensureRegisteredIncludesTheStandaloneSettingsHolders() {
        CausticaConfig.ensureRegistered();

        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("lights.ris-candidates")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("lights.restir.enabled")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("lights.restir.quality")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("lights.restir.tile-pool")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("lights.restir.disocclusion-boost")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("lights.restir.spatial-normal-threshold")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("lights.restir.spatial-depth-threshold")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("lights.restir.visibility-reuse")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("lights.dynamic.quality")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("overlay.block-outline.enabled")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("diagnostics.heavy-crash-diagnostics")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("clouds.quality")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("clouds.type")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("clouds.smooth-transitions")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("clouds.transition-seconds")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("clouds.blended-style")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("weather.caustics.enabled")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("weather.caustics.quality")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("weather.snow.enabled")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("weather.precipitation.quality")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("materials.tail-mips")));
    }

    @Test
    void materialSettingsExposeDefaultsAndClamps() {
        CausticaConfig.ensureRegistered();
        CausticaConfig.BooleanSetting tailMips = CausticaConfig.Rt.Materials.TAIL_MIPS;
        CausticaConfig.BooleanSetting parallaxEnabled = CausticaConfig.Rt.Materials.PARALLAX_ENABLED;
        CausticaConfig.IntSetting parallaxQuality = CausticaConfig.Rt.Materials.PARALLAX_QUALITY;
        CausticaConfig.FloatSetting parallaxDepth = CausticaConfig.Rt.Materials.PARALLAX_DEPTH;
        CausticaConfig.BooleanSetting dielectricEmission = CausticaConfig.Rt.Materials.DIELECTRIC_EMISSION;
        CausticaConfig.BooleanSetting dielectricGgx = CausticaConfig.Rt.Materials.DIELECTRIC_GGX;
        CausticaConfig.BooleanSetting waterPbr = CausticaConfig.Rt.Materials.WATER_PBR;
        assertEquals(true, tailMips.defaultValue());
        assertEquals(true, parallaxEnabled.defaultValue());
        assertEquals(1, parallaxQuality.defaultValue());
        assertEquals(0.05f, parallaxDepth.defaultValue(), 1.0e-6f);
        assertEquals(true, dielectricEmission.defaultValue());
        assertEquals(true, dielectricGgx.defaultValue());
        assertEquals(true, waterPbr.defaultValue());
        boolean previous = tailMips.value();
        try {
            tailMips.set(false);
            assertEquals(false, tailMips.value());
            tailMips.set(true);
            assertEquals(true, tailMips.value());
            parallaxQuality.set(9);
            assertEquals(1, parallaxQuality.value());
            parallaxDepth.set(1.0f);
            assertEquals(0.25f, parallaxDepth.value(), 1.0e-6f);
            dielectricEmission.set(false);
            assertEquals(false, dielectricEmission.value());
            dielectricGgx.set(false);
            assertEquals(false, dielectricGgx.value());
            waterPbr.set(false);
            assertEquals(false, waterPbr.value());
        } finally {
            tailMips.set(previous);
            parallaxQuality.set(1);
            parallaxDepth.set(0.05f);
            dielectricEmission.set(true);
            dielectricGgx.set(true);
            waterPbr.set(true);
        }
    }

    @Test
    void cloudTransitionSettingsHaveExpectedDefaultsAndClamps() {
        CausticaConfig.ensureRegistered();
        CausticaConfig.BooleanSetting smooth = CausticaConfig.Rt.Weather.CLOUD_SMOOTH_TRANSITIONS;
        CausticaConfig.FloatSetting seconds = CausticaConfig.Rt.Weather.CLOUD_TRANSITION_SECONDS;
        CausticaConfig.BooleanSetting blended = CausticaConfig.Rt.Weather.CLOUD_BLENDED_STYLE;
        assertEquals(true, smooth.defaultValue());
        assertEquals(20.0f, seconds.defaultValue(), 1.0e-6f);
        assertEquals(true, blended.defaultValue());
        boolean previousSmooth = smooth.value();
        float previousSeconds = seconds.value();
        boolean previousBlended = blended.value();
        try {
            smooth.set(false);
            assertEquals(false, smooth.value());
            smooth.set(true);
            assertEquals(true, smooth.value());
            seconds.set(-5.0f);
            assertEquals(0.0f, seconds.value(), 1.0e-6f);
            seconds.set(500.0f);
            assertEquals(120.0f, seconds.value(), 1.0e-6f);
            blended.set(false);
            assertEquals(false, blended.value());
            blended.set(true);
            assertEquals(true, blended.value());
        } finally {
            smooth.set(previousSmooth);
            seconds.set(previousSeconds);
            blended.set(previousBlended);
        }
    }

    @Test
    void cloudSettingsAcceptConfiguredChoicesAndClampLightSteps() {
        CausticaConfig.IntSetting quality = CausticaConfig.Rt.Weather.CLOUD_QUALITY;
        CausticaConfig.IntSetting type = CausticaConfig.Rt.Weather.CLOUD_TYPE;
        CausticaConfig.IntSetting lightSteps = CausticaConfig.Rt.Weather.CLOUD_LIGHT_STEPS;
        int previousQuality = quality.value();
        int previousType = type.value();
        int previousLightSteps = lightSteps.value();
        try {
            quality.set(0);
            assertEquals(0, quality.value());
            quality.set(2);
            assertEquals(2, quality.value());
            quality.set(3);
            assertEquals(1, quality.value());

            type.set(3);
            assertEquals(3, type.value());
            type.set(4);
            assertEquals(0, type.value());

            lightSteps.set(99);
            assertEquals(16, lightSteps.value());
            lightSteps.set(-5);
            assertEquals(0, lightSteps.value());
        } finally {
            quality.set(previousQuality);
            type.set(previousType);
            lightSteps.set(previousLightSteps);
        }
    }

    @Test
    void lodEnrichmentAndCacheSettingsHaveExpectedDefaultsAndClamps() {
        CausticaConfig.ensureRegistered();
        CausticaConfig.IntSetting maxMib = CausticaConfig.Rt.Terrain.LOD_DISK_CACHE_MAX_MIB;
        CausticaConfig.BooleanSetting emissive = CausticaConfig.Rt.Terrain.LOD_EMISSIVE;
        CausticaConfig.BooleanSetting sideMaterials = CausticaConfig.Rt.Terrain.LOD_SIDE_MATERIALS;
        CausticaConfig.BooleanSetting slopeNormals = CausticaConfig.Rt.Terrain.LOD_SLOPE_NORMALS;
        CausticaConfig.BooleanSetting octree = CausticaConfig.Rt.Terrain.LOD_OCTREE_ENABLED;

        assertEquals(256, maxMib.defaultValue());
        assertEquals(true, emissive.defaultValue());
        assertEquals(true, sideMaterials.defaultValue());
        assertEquals(true, slopeNormals.defaultValue());
        assertEquals(true, octree.defaultValue());
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("terrain.lod.disk-cache.max-mib")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("terrain.lod.emissive.enabled")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("terrain.lod.side-materials.enabled")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("terrain.lod.slope-normals.enabled")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("terrain.lod.octree.enabled")));

        int previousMaxMib = maxMib.value();
        boolean previousEmissive = emissive.value();
        boolean previousSideMaterials = sideMaterials.value();
        boolean previousSlopeNormals = slopeNormals.value();
        boolean previousOctree = octree.value();
        try {
            maxMib.set(1024);
            assertEquals(1024, maxMib.value());
            maxMib.set(1);
            assertEquals(8, maxMib.value());
            maxMib.set(4096);
            assertEquals(1024, maxMib.value());
            emissive.set(false);
            assertEquals(false, emissive.value());
            sideMaterials.set(false);
            assertEquals(false, sideMaterials.value());
            slopeNormals.set(false);
            assertEquals(false, slopeNormals.value());
            octree.set(false);
            assertEquals(false, octree.value());
        } finally {
            maxMib.set(previousMaxMib);
            emissive.set(previousEmissive);
            sideMaterials.set(previousSideMaterials);
            slopeNormals.set(previousSlopeNormals);
            octree.set(previousOctree);
        }
    }

    @Test
    void risCandidatesClampToPoolSizeAndTilePoolDefaultsOn() {
        CausticaConfig.ensureRegistered();
        CausticaConfig.IntSetting candidates = CausticaConfig.Rt.Lights.RIS_CANDIDATES;
        CausticaConfig.BooleanSetting tilePool = CausticaConfig.Rt.Lights.RESTIR_TILE_POOL;
        CausticaConfig.BooleanSetting disocclusionBoost = CausticaConfig.Rt.Lights.RESTIR_DISOCLUSION_BOOST;
        assertEquals(16, candidates.defaultValue());
        assertEquals(true, tilePool.defaultValue());
        assertEquals(true, disocclusionBoost.defaultValue());
        int previousCandidates = candidates.value();
        boolean previousPool = tilePool.value();
        boolean previousBoost = disocclusionBoost.value();
        try {
            candidates.set(100);
            assertEquals(32, candidates.value());
            candidates.set(-5);
            assertEquals(0, candidates.value());
            candidates.set(24);
            assertEquals(24, candidates.value());
            tilePool.set(false);
            assertEquals(false, tilePool.value());
            tilePool.set(true);
            assertEquals(true, tilePool.value());
            disocclusionBoost.set(false);
            assertEquals(false, disocclusionBoost.value());
            disocclusionBoost.set(true);
            assertEquals(true, disocclusionBoost.value());
        } finally {
            candidates.set(previousCandidates);
            tilePool.set(previousPool);
            disocclusionBoost.set(previousBoost);
        }
    }

    @Test
    void restirSpatialAndVisibilitySettingsExposeDefaultsAndClamps() {
        CausticaConfig.ensureRegistered();
        CausticaConfig.FloatSetting normalThreshold = CausticaConfig.Rt.Lights.RESTIR_SPATIAL_NORMAL_THRESHOLD;
        CausticaConfig.FloatSetting depthThreshold = CausticaConfig.Rt.Lights.RESTIR_SPATIAL_DEPTH_THRESHOLD;
        CausticaConfig.BooleanSetting visibilityReuse = CausticaConfig.Rt.Lights.RESTIR_VISIBILITY_REUSE;
        assertEquals(0.9f, normalThreshold.defaultValue(), 1.0e-6f);
        assertEquals(0.008f, depthThreshold.defaultValue(), 1.0e-6f);
        assertEquals(true, visibilityReuse.defaultValue());
        float previousNormal = normalThreshold.value();
        float previousDepth = depthThreshold.value();
        boolean previousVisibility = visibilityReuse.value();
        try {
            normalThreshold.set(1.5f);
            assertEquals(1.0f, normalThreshold.value(), 1.0e-6f);
            normalThreshold.set(-0.2f);
            assertEquals(0.5f, normalThreshold.value(), 1.0e-6f);
            normalThreshold.set(0.92f);
            assertEquals(0.92f, normalThreshold.value(), 1.0e-6f);

            depthThreshold.set(0.5f);
            assertEquals(0.1f, depthThreshold.value(), 1.0e-6f);
            depthThreshold.set(0.0f);
            assertEquals(0.001f, depthThreshold.value(), 1.0e-6f);
            depthThreshold.set(0.012f);
            assertEquals(0.012f, depthThreshold.value(), 1.0e-6f);

            visibilityReuse.set(false);
            assertEquals(false, visibilityReuse.value());
            visibilityReuse.set(true);
            assertEquals(true, visibilityReuse.value());
        } finally {
            normalThreshold.set(previousNormal);
            depthThreshold.set(previousDepth);
            visibilityReuse.set(previousVisibility);
        }
    }

    @Test
    void dynamicLightQualityAcceptsConfiguredTiersAndClampsInvalidValues() {
        CausticaConfig.ensureRegistered();
        CausticaConfig.IntSetting quality = CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_QUALITY;
        assertEquals(2, quality.defaultValue());
        int previous = quality.value();
        try {
            quality.set(0);
            assertEquals(0, quality.value());
            quality.set(1);
            assertEquals(1, quality.value());
            quality.set(2);
            assertEquals(2, quality.value());
            quality.set(7);
            assertEquals(2, quality.value());
            quality.set(-3);
            assertEquals(2, quality.value());
        } finally {
            quality.set(previous);
        }
    }

    @Test
    void halfResFogDefaultsOnWithExpectedQualityChoices() {
        CausticaConfig.ensureRegistered();
        CausticaConfig.BooleanSetting enabled = CausticaConfig.Rt.Weather.FOG_HALF_RES_ENABLED;
        CausticaConfig.IntSetting quality = CausticaConfig.Rt.Weather.FOG_HALF_RES_QUALITY;
        assertEquals(true, enabled.defaultValue());
        assertEquals(1, quality.defaultValue());
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("fog.half-res.enabled")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("fog.half-res.quality")));
        boolean previousEnabled = enabled.value();
        int previousQuality = quality.value();
        try {
            enabled.set(false);
            assertEquals(false, enabled.value());
            enabled.set(true);
            assertEquals(true, enabled.value());
            quality.set(0);
            assertEquals(0, quality.value());
            quality.set(2);
            assertEquals(2, quality.value());
            quality.set(7);
            assertEquals(1, quality.value());
        } finally {
            enabled.set(previousEnabled);
            quality.set(previousQuality);
        }
    }

    @Test
    void cloudTransmittanceMapAndFastHighDefaults() {
        CausticaConfig.ensureRegistered();
        CausticaConfig.BooleanSetting mapEnabled = CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_ENABLED;
        CausticaConfig.IntSetting mapQuality = CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_QUALITY;
        CausticaConfig.BooleanSetting fastHigh = CausticaConfig.Rt.Weather.CLOUD_FAST_HIGH;
        assertEquals(true, mapEnabled.defaultValue());
        assertEquals(0, mapQuality.defaultValue());
        assertEquals(true, fastHigh.defaultValue());
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("clouds.transmittance-map.enabled")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("clouds.transmittance-map.quality")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("clouds.fast-high")));
        boolean previousEnabled = mapEnabled.value();
        int previousQuality = mapQuality.value();
        boolean previousFast = fastHigh.value();
        try {
            mapEnabled.set(false);
            assertEquals(false, mapEnabled.value());
            mapEnabled.set(true);
            assertEquals(true, mapEnabled.value());
            mapQuality.set(1);
            assertEquals(1, mapQuality.value());
            mapQuality.set(2);
            assertEquals(2, mapQuality.value());
            mapQuality.set(5);
            assertEquals(0, mapQuality.value());
            fastHigh.set(false);
            assertEquals(false, fastHigh.value());
            fastHigh.set(true);
            assertEquals(true, fastHigh.value());
        } finally {
            mapEnabled.set(previousEnabled);
            mapQuality.set(previousQuality);
            fastHigh.set(previousFast);
        }
    }

    @Test
    void localLightConesDefaultsAndStrengthClamp() {
        CausticaConfig.ensureRegistered();
        CausticaConfig.BooleanSetting enabled = CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_ENABLED;
        CausticaConfig.FloatSetting strength = CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_STRENGTH;
        assertEquals(true, enabled.defaultValue());
        assertEquals(1.0f, strength.defaultValue(), 1.0e-6f);
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("fog.local-light-cones.enabled")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("fog.local-light-cones.strength")));
        boolean previousEnabled = enabled.value();
        float previousStrength = strength.value();
        try {
            enabled.set(false);
            assertEquals(false, enabled.value());
            enabled.set(true);
            assertEquals(true, enabled.value());
            strength.set(0.0f);
            assertEquals(0.0f, strength.value(), 1.0e-6f);
            strength.set(2.5f);
            assertEquals(2.5f, strength.value(), 1.0e-6f);
            strength.set(-1.0f);
            assertEquals(0.0f, strength.value(), 1.0e-6f);
            strength.set(9.0f);
            assertEquals(4.0f, strength.value(), 1.0e-6f);
        } finally {
            enabled.set(previousEnabled);
            strength.set(previousStrength);
        }
    }

    @Test
        void wavingFoliageSettingsExposeDefaultsAndClamps() {
        CausticaConfig.ensureRegistered();
        CausticaConfig.BooleanSetting enabled = CausticaConfig.Rt.World.WavingFoliage.ENABLED;
        CausticaConfig.IntSetting radius = CausticaConfig.Rt.World.WavingFoliage.RADIUS;
        CausticaConfig.FloatSetting strength = CausticaConfig.Rt.World.WavingFoliage.STRENGTH;
        CausticaConfig.IntSetting quality = CausticaConfig.Rt.World.WavingFoliage.QUALITY;
        assertEquals(true, enabled.defaultValue());
        assertEquals(28, radius.defaultValue());
        assertEquals(1.0f, strength.defaultValue(), 1.0e-6f);
        assertEquals(1, quality.defaultValue());
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("world.waving-foliage.enabled")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("world.waving-foliage.radius")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("world.waving-foliage.strength")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("world.waving-foliage.quality")));
        int previousRadius = radius.value();
        float previousStrength = strength.value();
        int previousQuality = quality.value();
        boolean previousEnabled = enabled.value();
        try {
            radius.set(1);
            assertEquals(8, radius.value());
            radius.set(128);
            assertEquals(64, radius.value());
            radius.set(24);
            assertEquals(24, radius.value());
            strength.set(-1.0f);
            assertEquals(0.0f, strength.value(), 1.0e-6f);
            strength.set(9.0f);
            assertEquals(3.0f, strength.value(), 1.0e-6f);
            quality.set(2);
            assertEquals(2, quality.value());
            quality.set(9);
            assertEquals(1, quality.value());
            enabled.set(false);
            assertEquals(false, enabled.value());
        } finally {
            radius.set(previousRadius);
            strength.set(previousStrength);
            quality.set(previousQuality);
            enabled.set(previousEnabled);
        }
    }

    @Test
    void ambientParticlesSettingsExposeDefaultsAndClamps() {
        CausticaConfig.ensureRegistered();
        CausticaConfig.BooleanSetting enabled = CausticaConfig.Rt.World.AmbientParticles.ENABLED;
        CausticaConfig.BooleanSetting leaves = CausticaConfig.Rt.World.AmbientParticles.LEAVES;
        CausticaConfig.BooleanSetting fireflies = CausticaConfig.Rt.World.AmbientParticles.FIREFLIES;
        CausticaConfig.BooleanSetting waterfalls = CausticaConfig.Rt.World.AmbientParticles.WATERFALLS;
        CausticaConfig.BooleanSetting caveDrips = CausticaConfig.Rt.World.AmbientParticles.CAVE_DRIPS;
        CausticaConfig.FloatSetting density = CausticaConfig.Rt.World.AmbientParticles.DENSITY;
        CausticaConfig.IntSetting radius = CausticaConfig.Rt.World.AmbientParticles.RADIUS;
        CausticaConfig.IntSetting quality = CausticaConfig.Rt.World.AmbientParticles.QUALITY;
        assertEquals(true, enabled.defaultValue());
        assertEquals(true, leaves.defaultValue());
        assertEquals(true, fireflies.defaultValue());
        assertEquals(true, waterfalls.defaultValue());
        assertEquals(true, caveDrips.defaultValue());
        assertEquals(1.0f, density.defaultValue(), 1.0e-6f);
        assertEquals(32, radius.defaultValue());
        assertEquals(1, quality.defaultValue());
        for (String key : new String[]{
                "world.ambient-particles.enabled",
                "world.ambient-particles.leaves",
                "world.ambient-particles.fireflies",
                "world.ambient-particles.waterfalls",
                "world.ambient-particles.cave-drips",
                "world.ambient-particles.density",
                "world.ambient-particles.radius",
                "world.ambient-particles.quality"}) {
            assertTrue(CausticaConfig.settings().stream()
                    .anyMatch(setting -> setting.tomlPath().equals(key)), key);
        }
        boolean prevEnabled = enabled.value();
        boolean prevLeaves = leaves.value();
        boolean prevFireflies = fireflies.value();
        boolean prevWaterfalls = waterfalls.value();
        boolean prevDrips = caveDrips.value();
        float prevDensity = density.value();
        int prevRadius = radius.value();
        int prevQuality = quality.value();
        try {
            density.set(-1.0f);
            assertEquals(0.0f, density.value(), 1.0e-6f);
            density.set(9.0f);
            assertEquals(2.0f, density.value(), 1.0e-6f);
            radius.set(1);
            assertEquals(16, radius.value());
            radius.set(128);
            assertEquals(64, radius.value());
            quality.set(2);
            assertEquals(2, quality.value());
            quality.set(7);
            assertEquals(1, quality.value());
            enabled.set(false);
            leaves.set(false);
            fireflies.set(false);
            waterfalls.set(false);
            caveDrips.set(false);
            assertEquals(false, enabled.value());
            assertEquals(false, leaves.value());
            assertEquals(false, fireflies.value());
            assertEquals(false, waterfalls.value());
            assertEquals(false, caveDrips.value());
        } finally {
            enabled.set(prevEnabled);
            leaves.set(prevLeaves);
            fireflies.set(prevFireflies);
            waterfalls.set(prevWaterfalls);
            caveDrips.set(prevDrips);
            density.set(prevDensity);
            radius.set(prevRadius);
            quality.set(prevQuality);
        }
    }

    @Test
    void connectedTextureSettingsExposeDefaultsAndSanitizePatterns() {
        CausticaConfig.ensureRegistered();
        CausticaConfig.BooleanSetting enabled = CausticaConfig.Rt.Materials.CONNECTED_TEXTURES_ENABLED;
        CausticaConfig.StringListSetting blocks = CausticaConfig.Rt.Materials.CONNECTED_TEXTURES_BLOCKS;
        assertEquals(true, enabled.defaultValue());
        assertTrue(blocks.defaultValue().contains("minecraft:glass"));
        assertTrue(blocks.defaultValue().contains("*_glass"));
        assertTrue(blocks.defaultValue().contains("minecraft:bookshelf"));
        assertTrue(blocks.defaultValue().contains("minecraft:sea_lantern"));
        assertTrue(blocks.defaultValue().contains("minecraft:redstone_lamp"));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("materials.connected-textures.enabled")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("materials.connected-textures.blocks")));
        boolean previousEnabled = enabled.value();
        List<String> previousBlocks = blocks.get();
        try {
            enabled.set(false);
            assertEquals(false, enabled.value());
            blocks.set(List.of(" *_Glass ", "", "minecraft:bookshelf", "minecraft:bookshelf"));
            assertEquals(List.of("*_glass", "minecraft:bookshelf"), blocks.get());
            blocks.set(List.of());
            assertTrue(blocks.get().isEmpty());
            blocks.set(null);
            assertEquals(blocks.defaultValue(), blocks.get());
        } finally {
            enabled.set(previousEnabled);
            blocks.set(previousBlocks);
        }
    }

    @Test
    void causticsSnowAndPrecipitationSettingsHaveExpectedDefaultsAndChoices() {
        CausticaConfig.ensureRegistered();
        CausticaConfig.BooleanSetting caustics = CausticaConfig.Rt.Weather.CAUSTICS_ENABLED;
        CausticaConfig.IntSetting causticQuality = CausticaConfig.Rt.Weather.CAUSTIC_QUALITY;
        CausticaConfig.BooleanSetting snow = CausticaConfig.Rt.Weather.SNOW_ENABLED;
        CausticaConfig.IntSetting precipitationQuality = CausticaConfig.Rt.Weather.PRECIPITATION_QUALITY;

        assertEquals(true, caustics.defaultValue());
        assertEquals(1, causticQuality.defaultValue());
        assertEquals(true, snow.defaultValue());
        assertEquals(1, precipitationQuality.defaultValue());

        boolean previousCaustics = caustics.value();
        int previousCausticQuality = causticQuality.value();
        boolean previousSnow = snow.value();
        int previousPrecipitationQuality = precipitationQuality.value();
        try {
            caustics.set(false);
            assertEquals(false, caustics.value());
            caustics.set(true);
            assertEquals(true, caustics.value());

            causticQuality.set(0);
            assertEquals(0, causticQuality.value());
            causticQuality.set(2);
            assertEquals(2, causticQuality.value());
            causticQuality.set(9);
            assertEquals(1, causticQuality.value());

            snow.set(false);
            assertEquals(false, snow.value());
            snow.set(true);
            assertEquals(true, snow.value());

            precipitationQuality.set(0);
            assertEquals(0, precipitationQuality.value());
            precipitationQuality.set(2);
            assertEquals(2, precipitationQuality.value());
            precipitationQuality.set(-1);
            assertEquals(1, precipitationQuality.value());
        } finally {
            caustics.set(previousCaustics);
            causticQuality.set(previousCausticQuality);
            snow.set(previousSnow);
            precipitationQuality.set(previousPrecipitationQuality);
        }
    }

    @Test
    void restirGiAndLodDynamicLightSettingsHaveExpectedDefaultsAndRegistration() {
        CausticaConfig.ensureRegistered();
        CausticaConfig.BooleanSetting giEnabled = CausticaConfig.Rt.Lights.RESTIR_GI_ENABLED;
        CausticaConfig.IntSetting giQuality = CausticaConfig.Rt.Lights.RESTIR_GI_QUALITY;
        CausticaConfig.BooleanSetting giFullRes = CausticaConfig.Rt.Lights.RESTIR_GI_FULL_RES;
        CausticaConfig.BooleanSetting lodDynamicLights = CausticaConfig.Rt.Terrain.LOD_DYNAMIC_LIGHTS;

        assertEquals(true, giEnabled.defaultValue());
        assertEquals(1, giQuality.defaultValue());
        assertEquals(false, giFullRes.defaultValue());
        assertEquals(true, lodDynamicLights.defaultValue());
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("lights.restir.gi.enabled")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("lights.restir.gi.quality")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("lights.restir.gi.full-res")));
        assertTrue(CausticaConfig.settings().stream()
                .anyMatch(setting -> setting.tomlPath().equals("terrain.lod.dynamic-lights")));

        boolean previousEnabled = giEnabled.value();
        int previousQuality = giQuality.value();
        boolean previousFullRes = giFullRes.value();
        boolean previousLodDynamic = lodDynamicLights.value();
        try {
            giEnabled.set(false);
            assertEquals(false, giEnabled.value());
            giQuality.set(0);
            assertEquals(0, giQuality.value());
            giQuality.set(2);
            assertEquals(2, giQuality.value());
            giQuality.set(9);
            assertEquals(1, giQuality.value());
            giFullRes.set(true);
            assertEquals(true, giFullRes.value());
            lodDynamicLights.set(false);
            assertEquals(false, lodDynamicLights.value());
            lodDynamicLights.set(true);
            assertEquals(true, lodDynamicLights.value());
        } finally {
            giEnabled.set(previousEnabled);
            giQuality.set(previousQuality);
            giFullRes.set(previousFullRes);
            lodDynamicLights.set(previousLodDynamic);
        }
    }

    @Test
    void performanceBalancedDefaultsMatchCurrentPreset() {
        CausticaConfig.ensureRegistered();
        assertEquals(3, CausticaConfig.Rt.Composite.MAX_BOUNCES.defaultValue());
        assertEquals(16, CausticaConfig.Rt.Weather.CLOUD_STEPS.defaultValue());
        assertEquals(0, CausticaConfig.Rt.DlssRr.QUALITY.defaultValue());
        assertEquals(true, CausticaConfig.Rt.Reflex.ENABLED.defaultValue());
    }
}
