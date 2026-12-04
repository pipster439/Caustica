package dev.comfyfluffy.caustica.rt.weather;

import dev.comfyfluffy.caustica.CausticaConfig;
import java.util.Locale;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.biome.Biome;
import org.jspecify.annotations.Nullable;

/**
 * Selects the visual weather state for the next ray-traced frame.
 *
 * <p>Weather modes are {@code off}, {@code vanilla}, {@code dynamic}, and {@code manual}. Vanilla
 * mirrors the client level's eased rain and thunder levels; dynamic combines a deterministic storm
 * cycle derived from world time and dimension identity with the stronger of the cycle and the
 * client level's current rain/thunder; manual uses the configured precipitation and thunder values.
 * Rain and thunder are eased over the configured transition time before clouds, fog, storm dimming,
 * and direct-sun transmission are derived.
 */
public final class WeatherSystem {
    private static final long DYNAMIC_PERIOD_TICKS = 96_000L; // four Minecraft days
    private static final long ANCHOR_PERIOD = 4096L;
    private static final float TAU = (float) (Math.PI * 2.0);
    private static final float MAX_SAMPLE_DELTA_SECONDS = 0.25f;

    private static boolean hasSample;
    private static int lastDimensionSeed;
    private static long lastSampleNanos;
    private static float smoothedRain;
    private static float smoothedThunder;

    private WeatherSystem() {
    }

    /**
     * Samples the current client weather for the render frame. The state is smoothed on the render
     * thread and resets immediately when the dimension changes or the level disappears.
     */
    public static synchronized WeatherState sample(
            @Nullable ClientLevel level, double camX, double camY, double camZ, float partialTick) {
        Tuning tuning = Tuning.fromConfig();
        if (level == null) {
            hasSample = false;
            smoothedRain = 0.0f;
            smoothedThunder = 0.0f;
            return compute("off", 0.0f, 0.0f, false, 0L, 0L, camX, camY, camZ, 0, tuning);
        }

        long worldTicks = level.getLevelData().getGameTime();
        int seaLevel = level.getSeaLevel();
        int dimensionSeed = level.dimension().identifier().hashCode();
        boolean canHaveWeather = level.canHaveWeather();
        float vanillaRain = canHaveWeather ? clamp01(level.getRainLevel(Math.clamp(partialTick, 0.0f, 1.0f))) : 0.0f;
        float vanillaThunder = canHaveWeather
                ? clamp01(level.getThunderLevel(Math.clamp(partialTick, 0.0f, 1.0f))) : 0.0f;
        boolean snowBiome = canHaveWeather && level.getPrecipitationAt(
                BlockPos.containing(camX, camY, camZ)) == Biome.Precipitation.SNOW;

        String mode = normalizeMode(CausticaConfig.Rt.Weather.MODE.get());
        Targets targets = targets(mode, vanillaRain, vanillaThunder, worldTicks, dimensionSeed, tuning);

        long now = System.nanoTime();
        float dtSeconds = hasSample && lastSampleNanos != 0L
                ? (float) ((now - lastSampleNanos) / 1.0e9) : 0.0f;
        boolean dimensionChanged = hasSample && dimensionSeed != lastDimensionSeed;
        if (!hasSample || dimensionChanged || dtSeconds < 0.0f || dtSeconds > 1.0f) {
            smoothedRain = targets.precipitation();
            smoothedThunder = targets.thunder();
        } else if (dtSeconds > 0.0f) {
            dtSeconds = Math.min(dtSeconds, MAX_SAMPLE_DELTA_SECONDS);
            smoothedRain = approach(smoothedRain, targets.precipitation(), dtSeconds, tuning.transitionSeconds());
            smoothedThunder = approach(smoothedThunder, targets.thunder(), dtSeconds, tuning.transitionSeconds());
        }
        hasSample = true;
        lastDimensionSeed = dimensionSeed;
        lastSampleNanos = now;

        return assemble(smoothedRain, smoothedThunder, snowBiome, worldTicks, camX, camY, camZ,
                seaLevel, tuning);
    }

    /**
     * Pure weather derivation used by {@link #sample(ClientLevel, double, double, double, float)} and
     * covered directly by unit tests. No smoothing is applied here.
     */
    public static WeatherState compute(
            String mode,
            float vanillaRain,
            float vanillaThunder,
            boolean snowBiome,
            long worldTicks,
            long dimensionSeed,
            double camX,
            double camY,
            double camZ,
            int seaLevel,
            Tuning tuning) {
        Targets targets = targets(normalizeMode(mode), clamp01(vanillaRain), clamp01(vanillaThunder),
                worldTicks, dimensionSeed, tuning);
        return assemble(targets.precipitation(), targets.thunder(), snowBiome, worldTicks,
                camX, camY, camZ, seaLevel, tuning);
    }

    private static WeatherState assemble(
            float precipitation,
            float thunder,
            boolean snowBiome,
            long worldTicks,
            double camX,
            double camY,
            double camZ,
            int seaLevel,
            Tuning tuning) {
        float rain = clamp01(precipitation);
        float storm = clamp01(thunder);
        boolean snow = snowBiome && rain > 0.0f;

        float coverage = 0.0f;
        float density = 0.0f;
        if (tuning.cloudsEnabled()) {
            coverage = clamp01(tuning.cloudCoverage() + 0.38f * rain + 0.16f * storm);
            density = clamp01(tuning.cloudDensity() + 0.12f * rain + 0.18f * storm);
        }

        // clouds.enabled is the master volumetric-cloud switch. The high deck adds a second layer
        // inside that feature, so turning clouds off must hide both decks.
        boolean highCloudsEnabled = tuning.cloudsEnabled() && tuning.highCloudsEnabled();
        float highCloudCoverage = 0.0f;
        float highCloudDensity = 0.0f;
        if (highCloudsEnabled) {
            highCloudCoverage = clamp01(tuning.highCloudCoverage() + 0.12f * rain + 0.05f * storm);
            highCloudDensity = clamp01(tuning.highCloudDensity() + 0.04f * rain + 0.06f * storm);
        }

        float fogDensity = 0.0f;
        if (tuning.fogEnabled()) {
            fogDensity = clamp01(tuning.fogDensity() + 0.0035f * rain + 0.0015f * storm);
        }

        float rawOpticalDepth = (coverage * density * tuning.cloudThickness()
                + highCloudCoverage * highCloudDensity * tuning.highCloudThickness())
                * 0.05f;
        // Shadow strength is the maximum fraction a fully opaque deck may remove. Expressing the broad
        // fallback this way keeps light-steps=0 and the locally marched shader path on the same scale.
        float cloudOpacity = 1.0f - (float) Math.exp(-rawOpticalDepth);
        float sunTransmittance = tuning.cloudsEnabled()
                ? clamp01(1.0f - tuning.cloudShadowStrength() * cloudOpacity) : 1.0f;
        float stormIntensity = smoothstep(0.08f, 1.0f, Math.max(rain, storm * 0.80f));
        float stormSunTransmittance = clamp01(1.0f - tuning.stormLightStrength() * stormIntensity);
        float stormSkyScale = clamp01(1.0f - tuning.stormSkyDarkening() * stormIntensity);
        float windRadians = (float) Math.toRadians(tuning.windDirectionDegrees() % 360.0f);
        // Minecraft's compass: 0 degrees is north (-Z), 90 is east (+X), increasing clockwise.
        float windX = (float) Math.sin(windRadians) * tuning.windSpeed();
        float windZ = (float) -Math.cos(windRadians) * tuning.windSpeed();
        float fogMaxDistance = tuning.fogMaxDistance();
        float animationSeconds = (float) (Math.max(worldTicks, 0L) / 20.0);

        return new WeatherState(
                tuning.cloudsEnabled(),
                tuning.fogEnabled(),
                coverage,
                density,
                (float) ((double) seaLevel + tuning.cloudBaseAltitude() - camY),
                tuning.cloudThickness(),
                windX,
                windZ,
                animationSeconds,
                tuning.cloudDetail(),
                tuning.cloudSteps(),
                tuning.cloudLightSteps(),
                fogDensity,
                (float) ((double) seaLevel + tuning.fogBaseAltitude() - camY),
                tuning.fogFalloff(),
                fogMaxDistance,
                rain,
                storm,
                sunTransmittance,
                snow,
                anchor(camX),
                anchor(camZ),
                highCloudsEnabled,
                highCloudCoverage,
                highCloudDensity,
                (float) ((double) seaLevel + tuning.highCloudBaseAltitude() - camY),
                tuning.highCloudThickness(),
                tuning.highCloudDetail(),
                stormSunTransmittance,
                stormSkyScale);
    }

    private static Targets targets(
            String mode,
            float vanillaRain,
            float vanillaThunder,
            long worldTicks,
            long dimensionSeed,
            Tuning tuning) {
        return switch (mode) {
            case "off" -> Targets.CLEAR;
            case "manual" -> new Targets(tuning.manualRain(), tuning.manualThunder());
            case "dynamic" -> dynamicTargets(worldTicks, dimensionSeed, vanillaRain, vanillaThunder);
            default -> new Targets(vanillaRain, vanillaThunder);
        };
    }

    private static Targets dynamicTargets(
            long worldTicks, long dimensionSeed, float vanillaRain, float vanillaThunder) {
        double phase = (double) Math.floorMod(worldTicks, DYNAMIC_PERIOD_TICKS) / DYNAMIC_PERIOD_TICKS;
        double seedPhase = unitHash(dimensionSeed);
        double slow = 0.5 + 0.5 * Math.sin(TAU * (phase * 2.0 + seedPhase * 0.73 + 0.11));
        double fast = 0.5 + 0.5 * Math.sin(TAU * (phase * 5.0 + seedPhase * 0.29 + 0.43));
        float front = (float) (slow * 0.78 + fast * 0.22);
        float cycleRain = smoothstep(0.40f, 0.82f, front) * 0.92f;
        float cycleThunder = Math.min(cycleRain, smoothstep(0.70f, 0.94f, front) * 0.85f);
        // Dynamic describes a local cycle, but an explicit server rain/thunder command must remain
        // visible. Taking the stronger of the two preserves the cycle while letting the world state
        // override it upward.
        float rain = clamp01(Math.max(cycleRain, vanillaRain));
        float thunder = clamp01(Math.max(cycleThunder, vanillaThunder));
        rain = Math.max(rain, thunder);
        return new Targets(rain, thunder);
    }

    private static String normalizeMode(String mode) {
        if (mode == null) {
            return "vanilla";
        }
        return switch (mode.toLowerCase(Locale.ROOT)) {
            case "off" -> "off";
            case "manual" -> "manual";
            case "dynamic" -> "dynamic";
            default -> "vanilla";
        };
    }

    private static float approach(float current, float target, float dtSeconds, float transitionSeconds) {
        if (transitionSeconds <= 1.0e-4f) {
            return target;
        }
        float alpha = (float) (1.0 - Math.exp(-3.0 * dtSeconds / transitionSeconds));
        return current + (target - current) * alpha;
    }

    private static float anchor(double coordinate) {
        if (!Double.isFinite(coordinate)) {
            return 0.0f;
        }
        return (float) Math.floorMod((long) Math.floor(coordinate), ANCHOR_PERIOD);
    }

    private static double unitHash(long value) {
        long z = value + 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        z ^= z >>> 31;
        return (z >>> 11) * 0x1.0p-53;
    }

    private static float smoothstep(float edge0, float edge1, float value) {
        float t = clamp01((value - edge0) / (edge1 - edge0));
        return t * t * (3.0f - 2.0f * t);
    }

    private static float clamp01(float value) {
        return Float.isFinite(value) ? Math.clamp(value, 0.0f, 1.0f) : 0.0f;
    }

    private record Targets(float precipitation, float thunder) {
        private static final Targets CLEAR = new Targets(0.0f, 0.0f);

        private Targets {
            precipitation = clamp01(precipitation);
            thunder = clamp01(thunder);
        }
    }

    /** Validated weather tuning used by the pure computation path. */
    public record Tuning(
            float manualRain,
            float manualThunder,
            float transitionSeconds,
            boolean cloudsEnabled,
            float cloudCoverage,
            float cloudDensity,
            int cloudBaseAltitude,
            float cloudThickness,
            float cloudDetail,
            int cloudSteps,
            int cloudLightSteps,
            float windSpeed,
            float windDirectionDegrees,
            float cloudShadowStrength,
            boolean fogEnabled,
            float fogDensity,
            int fogBaseAltitude,
            float fogFalloff,
            float fogMaxDistance,
            boolean highCloudsEnabled,
            float highCloudCoverage,
            float highCloudDensity,
            int highCloudBaseAltitude,
            float highCloudThickness,
            float highCloudDetail,
            float stormLightStrength,
            float stormSkyDarkening) {

        public Tuning {
            manualRain = clamp01(manualRain);
            manualThunder = clamp01(manualThunder);
            transitionSeconds = clamp(transitionSeconds, 0.0f, 30.0f);
            cloudCoverage = clamp01(cloudCoverage);
            cloudDensity = clamp01(cloudDensity);
            cloudBaseAltitude = Math.clamp(cloudBaseAltitude, -256, 2048);
            cloudThickness = clamp(cloudThickness, 16.0f, 256.0f);
            cloudDetail = clamp(cloudDetail, 0.25f, 4.0f);
            cloudSteps = Math.clamp(cloudSteps, 8, 64);
            cloudLightSteps = Math.clamp(cloudLightSteps, 0, 8);
            windSpeed = clamp(windSpeed, 0.0f, 64.0f);
            windDirectionDegrees = clamp(windDirectionDegrees, 0.0f, 360.0f);
            cloudShadowStrength = clamp01(cloudShadowStrength);
            fogDensity = clamp(fogDensity, 0.0f, 0.1f);
            fogBaseAltitude = Math.clamp(fogBaseAltitude, -256, 2048);
            fogFalloff = clamp(fogFalloff, 0.0f, 0.1f);
            fogMaxDistance = clamp(fogMaxDistance, 32.0f, 2048.0f);
            highCloudCoverage = clamp01(highCloudCoverage);
            highCloudDensity = clamp01(highCloudDensity);
            highCloudBaseAltitude = Math.clamp(highCloudBaseAltitude, -256, 2048);
            highCloudThickness = clamp(highCloudThickness, 8.0f, 128.0f);
            highCloudDetail = clamp(highCloudDetail, 0.25f, 4.0f);
            stormLightStrength = clamp01(stormLightStrength);
            stormSkyDarkening = clamp01(stormSkyDarkening);
        }

        public static Tuning fromConfig() {
            return new Tuning(
                    CausticaConfig.Rt.Weather.MANUAL_RAIN.value(),
                    CausticaConfig.Rt.Weather.MANUAL_THUNDER.value(),
                    CausticaConfig.Rt.Weather.TRANSITION_SECONDS.value(),
                    CausticaConfig.Rt.Weather.CLOUDS_ENABLED.value(),
                    CausticaConfig.Rt.Weather.CLOUD_COVERAGE.value(),
                    CausticaConfig.Rt.Weather.CLOUD_DENSITY.value(),
                    CausticaConfig.Rt.Weather.CLOUD_BASE_ALTITUDE.value(),
                    CausticaConfig.Rt.Weather.CLOUD_THICKNESS.value(),
                    CausticaConfig.Rt.Weather.CLOUD_DETAIL.value(),
                    CausticaConfig.Rt.Weather.CLOUD_STEPS.value(),
                    CausticaConfig.Rt.Weather.CLOUD_LIGHT_STEPS.value(),
                    CausticaConfig.Rt.Weather.WIND_SPEED.value(),
                    CausticaConfig.Rt.Weather.WIND_DIRECTION.value(),
                    CausticaConfig.Rt.Weather.CLOUD_SHADOW_STRENGTH.value(),
                    CausticaConfig.Rt.Weather.FOG_ENABLED.value(),
                    CausticaConfig.Rt.Weather.FOG_DENSITY.value(),
                    CausticaConfig.Rt.Weather.FOG_BASE_ALTITUDE.value(),
                    CausticaConfig.Rt.Weather.FOG_FALLOFF.value(),
                    CausticaConfig.Rt.Weather.FOG_MAX_DISTANCE.value(),
                    CausticaConfig.Rt.Weather.HIGH_CLOUDS_ENABLED.value(),
                    CausticaConfig.Rt.Weather.HIGH_CLOUD_COVERAGE.value(),
                    CausticaConfig.Rt.Weather.HIGH_CLOUD_DENSITY.value(),
                    CausticaConfig.Rt.Weather.HIGH_CLOUD_BASE_ALTITUDE.value(),
                    CausticaConfig.Rt.Weather.HIGH_CLOUD_THICKNESS.value(),
                    CausticaConfig.Rt.Weather.HIGH_CLOUD_DETAIL.value(),
                    CausticaConfig.Rt.Weather.STORM_LIGHT_STRENGTH.value(),
                    CausticaConfig.Rt.Weather.STORM_SKY_DARKENING.value());
        }

        public static Tuning defaults() {
            return new Tuning(0.0f, 0.0f, 2.0f, true, 0.45f, 0.55f, 128, 64.0f, 1.0f,
                    24, 4, 10.0f, 45.0f, 0.65f, true, 0.0012f, 0, 0.012f, 512.0f,
                    true, 0.28f, 0.32f, 320, 56.0f, 1.7f, 0.85f, 0.72f);
        }

        private static float clamp(float value, float min, float max) {
            return Math.clamp(Float.isFinite(value) ? value : min, min, max);
        }
    }
}
