package dev.comfyfluffy.caustica.rt.terrain;

import dev.comfyfluffy.caustica.CausticaConfig;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.CropBlock;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Classification and CPU vertex-displacement math for near-camera waving foliage.
 *
 * <p>The mesh stores one packed metadata word per vertex: bits 0..7 are the {@code KIND_*}
 * category and bits 8..15 are a quantized base-to-tip sway weight. Only vertices with a non-zero
 * kind move; all other geometry stays at its rest position. The displacement is a multi-layer sine
 * and spatial gust field whose amplitude and frequency follow the weather system's wind vector and
 * thunder intensity. Distance from the camera attenuates displacement smoothly to zero at the
 * configured radius so sections crossing the boundary return to rest without a pop.
 */
public final class WavingFoliage {
    public static final int KIND_NONE = 0;
    public static final int KIND_LEAVES = 1;
    public static final int KIND_GRASS = 2;
    public static final int KIND_FLOWER = 3;
    public static final int KIND_VINE = 4;
    public static final int KIND_CROP = 5;

    private static final int KIND_MASK = 0xFF;
    private static final int WEIGHT_SHIFT = 8;
    private static final int WEIGHT_MASK = 0xFF;
    private static final float TAU = (float) (Math.PI * 2.0);
    private static final float INNER_RADIUS_FRACTION = 0.72f;
    private static final int AUDIT_MARGIN_BLOCKS = 24;
    /** Vertical span over which a hanging vine column ramps from anchored top (0) to free tip (1). */
    public static final float VINE_SWAY_SPAN = 4.0f;
    public static final int DOUBLE_SINGLE = 0;
    public static final int DOUBLE_LOWER = 1;
    public static final int DOUBLE_UPPER = 2;

    private static final ConcurrentHashMap<Block, Integer> KIND_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Block, Boolean> UPWARD_VINE_CACHE = new ConcurrentHashMap<>();

    private static boolean lastEnabled;
    private static int lastRadius = -1;
    private static int auditGeneration = 1;

    private WavingFoliage() {
    }

    /** Returns the current foliage audit generation, bumping it when enabled/radius configuration changes. */
    public static synchronized int auditGeneration() {
        boolean enabled = CausticaConfig.Rt.World.WavingFoliage.ENABLED.value();
        int radius = CausticaConfig.Rt.World.WavingFoliage.RADIUS.value();
        if (enabled != lastEnabled || radius != lastRadius) {
            lastEnabled = enabled;
            lastRadius = radius;
            auditGeneration++;
            if (auditGeneration == 0) {
                auditGeneration = 1;
            }
        }
        return auditGeneration;
    }

    /** Radius used to decide which sections keep an update-capable BLAS around the camera. */
    public static float auditRadius() {
        return CausticaConfig.Rt.World.WavingFoliage.RADIUS.value() + AUDIT_MARGIN_BLOCKS;
    }

    /** True when any part of the 16-block section lies within the audit radius of the camera. */
    public static boolean sectionWithinAuditRange(int sox, int soy, int soz,
                                                  double camX, double camY, double camZ) {
        double radius = auditRadius();
        return aabbDistanceSquared(sox, soy, soz, camX, camY, camZ) <= radius * radius;
    }

    /** Squared minimum distance from a point to a 16-block section's axis-aligned bounds. */
    public static double aabbDistanceSquared(int sox, int soy, int soz,
                                             double x, double y, double z) {
        double dx = axisDistance(x, sox);
        double dy = axisDistance(y, soy);
        double dz = axisDistance(z, soz);
        return dx * dx + dy * dy + dz * dz;
    }

    private static double axisDistance(double coordinate, int min) {
        if (coordinate < min) {
            return min - coordinate;
        }
        double max = min + 16.0;
        return coordinate > max ? coordinate - max : 0.0;
    }

    /** Classify a block into a foliage category; results are cached per block. */
    public static int classifyBlock(Block block) {
        if (block == null) {
            return KIND_NONE;
        }
        Integer cached = KIND_CACHE.get(block);
        if (cached != null) {
            return cached;
        }
        int kind = classifyPath(pathOf(block));
        KIND_CACHE.put(block, kind);
        return kind;
    }

    private static String pathOf(Block block) {
        Identifier key = BuiltInRegistries.BLOCK.getKey(block);
        return key == null ? "" : key.getPath();
    }

    static int classifyPath(String path) {
        if (path == null || path.isEmpty() || path.startsWith("potted_")) {
            return KIND_NONE;
        }
        if (path.equals("leaves") || path.endsWith("_leaves")) {
            return KIND_LEAVES;
        }
        if (path.equals("vine") || path.contains("_vine") || path.endsWith("vines")
                || path.contains("_vines") || path.contains("twisting_vine") || path.contains("weeping_vine")) {
            return KIND_VINE;
        }
        if (path.equals("lily_pad")) {
            return KIND_NONE;
        }
        if (path.contains("crop") || path.contains("stem") || path.equals("wheat")
                || path.equals("carrots") || path.equals("potatoes") || path.equals("beetroots")
                || path.equals("nether_wart") || path.equals("cocoa") || path.equals("sweet_berry_bush")
                || path.equals("kelp") || path.equals("kelp_plant")) {
            return KIND_CROP;
        }
        if (path.contains("flower") || path.contains("tulip") || path.equals("poppy")
                || path.equals("dandelion") || path.contains("orchid") || path.equals("allium")
                || path.contains("bluet") || path.contains("daisy") || path.contains("lily")
                || path.contains("rose") || path.contains("peony") || path.contains("sunflower")
                || path.contains("lilac") || path.contains("cornflower") || path.contains("spore_blossom")
                || path.contains("petals") || path.contains("azalea")) {
            return KIND_FLOWER;
        }
        if (path.equals("grass_block")) {
            return KIND_NONE;
        }
        if (path.contains("grass") || path.contains("fern") || path.contains("bush")
                || path.contains("sugar_cane") || path.contains("bamboo") || path.contains("dripleaf")
                || path.contains("hanging_roots")) {
            return KIND_GRASS;
        }
        return KIND_NONE;
    }

    /** Block-model classification; crop blocks are recognized structurally as well as by id. */
    public static int classify(Block block) {
        if (block instanceof CropBlock) {
            return KIND_CROP;
        }
        return classifyBlock(block);
    }

    /** Base-to-tip sway weight for a single-block model at block-local Y in [0, 1]. */
    public static float swayWeight(int kind, float blockLocalY) {
        return swayWeight(kind, blockLocalY, DOUBLE_SINGLE, -1.0f);
    }

    /** True for vine registry paths that grow upward from a base block (twisting vines). */
    public static boolean isUpwardGrowingVinePath(String path) {
        return path != null && path.contains("twisting_vine");
    }

    /** True for vines that grow upward from a base block (twisting vines) rather than hanging. */
    public static boolean isUpwardGrowingVine(Block block) {
        if (block == null) {
            return false;
        }
        return UPWARD_VINE_CACHE.computeIfAbsent(block, b -> isUpwardGrowingVinePath(pathOf(b)));
    }

    /**
     * Base-to-tip sway weight with multi-block continuity.
     *
     * @param doubleHalf        {@link #DOUBLE_SINGLE}, {@link #DOUBLE_LOWER}, or {@link #DOUBLE_UPPER}
     * @param vineAnchorDistance continuous distance from the vine's anchor (depth below the top for
     *                           hanging vines, height above the base for upward twisting vines), or
     *                           negative to use the single-block fallback
     */
    public static float swayWeight(int kind, float blockLocalY, int doubleHalf, float vineAnchorDistance) {
        float y = clamp01(blockLocalY);
        return switch (kind) {
            case KIND_LEAVES -> 1.0f;
            case KIND_VINE -> vineAnchorDistance >= 0.0f
                    ? clamp01(vineAnchorDistance / VINE_SWAY_SPAN)
                    : 1.0f - y;
            case KIND_GRASS, KIND_FLOWER, KIND_CROP -> {
                float height = doubleHalf == DOUBLE_SINGLE ? 1.0f : 2.0f;
                float continuousY = doubleHalf == DOUBLE_UPPER ? y + 1.0f : y;
                float t = clamp01((continuousY - 0.05f) / Math.max(height - 0.10f, 1.0e-3f));
                yield t * t * (3.0f - 2.0f * t);
            }
            default -> 0.0f;
        };
    }

    public static int packMeta(int kind, float weight) {
        int q = Math.clamp(Math.round(clamp01(weight) * 255.0f), 0, 255);
        return (kind & KIND_MASK) | (q << WEIGHT_SHIFT);
    }

    public static int metaKind(int meta) {
        return meta & KIND_MASK;
    }

    public static float metaWeight(int meta) {
        return ((meta >>> WEIGHT_SHIFT) & WEIGHT_MASK) * (1.0f / 255.0f);
    }

    /**
     * Computes one foliage vertex's world-space displacement into {@code out[0..2]}.
     *
     * @param kind       {@code KIND_*} category
     * @param swayWeight base-to-tip weight in [0, 1]
     * @param time       wrapped weather animation time in seconds
     * @param windX      weather wind X in blocks/second
     * @param windZ      weather wind Z in blocks/second
     * @param thunder    storm/thunder intensity in [0, 1]
     * @param strength   user amplitude multiplier
     * @param quality    0 Low (one layer), 1 Medium (two layers), 2 High (three layers + flutter)
     * @param radius     active radius around the camera in blocks
     */
    public static void displacement(double x, double y, double z, int kind, float swayWeight,
                                    float time, float windX, float windZ, float thunder,
                                    float strength, int quality,
                                    double camX, double camY, double camZ, float radius,
                                    float[] out) {
        out[0] = 0.0f;
        out[1] = 0.0f;
        out[2] = 0.0f;
        if (kind <= KIND_NONE || kind > KIND_CROP || !(swayWeight > 0.0f)
                || !(strength > 0.0f) || !(radius > 0.0f)
                || !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
            return;
        }
        float speed = (float) Math.hypot(windX, windZ);
        if (!(speed > 1.0e-4f) || !Float.isFinite(speed)) {
            return;
        }
        float radial = radialWeight(x, y, z, camX, camY, camZ, radius);
        if (!(radial > 0.0f)) {
            return;
        }
        double ux = windX / (double) speed;
        double uz = windZ / (double) speed;
        double cx = -uz;
        double cz = ux;
        float windNorm = Math.clamp(speed / 10.0f, 0.0f, 2.5f);
        float storm = clamp01(thunder);

        float baseAmp;
        float freqMul;
        float vertical;
        switch (kind) {
            case KIND_LEAVES -> {
                baseAmp = 0.075f;
                freqMul = 1.0f;
                vertical = 0.30f;
            }
            case KIND_GRASS -> {
                baseAmp = 0.14f;
                freqMul = 1.22f;
                vertical = 0.16f;
            }
            case KIND_FLOWER -> {
                baseAmp = 0.105f;
                freqMul = 1.12f;
                vertical = 0.20f;
            }
            case KIND_VINE -> {
                baseAmp = 0.09f;
                freqMul = 0.82f;
                vertical = 0.10f;
            }
            default -> {
                baseAmp = 0.075f;
                freqMul = 0.95f;
                vertical = 0.12f;
            }
        }
        float amp = baseAmp * strength * windNorm * (1.0f + 0.65f * storm) * radial * swayWeight;
        if (!(amp > 1.0e-6f)) {
            return;
        }
        int q = Math.clamp(quality, 0, 2);
        float freqScale = (0.55f + 0.55f * windNorm) * (1.0f + 0.28f * storm) * freqMul;

        int bx = (int) Math.floor(x);
        int by = (int) Math.floor(y);
        int bz = (int) Math.floor(z);
        int hash = bx * 374761393 + by * 668265263 + bz * 1274126177;
        hash ^= hash >>> 13;
        hash *= 1274126177;
        hash ^= hash >>> 16;
        float seed = (hash & 0xFFFF) * (TAU / 65536.0f);

        double along = x * ux + z * uz;
        double across = x * cx + z * cz;
        float gust = 0.68f + 0.32f * (float) (Math.sin(along * 0.21 - time * 0.53 + seed * 0.5)
                * Math.sin(across * 0.17 + time * 0.37 + y * 0.11));
        gust = Math.clamp(gust, 0.35f, 1.25f);

        float w1 = (float) Math.sin(along * 0.62 - time * 1.45 * freqScale + seed + y * 0.35);
        float w2 = 0.0f;
        float w3 = 0.0f;
        if (q >= 1) {
            w2 = (float) Math.sin(across * 1.18 - time * 2.25 * freqScale + seed * 1.7 + y * 0.75);
        }
        if (q >= 2) {
            w3 = (float) Math.sin((along * 1.7 + across * 0.8) * 2.35
                    - time * 3.35 * freqScale + seed * 2.3 + y * 1.1);
        }
        float sway;
        if (q <= 0) {
            sway = w1;
        } else if (q == 1) {
            sway = 0.72f * w1 + 0.28f * w2;
        } else {
            sway = 0.58f * w1 + 0.27f * w2 + 0.15f * w3;
        }
        float sideSway = q >= 1 ? 0.32f * w2 : 0.0f;
        float lift = vertical * (0.65f * w1 + (q >= 2 ? 0.35f * w3 : 0.0f));
        float flutter = 0.0f;
        if (q >= 2) {
            flutter = 0.18f * (float) Math.sin(x * 3.1f + y * 4.7f + z * 2.3f
                    - time * 5.5f * freqScale + seed);
        }

        float main = amp * gust * (sway + flutter);
        float side = amp * gust * sideSway;
        float up = amp * gust * lift;
        float dx = (float) (ux * main + cx * side);
        float dy = up;
        float dz = (float) (uz * main + cz * side);
        float maxMagnitude = amp * 1.8f;
        float magnitude = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (magnitude > maxMagnitude && magnitude > 1.0e-6f) {
            float scale = maxMagnitude / magnitude;
            dx *= scale;
            dy *= scale;
            dz *= scale;
        }
        out[0] = dx;
        out[1] = dy;
        out[2] = dz;
    }

    /** Smooth radial falloff: full inside 72% of the radius, zero at the radius edge. */
    public static float radialWeight(double x, double y, double z,
                                     double camX, double camY, double camZ, float radius) {
        double dx = x - camX;
        double dy = y - camY;
        double dz = z - camZ;
        double dist2 = dx * dx + dy * dy + dz * dz;
        double radius2 = (double) radius * radius;
        if (dist2 >= radius2) {
            return 0.0f;
        }
        double inner = radius * (double) INNER_RADIUS_FRACTION;
        if (dist2 <= inner * inner) {
            return 1.0f;
        }
        double dist = Math.sqrt(dist2);
        float t = clamp01((float) ((radius - dist) / Math.max(radius - inner, 1.0e-3)));
        return t * t * (3.0f - 2.0f * t);
    }

    private static float clamp01(float value) {
        return Math.clamp(Float.isFinite(value) ? value : 0.0f, 0.0f, 1.0f);
    }
}
