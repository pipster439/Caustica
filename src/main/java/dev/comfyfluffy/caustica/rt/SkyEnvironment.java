package dev.comfyfluffy.caustica.rt;

import org.jspecify.annotations.Nullable;

/**
 * Dimension-to-sky-mode mapping and effective weather overrides for non-Earth dimensions.
 *
 * <p>Sky modes are encoded in {@code WorldPush.skyLook2.x}: {@value #EARTH} for Earth and any other
 * dimension, {@value #NETHER} for {@code minecraft:the_nether}, and {@value #END} for
 * {@code minecraft:the_end}. Keeping the mapping and override policy here makes them pure and
 * unit-testable without loading client level classes.
 */
public final class SkyEnvironment {
    public static final int EARTH = 0;
    public static final int NETHER = 1;
    public static final int END = 2;

    public static final String NETHER_DIMENSION_ID = "minecraft:the_nether";
    public static final String END_DIMENSION_ID = "minecraft:the_end";

    /** Uniform crimson atmospheric haze density floor for the Nether, in 1/block. */
    public static final float NETHER_MIN_FOG_DENSITY = 0.005f;

    private SkyEnvironment() {
    }

    /** Maps a dimension identifier to its sky mode; null and unknown identifiers map to Earth. */
    public static int skyMode(@Nullable String dimensionId) {
        if (NETHER_DIMENSION_ID.equals(dimensionId)) {
            return NETHER;
        }
        if (END_DIMENSION_ID.equals(dimensionId)) {
            return END;
        }
        return EARTH;
    }

    public static boolean isNonEarth(int skyMode) {
        return skyMode == NETHER || skyMode == END;
    }

    public static String skyModeName(int skyMode) {
        return switch (skyMode) {
            case NETHER -> "nether";
            case END -> "end";
            default -> "earth";
        };
    }

    /** Volumetric cloud decks are disabled in non-Earth dimensions. */
    public static boolean cloudsAllowed(int skyMode) {
        return !isNonEarth(skyMode);
    }

    /** Shadow-traced sun shafts are disabled in non-Earth dimensions. */
    public static boolean godRaysAllowed(int skyMode) {
        return !isNonEarth(skyMode);
    }

    /**
     * Effective surface-fog switch: Nether haze is always active, End disables fog, and Earth keeps
     * the configured switch.
     */
    public static boolean effectiveFogEnabled(int skyMode, boolean configuredFogEnabled) {
        return switch (skyMode) {
            case NETHER -> true;
            case END -> false;
            default -> configuredFogEnabled;
        };
    }

    /** Effective surface-fog density: Nether enforces a uniform crimson haze floor; End is clear. */
    public static float effectiveFogDensity(int skyMode, float configuredFogDensity) {
        return switch (skyMode) {
            case NETHER -> Math.max(configuredFogDensity, NETHER_MIN_FOG_DENSITY);
            case END -> 0f;
            default -> configuredFogDensity;
        };
    }

    /** Effective surface-fog height falloff: Nether haze is height-uniform; End has no fog. */
    public static float effectiveFogFalloff(int skyMode, float configuredFalloff) {
        return switch (skyMode) {
            case NETHER, END -> 0f;
            default -> configuredFalloff;
        };
    }

    /** Nether/End haze is not suppressed by roofs or cave ceilings. */
    public static float effectiveFogOcclusion(int skyMode, float configuredOcclusion) {
        return isNonEarth(skyMode) ? 0f : configuredOcclusion;
    }

    /** Cave dust is disabled in non-Earth dimensions so Nether haze stays bright and End stays clear. */
    public static float effectiveCaveDustDensity(int skyMode, boolean enabled, float configuredDensity) {
        if (isNonEarth(skyMode)) {
            return 0f;
        }
        return enabled ? configuredDensity : 0f;
    }

    /** Only Earth fog/dust needs the roof heightmap; non-Earth overrides never query it. */
    public static boolean needRoofHeightmap(int skyMode, boolean earthFogOrCaveDustActive) {
        return skyMode == EARTH && earthFogOrCaveDustActive;
    }
}
