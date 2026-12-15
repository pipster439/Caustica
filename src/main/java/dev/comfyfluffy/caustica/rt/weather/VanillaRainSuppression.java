package dev.comfyfluffy.caustica.rt.weather;

import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.rt.RtComposite;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.terrain.RtTerrain;

/**
 * Predicate controlling whether vanilla precipitation is hidden while Caustica's ray-traced
 * precipitation path owns the frame.
 *
 * <p>Vanilla rain columns and {@code WaterDropParticle} particles must stay active whenever the
 * vanilla renderer or the vanilla-rain fallback is showing the world, so suppression requires the
 * runtime toggle, the realistic-rain path, a healthy RT context and terrain, and no pending vanilla
 * world fallback.
 */
public final class VanillaRainSuppression {
    private VanillaRainSuppression() {
    }

    /**
     * Pure suppression predicate. Every condition is required: the toggle and realistic-rain switch
     * must be on, RT must be enabled with a ready context and terrain, RT must not have latched a
     * failure, and the renderer must not currently require the vanilla world fallback.
     */
    public static boolean shouldSuppress(boolean toggleEnabled, boolean realisticRain,
            boolean rtEnabled, boolean rtContextReady, boolean rtTerrainReady,
            boolean rtFailed, boolean requiresVanillaFallback) {
        return toggleEnabled && realisticRain && rtEnabled && rtContextReady && rtTerrainReady
                && !rtFailed && !requiresVanillaFallback;
    }

    /** Live predicate sampled by the particle-engine and weather-renderer mixins. */
    public static boolean shouldSuppressVanillaRain() {
        return shouldSuppress(
                CausticaConfig.Rt.Weather.SUPPRESS_VANILLA_PARTICLES.value(),
                CausticaConfig.Rt.Weather.REALISTIC_RAIN.value(),
                RtComposite.enabled(),
                RtContext.currentOrNull() != null,
                RtTerrain.currentOrNull() != null,
                RtComposite.INSTANCE.hasFailed(),
                RtComposite.INSTANCE.requiresVanillaWorldFallback());
    }
}
