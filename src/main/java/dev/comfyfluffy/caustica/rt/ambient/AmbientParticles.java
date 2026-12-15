package dev.comfyfluffy.caustica.rt.ambient;

/**
 * Pure classification, colour, and animation helpers for ambient micro-ecology particles.
 *
 * <p>All block recognition uses registry paths so the logic stays independent of bootstrap
 * registries and directly unit-testable. Leaf colours are authored in sRGB 0..255 and converted to
 * packed vertex tint at capture time.
 */
public final class AmbientParticles {
    public static final int KIND_LEAF = 0;
    public static final int KIND_FIREFLY = 1;
    public static final int KIND_MIST = 2;
    public static final int KIND_DRIP = 3;
    public static final int KIND_COUNT = 4;

    public static final int MAX_LEAVES_LOW = 48;
    public static final int MAX_LEAVES_HIGH = 160;
    public static final int MAX_FIREFLIES = 36;
    public static final int MAX_MIST_PUFFS = 96;
    public static final int MAX_DRIP_DROPS = 48;

    public static final int MAX_RIPPLES = 32;
    public static final int MAX_MIST_SOURCES = 24;
    public static final float RIPPLE_LIFETIME_SECONDS = 2.4f;
    public static final float FIREFLY_LIGHT_INTENSITY_CD = 3.6f;
    public static final float FIREFLY_LIGHT_RADIUS_BLOCKS = 3.4f;

    private AmbientParticles() {
    }

    /** True for a leaf block registry path such as {@code oak_leaves} or {@code cherry_leaves}. */
    public static boolean isLeafPath(String path) {
        if (path == null || path.isEmpty() || path.startsWith("potted_")) {
            return false;
        }
        return path.equals("leaves") || path.endsWith("_leaves");
    }

    /** True for the small plants that host night fireflies. */
    public static boolean isFireflyHostPath(String path) {
        if (path == null || path.isEmpty() || path.startsWith("potted_")
                || path.endsWith("_leaves") || path.equals("lily_pad")) {
            return false;
        }
        return path.equals("short_grass") || path.equals("tall_grass") || path.equals("fern")
                || path.equals("large_fern") || path.equals("grass")
                || path.contains("flower") || path.contains("tulip") || path.equals("poppy")
                || path.equals("dandelion") || path.contains("orchid") || path.equals("allium")
                || path.contains("bluet") || path.contains("daisy") || path.contains("lily")
                || path.contains("rose") || path.contains("peony") || path.contains("sunflower")
                || path.contains("lilac") || path.contains("cornflower") || path.contains("azalea");
    }

    /**
     * Species tint (sRGB 0..255) for a leaf block path. Unknown leaf types fall back to oak green.
     *
     * @return packed {@code 0xRRGGBB}
     */
    public static int leafTintRgb(String path) {
        String p = path == null ? "" : path;
        if (p.contains("spruce")) return 0x3E6B4A;
        if (p.contains("birch")) return 0x8FA84E;
        if (p.contains("jungle")) return 0x4FA631;
        if (p.contains("acacia")) return 0x9CA845;
        if (p.contains("dark_oak")) return 0x3F6B2D;
        if (p.contains("mangrove")) return 0x4F8F3A;
        if (p.contains("cherry")) return 0xE9A6C4;
        if (p.contains("pale_oak")) return 0x9AA69B;
        if (p.contains("flowering_azalea")) return 0xB58BC9;
        if (p.contains("azalea")) return 0x6E9C4B;
        return 0x4E7F32;
    }

    /** Packed ARGB white-alpha tint for a species colour. */
    public static int leafArgb(String path) {
        return 0xFF000000 | leafTintRgb(path);
    }

    /**
     * Smooth firefly pulse in {@code [0, 1]}: long dim easing with a soft periodic flare. Keeps
     * billboard emission and the dynamic point-light fade in lock-step.
     */
    public static float fireflyPulse(float time, float phase) {
        float s = (float) Math.sin(time * 1.35f + phase);
        float flare = s * s * s;
        float eased = 0.32f + 0.68f * Math.max(0.0f, flare);
        return Math.clamp(eased, 0.08f, 1.0f);
    }

    /**
     * Leaf flutter offset added to wind drift. Returns one (x, y, z) offset in blocks, scaled by
     * wind speed and storm/flutter phase.
     */
    public static void leafFlutter(float time, float phase, float windSpeed, float[] out) {
        float w = Math.clamp(windSpeed / 10.0f, 0.0f, 2.2f);
        float amp = 0.08f + 0.10f * w;
        out[0] = amp * (float) Math.sin(time * 2.3f + phase * 1.7f)
                + amp * 0.45f * (float) Math.sin(time * 4.1f + phase * 3.1f);
        out[1] = amp * 0.55f * (float) Math.sin(time * 3.3f + phase * 2.3f);
        out[2] = amp * (float) Math.cos(time * 2.0f + phase * 2.9f)
                + amp * 0.40f * (float) Math.sin(time * 3.7f + phase * 4.3f);
    }

    /**
     * Vertical distance fallen after {@code age} seconds under gravity with linear drag.
     */
    public static float dripFallDistance(float age) {
        if (!(age > 0.0f)) {
            return 0.0f;
        }
        // Terminal speed g/k ~ 5.76 blocks/s; closed form of v' = g - k v.
        float g = 9.8f;
        float k = 1.7f;
        return (g / k) * (age - (1.0f - (float) Math.exp(-k * age)) / k);
    }

    /** True when a path is a falling-water style block used for waterfall mist anchoring. */
    public static boolean isWaterfallColumnPath(String path) {
        return "water".equals(path) || "bubble_column".equals(path);
    }

    /** Clamps a world coordinate into the 4096-block periodic water anchor domain. */
    public static double wrapWaterCoordinate(double worldCoordinate) {
        double wrapped = worldCoordinate % 4096.0;
        if (wrapped < 0.0) {
            wrapped += 4096.0;
        }
        return wrapped;
    }
}
