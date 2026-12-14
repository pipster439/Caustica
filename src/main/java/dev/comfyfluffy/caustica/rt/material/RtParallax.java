package dev.comfyfluffy.caustica.rt.material;

/**
 * CPU reference for the height-based parallax occlusion march used in closest-hit shading. The
 * runtime performs the same march in {@code closest_hit.rchit.slang}; keeping it here lets tests
 * validate ray-direction sign, height depth ordering, and grazing fallbacks deterministically.
 */
final class RtParallax {
    private static final float MIN_VIEW_COS = 0.15f;
    private static final float TOP_HEIGHT = 0.999f;

    private RtParallax() {
    }

    @FunctionalInterface
    interface HeightSampler {
        float height(float u, float v);
    }

    record Offset(float u, float v) {
    }

    static Offset offset(float localU, float localV, float viewT, float viewB, float viewN,
                         int quality, float depthScale, HeightSampler sampler) {
        if (quality < 0 || depthScale <= 0.0f || viewN <= MIN_VIEW_COS) {
            return new Offset(clamp01(localU), clamp01(localV));
        }
        float rayU = -(viewT / Math.max(viewN, MIN_VIEW_COS)) * depthScale;
        float rayV = -(viewB / Math.max(viewN, MIN_VIEW_COS)) * depthScale;
        int steps = quality == 0 ? 4 : (quality == 1 ? 8 : 16);
        float startU = clamp01(localU);
        float startV = clamp01(localV);
        float startH = sampler.height(startU, startV);
        if (startH >= TOP_HEIGHT) {
            return new Offset(startU, startV);
        }
        float invSteps = 1.0f / steps;
        float prevS = 0.0f;
        float hitS = 1.0f;
        boolean found = false;
        for (int i = 1; i <= steps; i++) {
            float s = i * invSteps;
            float u = clamp01(startU + rayU * s);
            float v = clamp01(startV + rayV * s);
            float h = sampler.height(u, v);
            if (s + h >= 1.0f) {
                prevS = (i - 1) * invSteps;
                hitS = s;
                found = true;
                break;
            }
        }
        if (!found) {
            return new Offset(clamp01(startU + rayU), clamp01(startV + rayV));
        }
        float lo = prevS;
        float hi = hitS;
        for (int i = 0; i < 2; i++) {
            float mid = 0.5f * (lo + hi);
            float u = clamp01(startU + rayU * mid);
            float v = clamp01(startV + rayV * mid);
            if (mid + sampler.height(u, v) >= 1.0f) {
                hi = mid;
            } else {
                lo = mid;
            }
        }
        return new Offset(clamp01(startU + rayU * hi), clamp01(startV + rayV * hi));
    }

    private static float clamp01(float value) {
        return Math.max(0.0f, Math.min(1.0f, value));
    }
}
