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
 * and direct-sun transmission are derived. Cloud coverage, density, high-cloud coverage/density,
 * and the three cloud-type weights (cumulus, stratus, cumulonimbus) are independently eased over
 * {@code clouds.transition-seconds} when {@code clouds.smooth-transitions} is enabled, snapping on
 * dimension changes, resets, long frame gaps, or when smoothing is disabled. Surface wetness
 * independently builds and dries at the configured linear rates, resets with the level/dimension,
 * and is suppressed while precipitation is snow; snow precipitation stays exposed on
 * {@link WeatherState#precipitation()} so the snow particle pass can render flakes while rain
 * streaks and wetness remain off.
 */
public final class WeatherSystem {
    private static final long DYNAMIC_PERIOD_TICKS = 96_000L; // four Minecraft days
    private static final long ANCHOR_PERIOD = 4096L;
    // Matches WEATHER_WORLD_PERIOD_BLOCKS in weather.slang so wind advection can be folded on the CPU
    // without changing the periodic noise field.
    private static final double WIND_PERIOD_BLOCKS = 4096.0;
    // Low/high cloud evolution uses frequencies 0.013, 0.031, 0.009, and 0.023 rad/s (all n/1000). Wrapping
    // animation time at 2000*pi makes every term advance by an integer multiple of 2*pi across the wrap,
    // keeping cloud shape evolution continuous while preserving f32 time precision.
    private static final double CLOUD_ANIMATION_WRAP_SECONDS = 2000.0 * Math.PI;
    // Rain ripples and screen-space streaks only need sub-millisecond timing resolution; folding at
    // 16384 s keeps f32 ULP well below a frame while avoiding unbounded time growth.
    private static final double RAIN_TIME_WRAP_SECONDS = 16_384.0;
    // Lightning strike slots are deterministic functions of elapsed world seconds and dimension seed.
    // Each slot holds at most one multi-stroke strike so flashes are repeatable and bounded.
    private static final double LIGHTNING_SLOT_SECONDS = 3.2;
    private static final double LIGHTNING_FLASH_DURATION = 0.95;
    private static final float TAU = (float) (Math.PI * 2.0);
    private static final float MAX_SAMPLE_DELTA_SECONDS = 0.25f;

    private static boolean hasSample;
    private static int lastDimensionSeed;
    private static long lastSampleNanos;
    private static float smoothedRain;
    private static float smoothedThunder;
    private static float smoothedWetness;
    private static float smoothedSnowResidual;
    private static float smoothedCloudCoverage;
    private static float smoothedCloudDensity;
    private static float smoothedHighCloudCoverage;
    private static float smoothedHighCloudDensity;
    private static float smoothedCumulusWeight = 1.0f;
    private static float smoothedStratusWeight;
    private static float smoothedCumulonimbusWeight;
    private static float lastRainTime;
    private static boolean rainTimeValid;

    private WeatherSystem() {
    }

    /** Clears the stateful smoothing history used by the client-level sampling path. */
    static synchronized void resetState() {
        hasSample = false;
        lastDimensionSeed = 0;
        lastSampleNanos = 0L;
        smoothedRain = 0.0f;
        smoothedThunder = 0.0f;
        smoothedWetness = 0.0f;
        smoothedSnowResidual = 0.0f;
        smoothedCloudCoverage = 0.0f;
        smoothedCloudDensity = 0.0f;
        smoothedHighCloudCoverage = 0.0f;
        smoothedHighCloudDensity = 0.0f;
        smoothedCumulusWeight = 1.0f;
        smoothedStratusWeight = 0.0f;
        smoothedCumulonimbusWeight = 0.0f;
        lastRainTime = 0.0f;
        rainTimeValid = false;
    }

    /**
     * Samples the current client weather for the render frame. The state is smoothed on the render
     * thread and resets immediately when the dimension changes or the level disappears.
     */
    public static synchronized WeatherState sample(
            @Nullable ClientLevel level, double camX, double camY, double camZ, float partialTick) {
        Tuning tuning = Tuning.fromConfig();
        if (level == null) {
            resetState();
            return compute("off", 0.0f, 0.0f, false, 0L, 0L, camX, camY, camZ, 0, tuning);
        }

        long worldTicks = level.getLevelData().getGameTime();
        int seaLevel = level.getSeaLevel();
        int dimensionSeed = level.dimension().identifier().hashCode();
        boolean canHaveWeather = level.canHaveWeather();
        float clampedPartial = Math.clamp(partialTick, 0.0f, 1.0f);
        float vanillaRain = canHaveWeather ? clamp01(level.getRainLevel(clampedPartial)) : 0.0f;
        float vanillaThunder = canHaveWeather
                ? clamp01(level.getThunderLevel(clampedPartial)) : 0.0f;
        boolean snowBiome = canHaveWeather && level.getPrecipitationAt(
                BlockPos.containing(camX, camY, camZ)) == Biome.Precipitation.SNOW;
        String mode = normalizeMode(CausticaConfig.Rt.Weather.MODE.get());
        return sampleState(mode, vanillaRain, vanillaThunder, snowBiome, worldTicks,
                dimensionSeed, camX, camY, camZ, seaLevel, clampedPartial,
                System.nanoTime(), tuning);
    }

    /**
     * Stateful sampling path with explicit weather inputs and clock. The public client-level path
     * gathers these values from the level and system clock; keeping this entry point package-visible
     * lets tests drive the smoothing state deterministically without a live level.
     */
    static synchronized WeatherState sampleState(
            String mode,
            float vanillaRain,
            float vanillaThunder,
            boolean snowBiome,
            long worldTicks,
            int dimensionSeed,
            double camX,
            double camY,
            double camZ,
            int seaLevel,
            float partialTick,
            long nowNanos,
            Tuning tuning) {
        float clampedPartial = Math.clamp(partialTick, 0.0f, 1.0f);
        Targets targets = targets(normalizeMode(mode), clamp01(vanillaRain), clamp01(vanillaThunder),
                worldTicks, dimensionSeed, tuning);

        long now = nowNanos;
        float dtSeconds = hasSample ? (float) ((now - lastSampleNanos) / 1.0e9) : 0.0f;
        boolean dimensionChanged = hasSample && dimensionSeed != lastDimensionSeed;
        boolean snowing = snowBiome && targets.precipitation() > 0.0f;
        float targetWetness = tuning.rainWetnessEnabled() && !snowing
                ? targets.precipitation() : 0.0f;
        double elapsedSeconds = Math.max(worldTicks, 0L) / 20.0 + clampedPartial / 20.0;
        float rainTime = tuning.precisionWrap()
                ? wrapSeconds(elapsedSeconds, RAIN_TIME_WRAP_SECONDS)
                : (float) elapsedSeconds;
        float previousRainTime = rainTime;
        boolean resetWeather = !hasSample || dimensionChanged || dtSeconds < 0.0f;
        boolean longGap = false;
        if (resetWeather) {
            smoothedRain = targets.precipitation();
            smoothedThunder = targets.thunder();
            // A new level or dimension starts dry; wetness then builds at WETNESS_BUILD_SECONDS instead
            // of inheriting the previous world's water film.
            smoothedWetness = 0.0f;
            smoothedSnowResidual = 0.0f;
            lastRainTime = rainTime;
            rainTimeValid = true;
        } else if (dtSeconds > 0.0f) {
            // A render stall must not erase a wet surface. Rain and thunder may snap to the current
            // weather targets after a long gap, but the film advances by the bounded sample delta so
            // its configured build/dry time remains continuous across hitches.
            longGap = dtSeconds > 1.0f;
            dtSeconds = Math.min(dtSeconds, MAX_SAMPLE_DELTA_SECONDS);
            if (longGap) {
                smoothedRain = targets.precipitation();
                smoothedThunder = targets.thunder();
            } else {
                smoothedRain = approach(smoothedRain, targets.precipitation(), dtSeconds,
                        tuning.transitionSeconds());
                smoothedThunder = approach(smoothedThunder, targets.thunder(), dtSeconds,
                        tuning.transitionSeconds());
            }
            smoothedWetness = stepWetness(smoothedWetness, targetWetness, dtSeconds,
                    tuning.wetnessBuildSeconds(), tuning.wetnessDrySeconds());
            if (snowing) {
                smoothedSnowResidual = approach(smoothedSnowResidual,
                        clamp01(targets.precipitation()), dtSeconds, 2.0f);
            } else {
                float meltSeconds = Math.max(tuning.wetnessDrySeconds() * 0.35f, 4.0f);
                smoothedSnowResidual = stepWetness(smoothedSnowResidual, 0.0f, dtSeconds,
                        1.0f, meltSeconds);
            }
            if (rainTimeValid && rainTime >= lastRainTime && rainTime - lastRainTime <= 0.25f) {
                previousRainTime = lastRainTime;
            }
            lastRainTime = rainTime;
        }
        // Snow suppresses the water film immediately. This is deliberately stronger than ordinary
        // drying: a snow-covered surface cannot remain visibly wet.
        if (snowing) {
            smoothedWetness = 0.0f;
        }

        CloudState targetClouds = cloudTargets(smoothedRain, smoothedThunder, tuning);
        boolean snapClouds = resetWeather || longGap || !tuning.cloudSmoothTransitions()
                || !(tuning.cloudTransitionSeconds() > 1.0e-4f);
        if (snapClouds) {
            smoothedCloudCoverage = targetClouds.coverage();
            smoothedCloudDensity = targetClouds.density();
            smoothedHighCloudCoverage = targetClouds.highCoverage();
            smoothedHighCloudDensity = targetClouds.highDensity();
            smoothedCumulusWeight = targetClouds.cumulusWeight();
            smoothedStratusWeight = targetClouds.stratusWeight();
            smoothedCumulonimbusWeight = targetClouds.cumulonimbusWeight();
        } else if (dtSeconds > 0.0f) {
            float cloudTransition = tuning.cloudTransitionSeconds();
            smoothedCloudCoverage = approach(smoothedCloudCoverage, targetClouds.coverage(),
                    dtSeconds, cloudTransition);
            smoothedCloudDensity = approach(smoothedCloudDensity, targetClouds.density(),
                    dtSeconds, cloudTransition);
            smoothedHighCloudCoverage = approach(smoothedHighCloudCoverage,
                    targetClouds.highCoverage(), dtSeconds, cloudTransition);
            smoothedHighCloudDensity = approach(smoothedHighCloudDensity,
                    targetClouds.highDensity(), dtSeconds, cloudTransition);
            smoothedCumulusWeight = approach(smoothedCumulusWeight, targetClouds.cumulusWeight(),
                    dtSeconds, cloudTransition);
            smoothedStratusWeight = approach(smoothedStratusWeight, targetClouds.stratusWeight(),
                    dtSeconds, cloudTransition);
            smoothedCumulonimbusWeight = approach(smoothedCumulonimbusWeight,
                    targetClouds.cumulonimbusWeight(), dtSeconds, cloudTransition);
        }
        if (!tuning.cloudsEnabled()) {
            smoothedCloudCoverage = 0.0f;
            smoothedCloudDensity = 0.0f;
            smoothedHighCloudCoverage = 0.0f;
            smoothedHighCloudDensity = 0.0f;
        } else if (!tuning.highCloudsEnabled()) {
            smoothedHighCloudCoverage = 0.0f;
            smoothedHighCloudDensity = 0.0f;
        }
        hasSample = true;
        lastDimensionSeed = dimensionSeed;
        lastSampleNanos = now;

        CloudState smoothedClouds = new CloudState(
                smoothedCloudCoverage, smoothedCloudDensity,
                smoothedHighCloudCoverage, smoothedHighCloudDensity,
                smoothedCumulusWeight, smoothedStratusWeight, smoothedCumulonimbusWeight)
                .normalized();
        return assemble(smoothedRain, smoothedThunder, snowing, dimensionSeed, camX, camY, camZ,
                seaLevel, smoothedWetness, smoothedSnowResidual, elapsedSeconds, rainTime,
                previousRainTime, smoothedClouds, tuning);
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
        float rain = clamp01(targets.precipitation());
        float storm = clamp01(targets.thunder());
        boolean snow = snowBiome && rain > 0.0f;
        float wetness = tuning.rainWetnessEnabled() && !snow ? rain : 0.0f;
        double elapsedSeconds = Math.max(worldTicks, 0L) / 20.0;
        float rainTime = tuning.precisionWrap()
                ? wrapSeconds(elapsedSeconds, RAIN_TIME_WRAP_SECONDS)
                : (float) elapsedSeconds;
        float snowResidual = snow ? clamp01(rain) : 0.0f;
        CloudState clouds = cloudTargets(rain, storm, tuning);
        return assemble(targets.precipitation(), targets.thunder(), snow, dimensionSeed,
                camX, camY, camZ, seaLevel, wetness, snowResidual, elapsedSeconds, rainTime,
                rainTime, clouds, tuning);
    }

    private static WeatherState assemble(
            float precipitation,
            float thunder,
            boolean snowing,
            long dimensionSeed,
            double camX,
            double camY,
            double camZ,
            int seaLevel,
            float wetness,
            float snowResidual,
            double elapsedSeconds,
            float rainTime,
            float previousRainTime,
            CloudState clouds,
            Tuning tuning) {
        float rain = clamp01(precipitation);
        float storm = clamp01(thunder);
        boolean snow = snowing;
        float effectiveWetness = tuning.rainWetnessEnabled() && !snow ? clamp01(wetness) : 0.0f;
        float puddleCoverage = clamp01(effectiveWetness * tuning.puddleCoverage());
        float effectiveRain = snow ? 0.0f : rain;

        // clouds.enabled is the master volumetric-cloud switch. The high deck adds a second layer
        // inside that feature, so turning clouds off must hide both decks.
        boolean highCloudsEnabled = tuning.cloudsEnabled() && tuning.highCloudsEnabled();
        float coverage = tuning.cloudsEnabled() ? clamp01(clouds.coverage()) : 0.0f;
        float density = tuning.cloudsEnabled() ? clamp01(clouds.density()) : 0.0f;
        float highCloudCoverage = highCloudsEnabled ? clamp01(clouds.highCoverage()) : 0.0f;
        float highCloudDensity = highCloudsEnabled ? clamp01(clouds.highDensity()) : 0.0f;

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
        Lightning lightning = tuning.lightningEnabled()
                ? lightningAt(elapsedSeconds, storm, dimensionSeed, tuning.lightningStrength())
                : Lightning.NONE;
        float animationSeconds;
        float windOffsetX;
        float windOffsetZ;
        if (tuning.precisionWrap()) {
            animationSeconds = wrapSeconds(elapsedSeconds, CLOUD_ANIMATION_WRAP_SECONDS);
            windOffsetX = wrapPeriod((double) windX * elapsedSeconds, WIND_PERIOD_BLOCKS);
            windOffsetZ = wrapPeriod((double) windZ * elapsedSeconds, WIND_PERIOD_BLOCKS);
        } else {
            float unwrappedSeconds = (float) elapsedSeconds;
            animationSeconds = unwrappedSeconds;
            windOffsetX = wrapPeriod((double) (windX * unwrappedSeconds), WIND_PERIOD_BLOCKS);
            windOffsetZ = wrapPeriod((double) (windZ * unwrappedSeconds), WIND_PERIOD_BLOCKS);
        }

        return new WeatherState(
                tuning.cloudsEnabled(),
                tuning.fogEnabled(),
                coverage,
                density,
                (float) ((double) seaLevel + tuning.cloudBaseAltitude() - camY),
                tuning.cloudThickness(),
                windX,
                windZ,
                windOffsetX,
                windOffsetZ,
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
                lightning.intensity(),
                lightning.dirX(),
                lightning.dirZ(),
                sunTransmittance,
                snow,
                snowResidual,
                anchor(camX),
                anchor(camZ),
                highCloudsEnabled,
                highCloudCoverage,
                highCloudDensity,
                (float) ((double) seaLevel + tuning.highCloudBaseAltitude() - camY),
                tuning.highCloudThickness(),
                tuning.highCloudDetail(),
                stormSunTransmittance,
                stormSkyScale,
                new WeatherState.Rain(
                        tuning.realisticRainEnabled(),
                        tuning.rainWetnessEnabled(),
                        tuning.realisticRainEnabled() ? effectiveRain : 0.0f,
                        effectiveWetness,
                        puddleCoverage,
                        rainTime,
                        previousRainTime,
                        tuning.rainDensity(),
                        tuning.rainSpeed(),
                        tuning.rainStreakLength(),
                        tuning.rainSplashStrength(),
                        tuning.rainSplashRadius(),
                        tuning.rainMaxDistance(),
                        tuning.wetnessStrength(),
                        tuning.wetnessRoughness(),
                        tuning.puddleRippleStrength()),
                clouds.cumulusWeight(),
                clouds.stratusWeight(),
                clouds.cumulonimbusWeight());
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

    /**
     * Advances the wetness film at the configured build/dry rate. The rate is linear so the configured
     * seconds describe the time to traverse the full wet/dry interval; clamping at the target keeps a
     * changing rain level from overshooting.
     */
    static float stepWetness(float current, float target, float dtSeconds,
                             float buildSeconds, float drySeconds) {
        current = clamp01(current);
        target = clamp01(target);
        if (!(dtSeconds > 0.0f)) {
            return current;
        }
        float duration = target > current ? buildSeconds : drySeconds;
        if (!(duration > 1.0e-4f)) {
            return target;
        }
        float maxDelta = dtSeconds / duration;
        return clamp01(current + Math.clamp(target - current, -maxDelta, maxDelta));
    }

    private static float anchor(double coordinate) {
        if (!Double.isFinite(coordinate)) {
            return 0.0f;
        }
        return (float) Math.floorMod((long) Math.floor(coordinate), ANCHOR_PERIOD);
    }

    static float wrapPeriod(double value, double period) {
        if (!Double.isFinite(value) || !(period > 0.0)) {
            return 0.0f;
        }
        double wrapped = value % period;
        if (wrapped < 0.0) {
            wrapped += period;
        }
        if (wrapped >= period) {
            wrapped = 0.0;
        }
        return (float) wrapped;
    }

    static float wrapSeconds(double seconds, double period) {
        if (!Double.isFinite(seconds)) {
            return 0.0f;
        }
        return wrapPeriod(Math.max(seconds, 0.0), period);
    }

    record Lightning(float intensity, float dirX, float dirZ) {
        private static final Lightning NONE = new Lightning(0.0f, 1.0f, 0.0f);
    }

    /**
     * Deterministic lightning flash envelope for a world timestamp. Each 3.2 s slot hashes its seed with
     * the dimension to decide whether a strike occurs, placing a main return stroke plus two rapid
     * re-strokes inside a 0.95 s envelope. Thunder gates the strike probability and scales intensity.
     */
    static Lightning lightningAt(double seconds, float thunder, long dimensionSeed, float strength) {
        if (!(thunder > 0.08f) || !(strength > 0.0f) || !Double.isFinite(seconds)) {
            return Lightning.NONE;
        }
        double slotPosition = Math.max(seconds, 0.0) / LIGHTNING_SLOT_SECONDS;
        long slot = (long) Math.floor(slotPosition);
        double slotFraction = slotPosition - slot;
        long slotSeed = (slot * 0x9E3779B97F4A7C15L) ^ dimensionSeed;
        double strikeChance = unitHash(slotSeed ^ 0x243F6A8885A308D3L);
        double strikeProbability = clamp01(thunder * 1.15f - 0.06f);
        if (strikeChance >= strikeProbability) {
            return Lightning.NONE;
        }
        double startFraction = 0.12 + 0.68 * unitHash(slotSeed ^ 0x13198A2E03707344L);
        double tau = (slotFraction - startFraction) * LIGHTNING_SLOT_SECONDS;
        if (tau < 0.0 || tau > LIGHTNING_FLASH_DURATION) {
            return Lightning.NONE;
        }
        double pulse = Math.exp(-tau * 16.0);
        if (tau >= 0.065) {
            pulse += 0.62 * Math.exp(-(tau - 0.065) * 22.0);
        }
        if (tau >= 0.145) {
            pulse += 0.42 * Math.exp(-(tau - 0.145) * 28.0);
        }
        double flicker = 0.88 + 0.12 * Math.sin(tau * 120.0 + unitHash(slotSeed) * 6.2831853);
        double fadeOut = 1.0 - smoothstep((float) (LIGHTNING_FLASH_DURATION * 0.72),
                (float) LIGHTNING_FLASH_DURATION, (float) tau);
        float intensity = (float) Math.min(pulse * flicker * fadeOut * thunder * strength, 2.0);
        double azimuth = unitHash(slotSeed ^ 0xA4093822299F31D0L) * Math.PI * 2.0;
        return new Lightning(intensity, (float) Math.sin(azimuth), (float) Math.cos(azimuth));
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

    private static float finiteNonNegative(float value) {
        return Float.isFinite(value) && value > 0.0f ? value : 0.0f;
    }

    private record CloudState(
            float coverage,
            float density,
            float highCoverage,
            float highDensity,
            float cumulusWeight,
            float stratusWeight,
            float cumulonimbusWeight) {
        private CloudState normalized() {
            float cumulus = finiteNonNegative(cumulusWeight);
            float stratus = finiteNonNegative(stratusWeight);
            float cumulonimbus = finiteNonNegative(cumulonimbusWeight);
            float sum = cumulus + stratus + cumulonimbus;
            if (sum > 1.0e-4f) {
                cumulus /= sum;
                stratus /= sum;
                cumulonimbus /= sum;
            } else {
                cumulus = 1.0f;
                stratus = 0.0f;
                cumulonimbus = 0.0f;
            }
            return new CloudState(clamp01(coverage), clamp01(density),
                    clamp01(highCoverage), clamp01(highDensity),
                    cumulus, stratus, cumulonimbus);
        }
    }

    /**
     * Derives target cloud coverage, density, and style weights from the effective rain and storm
     * intensities. Auto style (0) mirrors the shader thresholds: cumulonimbus at storm >= 0.55,
     * stratus at storm >= 0.18, and cumulus otherwise.
     */
    private static CloudState cloudTargets(float rain, float storm, Tuning tuning) {
        float coverage = 0.0f;
        float density = 0.0f;
        if (tuning.cloudsEnabled()) {
            coverage = clamp01(tuning.cloudCoverage() + 0.38f * rain + 0.16f * storm);
            density = clamp01(tuning.cloudDensity() + 0.12f * rain + 0.18f * storm);
        }
        boolean highCloudsEnabled = tuning.cloudsEnabled() && tuning.highCloudsEnabled();
        float highCloudCoverage = 0.0f;
        float highCloudDensity = 0.0f;
        if (highCloudsEnabled) {
            highCloudCoverage = clamp01(tuning.highCloudCoverage() + 0.12f * rain + 0.05f * storm);
            highCloudDensity = clamp01(tuning.highCloudDensity() + 0.04f * rain + 0.06f * storm);
        }
        int style = tuning.cloudType();
        if (style == 0) {
            style = storm >= 0.55f ? 3 : (storm >= 0.18f ? 2 : 1);
        }
        float cumulus = 0.0f;
        float stratus = 0.0f;
        float cumulonimbus = 0.0f;
        switch (style) {
            case 2 -> stratus = 1.0f;
            case 3 -> cumulonimbus = 1.0f;
            default -> cumulus = 1.0f;
        }
        return new CloudState(coverage, density, highCloudCoverage, highCloudDensity,
                cumulus, stratus, cumulonimbus);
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
            float stormSkyDarkening,
            boolean realisticRainEnabled,
            boolean rainWetnessEnabled,
            float rainDensity,
            float rainSpeed,
            float rainStreakLength,
            float rainSplashStrength,
            float rainSplashRadius,
            float rainMaxDistance,
            float wetnessStrength,
            float wetnessRoughness,
            float wetnessBuildSeconds,
            float wetnessDrySeconds,
            float puddleCoverage,
            float puddleRippleStrength,
            boolean precisionWrap,
            boolean lightningEnabled,
            float lightningStrength,
            int cloudType,
            boolean cloudSmoothTransitions,
            float cloudTransitionSeconds) {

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
            cloudLightSteps = Math.clamp(cloudLightSteps, 0, 16);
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
            rainDensity = clamp(rainDensity, 0.0f, 2.0f);
            rainSpeed = clamp(rainSpeed, 4.0f, 64.0f);
            rainStreakLength = clamp(rainStreakLength, 0.1f, 8.0f);
            rainSplashStrength = clamp01(rainSplashStrength);
            rainSplashRadius = clamp(rainSplashRadius, 0.05f, 1.0f);
            rainMaxDistance = clamp(rainMaxDistance, 8.0f, 128.0f);
            wetnessStrength = clamp01(wetnessStrength);
            wetnessRoughness = clamp(wetnessRoughness, 0.05f, 1.0f);
            wetnessBuildSeconds = clamp(wetnessBuildSeconds, 0.0f, 60.0f);
            wetnessDrySeconds = clamp(wetnessDrySeconds, 1.0f, 600.0f);
            puddleCoverage = clamp01(puddleCoverage);
            puddleRippleStrength = clamp01(puddleRippleStrength);
            lightningStrength = clamp(lightningStrength, 0.0f, 2.0f);
            cloudType = Math.clamp(cloudType, 0, 3);
            cloudTransitionSeconds = clamp(cloudTransitionSeconds, 0.0f, 120.0f);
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
                    CausticaConfig.Rt.Weather.STORM_SKY_DARKENING.value(),
                    CausticaConfig.Rt.Weather.REALISTIC_RAIN.value(),
                    CausticaConfig.Rt.Weather.RAIN_WETNESS.value(),
                    CausticaConfig.Rt.Weather.RAIN_DENSITY.value(),
                    CausticaConfig.Rt.Weather.RAIN_SPEED.value(),
                    CausticaConfig.Rt.Weather.RAIN_STREAK_LENGTH.value(),
                    CausticaConfig.Rt.Weather.RAIN_SPLASH_STRENGTH.value(),
                    CausticaConfig.Rt.Weather.RAIN_SPLASH_RADIUS.value(),
                    CausticaConfig.Rt.Weather.RAIN_MAX_DISTANCE.value(),
                    CausticaConfig.Rt.Weather.WETNESS_STRENGTH.value(),
                    CausticaConfig.Rt.Weather.WETNESS_ROUGHNESS.value(),
                    CausticaConfig.Rt.Weather.WETNESS_BUILD_SECONDS.value(),
                    CausticaConfig.Rt.Weather.WETNESS_DRY_SECONDS.value(),
                    CausticaConfig.Rt.Weather.PUDDLE_COVERAGE.value(),
                    CausticaConfig.Rt.Weather.PUDDLE_RIPPLE_STRENGTH.value(),
                    CausticaConfig.Rt.Weather.PRECISION_WRAP.value(),
                    CausticaConfig.Rt.Weather.LIGHTNING_ENABLED.value(),
                    CausticaConfig.Rt.Weather.LIGHTNING_STRENGTH.value(),
                    CausticaConfig.Rt.Weather.CLOUD_TYPE.value(),
                    CausticaConfig.Rt.Weather.CLOUD_SMOOTH_TRANSITIONS.value(),
                    CausticaConfig.Rt.Weather.CLOUD_TRANSITION_SECONDS.value());
        }

        public static Tuning defaults() {
            return new Tuning(0.0f, 0.0f, 2.0f, true, 0.45f, 0.55f, 128, 64.0f, 1.0f,
                    24, 4, 10.0f, 45.0f, 0.65f, true, 0.0012f, 0, 0.012f, 512.0f,
                    true, 0.28f, 0.32f, 320, 56.0f, 1.7f, 0.85f, 0.72f,
                    true, true, 1.0f, 18.0f, 1.5f, 0.5f, 0.35f, 64.0f,
                    0.8f, 0.35f, 3.0f, 90.0f, 0.35f, 0.5f, true, true, 1.0f,
                    0, true, 20.0f);
        }

        private static float clamp(float value, float min, float max) {
            return Math.clamp(Float.isFinite(value) ? value : min, min, max);
        }
    }
}
