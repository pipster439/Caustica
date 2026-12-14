package dev.comfyfluffy.caustica.rt.light.dynamic;

/**
 * A point-light emission profile before configuration scaling. Intensity is luminous intensity in
 * candela and the colour is an ACEScg chromaticity triple; the accumulator normalises its luminance
 * before upload.
 */
public record DynamicLightProfile(
        float intensityCd,
        float radiusBlocks,
        float r,
        float g,
        float b,
        boolean waterSensitive) {
    public DynamicLightProfile {
        if (!Float.isFinite(intensityCd) || intensityCd < 0.0f) {
            throw new IllegalArgumentException("intensityCd must be finite and non-negative");
        }
        if (!Float.isFinite(radiusBlocks) || radiusBlocks <= 0.0f) {
            throw new IllegalArgumentException("radiusBlocks must be finite and positive");
        }
        if (!Float.isFinite(r) || !Float.isFinite(g) || !Float.isFinite(b)) {
            throw new IllegalArgumentException("colour components must be finite");
        }
    }
}
