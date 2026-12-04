package dev.comfyfluffy.caustica.rt.weather;

/**
 * Immutable per-frame weather values consumed by the ray-tracing shaders.
 *
 * <p>Both cloud decks and the fog layer store heights relative to the camera, so terrain rebasing
 * cannot move their geometry. Wind is in blocks per second, fog density and falloff are per block, and
 * the anchor wraps the camera's world-space XZ position to a small periodic domain for stable noise
 * sampling. Storm transmittance and sky scale are independent of the cloud switches so precipitation
 * still attenuates direct sunlight and darkens the sky when volumetric clouds are disabled.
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
        float sunTransmittance,
        boolean snow,
        float anchorX,
        float anchorZ,
        boolean highCloudsEnabled,
        float highCloudCoverage,
        float highCloudDensity,
        float highCloudBaseRelative,
        float highCloudThickness,
        float highCloudDetailScale,
        float stormSunTransmittance,
        float stormSkyScale) {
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
        animationSeconds = Math.max(finite(animationSeconds, 0.0f), 0.0f);
        cloudDetailScale = clamp(cloudDetailScale, 0.25f, 4.0f);
        cloudSteps = Math.clamp(cloudSteps, 8, 64);
        cloudLightSteps = Math.clamp(cloudLightSteps, 0, 8);
        fogDensity = clamp(fogDensity, 0.0f, 0.1f);
        fogBaseRelative = finite(fogBaseRelative, 0.0f);
        fogFalloff = clamp(fogFalloff, 0.0f, 0.1f);
        fogMaxDistance = clamp(fogMaxDistance, 32.0f, 2048.0f);
        precipitation = clamp01(precipitation);
        thunder = clamp01(thunder);
        sunTransmittance = clamp01(sunTransmittance);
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
}
