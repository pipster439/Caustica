package dev.comfyfluffy.caustica.rt.terrain;

import dev.comfyfluffy.caustica.CausticaConfig;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Connected-texture edge matching and UV cropping for full-block faces.
 *
 * <p>When a block matches the configured block-id patterns and its quad spans a full block face,
 * every face edge touching the same block type crops the texture's outer border texel inward. The
 * crop is applied in atlas-space UV before the mesh, material-page, and opacity-micromap inputs are
 * built, so ray-traced reflections and refractions see one continuous surface instead of per-block
 * frames. Pattern matching and UV remapping are pure functions independent of rendering state.
 */
public final class ConnectedTextures {
    public static final float DEFAULT_TEXEL_INSET = 1.0f;
    private static final float EDGE_EPSILON = 0.02f;

    private record AppliesCacheEntry(List<String> patterns, boolean result) {
    }

    private static final ConcurrentHashMap<Block, AppliesCacheEntry> APPLIES_CACHE = new ConcurrentHashMap<>();
    private static boolean lastAuditEnabled;
    private static List<String> lastAuditPatterns;
    private static int auditGeneration = 1;

    private ConnectedTextures() {
    }

    public static boolean enabled() {
        return CausticaConfig.Rt.Materials.CONNECTED_TEXTURES_ENABLED.value();
    }

    public static List<String> patterns() {
        return CausticaConfig.Rt.Materials.CONNECTED_TEXTURES_BLOCKS.get();
    }

    /** True when the block's registry id matches any configured connected-texture pattern. */
    public static boolean applies(BlockState state) {
        if (state == null || !enabled()) {
            return false;
        }
        List<String> patterns = patterns();
        Block block = state.getBlock();
        AppliesCacheEntry cached = APPLIES_CACHE.get(block);
        if (cached != null && cached.patterns == patterns) {
            return cached.result;
        }
        boolean result = matchesAny(blockId(block), patterns);
        APPLIES_CACHE.put(block, new AppliesCacheEntry(patterns, result));
        return result;
    }

    public static String blockId(Block block) {
        Identifier key = BuiltInRegistries.BLOCK.getKey(block);
        return key == null ? "" : key.toString();
    }

    public static boolean matchesAny(String blockId, List<String> patterns) {
        if (blockId == null || blockId.isEmpty() || patterns == null || patterns.isEmpty()) {
            return false;
        }
        for (String pattern : patterns) {
            if (matchesPattern(blockId, pattern)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Match one block id against a pattern. Patterns containing ':' match the full
     * {@code namespace:path} id; patterns without ':' match the path. A leading/trailing '*' acts
     * as a prefix/suffix wildcard and a lone '*' matches every block.
     */
    public static boolean matchesPattern(String blockId, String pattern) {
        if (blockId == null || pattern == null) {
            return false;
        }
        String id = blockId.trim().toLowerCase(Locale.ROOT);
        String pat = pattern.trim().toLowerCase(Locale.ROOT);
        if (pat.isEmpty()) {
            return false;
        }
        if (pat.equals("*")) {
            return true;
        }
        String candidate = pat.indexOf(':') >= 0 ? id : pathOf(id);
        boolean prefixWild = pat.startsWith("*");
        boolean suffixWild = pat.endsWith("*") && pat.length() > 1;
        String core = pat;
        if (prefixWild) {
            core = core.substring(1);
        }
        if (suffixWild) {
            core = core.substring(0, core.length() - 1);
        }
        if (core.isEmpty()) {
            return true;
        }
        if (prefixWild && suffixWild) {
            return candidate.contains(core);
        }
        if (prefixWild) {
            return candidate.endsWith(core);
        }
        if (suffixWild) {
            return candidate.startsWith(core);
        }
        return candidate.equals(core);
    }

    private static String pathOf(String id) {
        int separator = id.indexOf(':');
        return separator >= 0 ? id.substring(separator + 1) : id;
    }

    /** Two adjacent blocks connect only when they are the same block type. */
    public static boolean connected(BlockState self, BlockState neighbor) {
        return self != null && neighbor != null && self.getBlock() == neighbor.getBlock();
    }

    /** Face normal axis index (0 = X, 1 = Y, 2 = Z) for a block face normal. */
    public static int dominantFaceAxis(float nx, float ny, float nz) {
        float ax = Math.abs(nx);
        float ay = Math.abs(ny);
        float az = Math.abs(nz);
        if (ax >= ay && ax >= az) {
            return 0;
        }
        return ay >= az ? 1 : 2;
    }

    /** First tangent axis for a face whose normal is along {@code faceAxis}. */
    public static int tangentA(int faceAxis) {
        return faceAxis == 0 ? 1 : 0;
    }

    /** Second tangent axis for a face whose normal is along {@code faceAxis}. */
    public static int tangentB(int faceAxis) {
        return faceAxis == 2 ? 1 : 2;
    }

    /** World direction across the positive or negative face edge along a tangent axis. */
    public static Direction directionFor(int axis, boolean positive) {
        return switch (axis) {
            case 0 -> positive ? Direction.EAST : Direction.WEST;
            case 1 -> positive ? Direction.UP : Direction.DOWN;
            default -> positive ? Direction.SOUTH : Direction.NORTH;
        };
    }

    /**
     * Crop the UVs of a full-block face on every edge connected to the same block type.
     *
     * @param local     four block-local vertex positions (12 floats: x,y,z per vertex)
     * @param uv        four atlas-space UVs (8 floats: u,v per vertex), modified in place
     * @param axisA     first tangent axis index (0..2)
     * @param axisB     second tangent axis index (0..2)
     * @param connectNegA whether the negative edge along {@code axisA} connects
     * @param connectPosA whether the positive edge along {@code axisA} connects
     * @param connectNegB whether the negative edge along {@code axisB} connects
     * @param connectPosB whether the positive edge along {@code axisB} connects
     * @param texWidth  sprite frame width in texels
     * @param texHeight sprite frame height in texels
     * @param texelInset border width in texels to crop inward
     */
    public static void insetConnectedEdges(float[] local, float[] uv,
                                           int axisA, int axisB,
                                           boolean connectNegA, boolean connectPosA,
                                           boolean connectNegB, boolean connectPosB,
                                           int texWidth, int texHeight, float texelInset) {
        if (local == null || uv == null || local.length < 12 || uv.length < 8
                || !(texelInset > 0.0f)) {
            return;
        }
        if (!connectNegA && !connectPosA && !connectNegB && !connectPosB) {
            return;
        }
        float uMin = Float.POSITIVE_INFINITY;
        float uMax = Float.NEGATIVE_INFINITY;
        float vMin = Float.POSITIVE_INFINITY;
        float vMax = Float.NEGATIVE_INFINITY;
        for (int k = 0; k < 4; k++) {
            float u = uv[k * 2];
            float v = uv[k * 2 + 1];
            uMin = Math.min(uMin, u);
            uMax = Math.max(uMax, u);
            vMin = Math.min(vMin, v);
            vMax = Math.max(vMax, v);
        }
        float uSpan = uMax - uMin;
        float vSpan = vMax - vMin;
        if (!(uSpan > 1.0e-7f) || !(vSpan > 1.0e-7f)) {
            return;
        }
        float[] shifts = new float[8];
        accumulateTangentInset(local, uv, axisA, connectNegA, connectPosA,
                texWidth, texHeight, texelInset, shifts);
        accumulateTangentInset(local, uv, axisB, connectNegB, connectPosB,
                texWidth, texHeight, texelInset, shifts);
        for (int k = 0; k < 4; k++) {
            uv[k * 2] = Math.clamp(uv[k * 2] + shifts[k * 2], uMin, uMax);
            uv[k * 2 + 1] = Math.clamp(uv[k * 2 + 1] + shifts[k * 2 + 1], vMin, vMax);
        }
    }

    /**
     * Accumulate the UV shift for one tangent axis's connected edges along the axis's UV edge
     * vector, so rotated or reflected UV mappings crop inward without sharing stale bounds.
     */
    private static void accumulateTangentInset(float[] local, float[] uv, int axis,
                                               boolean connectNeg, boolean connectPos,
                                               int texWidth, int texHeight, float texelInset,
                                               float[] shifts) {
        if (!connectNeg && !connectPos) {
            return;
        }
        float min = Float.POSITIVE_INFINITY;
        float max = Float.NEGATIVE_INFINITY;
        for (int k = 0; k < 4; k++) {
            float c = local[k * 3 + axis];
            min = Math.min(min, c);
            max = Math.max(max, c);
        }
        if (!(max - min > 1.0e-4f)) {
            return;
        }
        float tol = Math.max(EDGE_EPSILON, (max - min) * 0.02f);
        float negU = 0.0f, negV = 0.0f, posU = 0.0f, posV = 0.0f;
        int negCount = 0, posCount = 0;
        for (int k = 0; k < 4; k++) {
            float c = local[k * 3 + axis];
            if (c <= min + tol) {
                negU += uv[k * 2];
                negV += uv[k * 2 + 1];
                negCount++;
            }
            if (c >= max - tol) {
                posU += uv[k * 2];
                posV += uv[k * 2 + 1];
                posCount++;
            }
        }
        if (negCount == 0 || posCount == 0) {
            return;
        }
        negU /= negCount;
        negV /= negCount;
        posU /= posCount;
        posV /= posCount;
        float edgeU = posU - negU;
        float edgeV = posV - negV;
        float edgeLen = (float) Math.hypot(edgeU, edgeV);
        if (!(edgeLen > 1.0e-7f)) {
            return;
        }
        int texSize = Math.abs(edgeU) >= Math.abs(edgeV)
                ? Math.max(1, texWidth) : Math.max(1, texHeight);
        float frac = Math.min(texelInset / texSize, 0.45f);
        float shiftU = frac * edgeU;
        float shiftV = frac * edgeV;
        for (int k = 0; k < 4; k++) {
            float c = local[k * 3 + axis];
            if (connectNeg && c <= min + tol) {
                shifts[k * 2] += shiftU;
                shifts[k * 2 + 1] += shiftV;
            }
            if (connectPos && c >= max - tol) {
                shifts[k * 2] -= shiftU;
                shifts[k * 2 + 1] -= shiftV;
            }
        }
    }

    /** Returns a generation id that changes whenever the enabled switch or pattern list changes. */
    public static synchronized int auditGeneration() {
        boolean enabled = enabled();
        List<String> patterns = patterns();
        if (lastAuditPatterns == null) {
            lastAuditEnabled = enabled;
            lastAuditPatterns = patterns;
            return auditGeneration;
        }
        if (enabled != lastAuditEnabled || !patterns.equals(lastAuditPatterns)) {
            lastAuditEnabled = enabled;
            lastAuditPatterns = patterns;
            auditGeneration++;
            if (auditGeneration == 0) {
                auditGeneration = 1;
            }
        }
        return auditGeneration;
    }

    /** Compact status string for F3 and visual-test state logs. */
    public static String debugSummary() {
        List<String> patterns = patterns();
        return "ctm=" + (enabled() ? "on" : "off")
                + " patterns=" + patterns.size()
                + " gen=" + auditGeneration();
    }
}
