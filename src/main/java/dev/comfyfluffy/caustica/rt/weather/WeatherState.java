package dev.comfyfluffy.caustica.rt.weather;

/**
 * Immutable per-frame weather values consumed by the ray-tracing shaders.
 *
 * <p>Both cloud decks and the fog layer store heights relative to the camera, so terrain rebasing
 * cannot move their geometry. Wind is in blocks per second and its accumulated horizontal offset is
 * folded modulo the 4096-block periodic cloud domain in double precision, fog density and falloff
 * are per block, and the anchor wraps the camera's world-space XZ position to a small periodic domain
 * for stable noise sampling. Storm transmittance and sky scale are independent of the cloud switches so precipitation
 * still attenuates direct sunlight and darkens the sky when volumetric clouds are disabled. Rain
 * response values are resolved here so the ray-tracing push and the rain composite consume one
 * validated snapshot rather than reading live config independently. Cloud type weights are normalized
 * so the shaders can blend cloud formation profiles continuously.
 */
public record WeatherState(
        boolean cloudsEnabled,
        boolean fogEnabled,
        float cloudCoverage,
        float cloudDensity,
        float cloudBaseRelative,
        float cloudThickness,
        float windX,
        float windZ,
        float windOffsetX,
        float windOffsetZ,
        float animationSeconds,
        float cloudDetailScale,
        int cloudSteps,
        int cloudLightSteps,
        float fogDensity,
        float fogBaseRelative,
        float fogFalloff,
        float fogMaxDistance,
        float precipitation,
        float thunder,
        float lightning,
        float lightningDirX,
        float lightningDirZ,
        float sunTransmittance,
        boolean snow,
        float snowResidual,
        float anchorX,
        float anchorZ,
        boolean highCloudsEnabled,
        float highCloudCoverage,
        float highCloudDensity,
        float highCloudBaseRelative,
        float highCloudThickness,
        float highCloudDetailScale,
        float stormSunTransmittance,
        float stormSkyScale,
        Rain rain,
        float cumulusWeight,
        float stratusWeight,
        float cumulonimbusWeight) {
    private static final float ANCHOR_PERIOD = 4096.0f;
    private static final float MIN_HIGH_CLOUD_THICKNESS = 8.0f;
    private static final float MAX_HIGH_CLOUD_THICKNESS = 128.0f;
    private static final float MIN_CLOUD_DECK_GAP = 2.0f;

    public WeatherState {
        cloudCoverage = clamp01(cloudCoverage);
        cloudDensity = clamp01(cloudDensity);
        cloudBaseRelative = finite(cloudBaseRelative, 0.0f);
        cloudThickness = clamp(cloudThickness, 16.0f, 256.0f);
        windX = finite(windX, 0.0f);
        windZ = finite(windZ, 0.0f);
        windOffsetX = wrapAnchor(windOffsetX);
        windOffsetZ = wrapAnchor(windOffsetZ);
        animationSeconds = Math.max(finite(animationSeconds, 0.0f), 0.0f);
        cloudDetailScale = clamp(cloudDetailScale, 0.25f, 4.0f);
        cloudSteps = Math.clamp(cloudSteps, 8, 64);
        cloudLightSteps = Math.clamp(cloudLightSteps, 0, 16);
        fogDensity = clamp(fogDensity, 0.0f, 0.1f);
        fogBaseRelative = finite(fogBaseRelative, 0.0f);
        fogFalloff = clamp(fogFalloff, 0.0f, 0.1f);
        fogMaxDistance = clamp(fogMaxDistance, 32.0f, 2048.0f);
        precipitation = clamp01(precipitation);
        thunder = clamp01(thunder);
        lightning = Math.clamp(finite(lightning, 0.0f), 0.0f, 2.0f);
        lightningDirX = finite(lightningDirX, 1.0f);
        lightningDirZ = finite(lightningDirZ, 0.0f);
        float dirLength = (float) Math.hypot(lightningDirX, lightningDirZ);
        if (!(dirLength > 1.0e-4f)) {
            lightningDirX = 1.0f;
            lightningDirZ = 0.0f;
        } else {
            lightningDirX /= dirLength;
            lightningDirZ /= dirLength;
        }
        sunTransmittance = clamp01(sunTransmittance);
        snowResidual = clamp01(snowResidual);
        anchorX = wrapAnchor(anchorX);
        anchorZ = wrapAnchor(anchorZ);
        highCloudCoverage = clamp01(highCloudCoverage);
        highCloudDensity = clamp01(highCloudDensity);
        highCloudBaseRelative = finite(highCloudBaseRelative, 0.0f);
        highCloudThickness = clamp(highCloudThickness, MIN_HIGH_CLOUD_THICKNESS, MAX_HIGH_CLOUD_THICKNESS);
        // The compositor treats the two decks as disjoint vertical slabs. Keep the high deck above
        // the low deck's configured top even when the user's two altitude ranges overlap.
        boolean lowDeckPresent = cloudsEnabled && cloudCoverage > 0.0f && cloudDensity > 0.0f;
        if (highCloudsEnabled && lowDeckPresent) {
            highCloudBaseRelative = Math.max(highCloudBaseRelative,
                    cloudBaseRelative + cloudThickness + MIN_CLOUD_DECK_GAP);
        }
        highCloudDetailScale = clamp(highCloudDetailScale, 0.25f, 4.0f);
        stormSunTransmittance = clamp01(stormSunTransmittance);
        stormSkyScale = clamp01(stormSkyScale);
        java.util.Objects.requireNonNull(rain, "rain");
        cumulusWeight = finiteNonNegative(cumulusWeight);
        stratusWeight = finiteNonNegative(stratusWeight);
        cumulonimbusWeight = finiteNonNegative(cumulonimbusWeight);
        float weightSum = cumulusWeight + stratusWeight + cumulonimbusWeight;
        if (weightSum > 1.0e-4f) {
            cumulusWeight /= weightSum;
            stratusWeight /= weightSum;
            cumulonimbusWeight /= weightSum;
        } else {
            cumulusWeight = 1.0f;
            stratusWeight = 0.0f;
            cumulonimbusWeight = 0.0f;
        }
    }

    /** Effective streak intensity, independent of the smoothed surface-wetness amount. */
    public float rainIntensity() {
        return rain.intensity();
    }

    public float wetness() {
        return rain.wetness();
    }

    public float puddleCoverage() {
        return rain.puddleCoverage();
    }

    public float rainTime() {
        return rain.time();
    }

    public float previousRainTime() {
        return rain.previousTime();
    }

    public boolean realisticRainEnabled() {
        return rain.realisticRainEnabled();
    }

    public boolean rainWetnessEnabled() {
        return rain.wetnessEnabled();
    }

    public float rainDensity() {
        return rain.density();
    }

    public float rainSpeed() {
        return rain.speed();
    }

    public float rainStreakLength() {
        return rain.streakLength();
    }

    public float rainSplashStrength() {
        return rain.splashStrength();
    }

    public float rainSplashRadius() {
        return rain.splashRadius();
    }

    public float rainMaxDistance() {
        return rain.maxDistance();
    }

    public float wetnessStrength() {
        return rain.wetnessStrength();
    }

    public float wetnessRoughness() {
        return rain.wetnessRoughness();
    }

    public float puddleRippleStrength() {
        return rain.puddleRippleStrength();
    }

    private static float clamp01(float value) {
        return Math.clamp(finite(value, 0.0f), 0.0f, 1.0f);
    }

    private static float clamp(float value, float min, float max) {
        return Math.clamp(finite(value, min), min, max);
    }

    private static float wrapAnchor(float value) {
        float wrapped = finite(value, 0.0f) % ANCHOR_PERIOD;
        if (wrapped < 0.0f) {
            wrapped += ANCHOR_PERIOD;
        }
        return wrapped == ANCHOR_PERIOD ? 0.0f : wrapped;
    }

    private static float finite(float value, float fallback) {
        return Float.isFinite(value) ? value : fallback;
    }

    private static float finiteNonNegative(float value) {
        return Float.isFinite(value) && value > 0.0f ? value : 0.0f;
    }

    /**
     * Rain configuration and its two time-varying outputs. {@code intensity} is the effective streak
     * intensity after the realistic-rain switch and snow suppression; {@code wetness} remains valid
     * when streaks are disabled because the two features toggle independently. Snow keeps
     * {@link WeatherState#precipitation()} non-zero for the snow particle pass while forcing
     * {@code intensity} and {@code wetness} to zero.
     */
    public record Rain(
            boolean realisticRainEnabled,
            boolean wetnessEnabled,
            float intensity,
            float wetness,
            float puddleCoverage,
            float time,
            float previousTime,
            float density,
            float speed,
            float streakLength,
            float splashStrength,
            float splashRadius,
            float maxDistance,
            float wetnessStrength,
            float wetnessRoughness,
            float puddleRippleStrength) {

        public Rain {
            intensity = realisticRainEnabled ? clamp01(intensity) : 0.0f;
            wetness = wetnessEnabled ? clamp01(wetness) : 0.0f;
            // Puddles are a subset of the wet surface, never an independent water film.
            puddleCoverage = wetnessEnabled
                    ? Math.min(clamp01(puddleCoverage), wetness) : 0.0f;
            time = Math.max(finite(time, 0.0f), 0.0f);
            previousTime = Math.max(finite(previousTime, time), 0.0f);
            previousTime = Math.min(previousTime, time);
            density = clamp(density, 0.0f, 2.0f);
            speed = clamp(speed, 4.0f, 64.0f);
            streakLength = clamp(streakLength, 0.1f, 8.0f);
            splashStrength = clamp01(splashStrength);
            splashRadius = clamp(splashRadius, 0.05f, 1.0f);
            maxDistance = clamp(maxDistance, 8.0f, 128.0f);
            wetnessStrength = clamp01(wetnessStrength);
            wetnessRoughness = clamp(wetnessRoughness, 0.05f, 1.0f);
            puddleRippleStrength = clamp01(puddleRippleStrength);
        }

        public boolean rainActive() {
            return realisticRainEnabled && intensity > 0.0f;
        }

        public boolean wetnessActive() {
            return wetnessEnabled && wetness > 0.0f;
        }
    }
}
