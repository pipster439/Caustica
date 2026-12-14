package dev.comfyfluffy.caustica.rt.light.dynamic;

/** Bit layout shared by the CPU producer and the dynamic-light NEE shader. */
public final class DynamicLightFlags {
    public static final int ACTIVE = 1;
    public static final int WATER_SENSITIVE = 1 << 1;
    public static final int FADING = 1 << 2;

    public static final int SOURCE_HELD = 1 << 3;
    public static final int SOURCE_DROPPED = 1 << 4;
    public static final int SOURCE_BURNING = 1 << 5;
    public static final int SOURCE_MOB = 1 << 6;
    public static final int SOURCE_PROJECTILE = 1 << 7;

    /**
     * Bits 8..15 hold the emitter's source-exclusion radius in 0.01-block units. The low byte is
     * reserved for the active/water/fading and source-category bits above.
     */
    public static final int SOURCE_RADIUS_SHIFT = 8;
    public static final int SOURCE_RADIUS_MASK = 0xFF << SOURCE_RADIUS_SHIFT;
    public static final float SOURCE_RADIUS_QUANTIZATION = 0.01f;
    public static final float MAX_SOURCE_RADIUS = 0xFF * SOURCE_RADIUS_QUANTIZATION;

    /** {@code WorldPush.dynamicLightState.z} bit indicating at least one included light is fading. */
    public static final int STATE_FADE_ACTIVE = 1;
    /** Bits 8..9 of {@code WorldPush.dynamicLightState.z} carry the dynamic-light sampling quality. */
    public static final int STATE_QUALITY_SHIFT = 8;
    public static final int STATE_QUALITY_MASK = 3 << STATE_QUALITY_SHIFT;
    public static final int MIN_QUALITY = 0;
    public static final int MAX_QUALITY = 2;

    private DynamicLightFlags() {
    }

    /** Replace the packed source radius while preserving every low-byte flag. */
    public static int packSourceRadius(int flags, float radius) {
        if (!Float.isFinite(radius) || radius < 0.0f) {
            throw new IllegalArgumentException("source radius must be finite and non-negative");
        }
        int quantized = Math.clamp(Math.round(radius / SOURCE_RADIUS_QUANTIZATION), 0, 0xFF);
        return (flags & ~SOURCE_RADIUS_MASK) | (quantized << SOURCE_RADIUS_SHIFT);
    }

    public static float unpackSourceRadius(int flags) {
        return ((flags & SOURCE_RADIUS_MASK) >>> SOURCE_RADIUS_SHIFT)
                * SOURCE_RADIUS_QUANTIZATION;
    }
}
