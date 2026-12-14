package dev.comfyfluffy.caustica.rt.material;

import java.util.ArrayList;
import java.util.List;

/** CPU-side canonical material texels and semantic mip reduction. All channels are physical values. */
final class RtMaterialTextureData {
    static final int CHANNELS = 4;

    // sRGB byte -> linear float. Every decode/summary input is 8-bit, so the exact transfer function
    // collapses to one 256-entry table instead of a Math.pow per texel on the reload path.
    private static final float[] SRGB_TO_LINEAR = new float[256];

    static {
        for (int i = 0; i < 256; i++) {
            float value = i / 255.0f;
            SRGB_TO_LINEAR[i] = value <= 0.04045f ? value / 12.92f
                    : (float) Math.pow((value + 0.055f) / 1.055f, 2.4f);
        }
    }

    static float srgbToLinear(int value8) {
        return SRGB_TO_LINEAR[value8 & 0xFF];
    }

    private RtMaterialTextureData() {
    }

    record Level(int width, int height, float[] surface0, float[] normalAo, float[] surface1) {
        Level {
            int values = Math.multiplyExact(Math.multiplyExact(width, height), CHANNELS);
            if (width <= 0 || height <= 0 || surface0.length != values
                    || normalAo.length != values || surface1.length != values) {
                throw new IllegalArgumentException("Invalid canonical material level");
            }
        }
    }

    static List<Level> mipChain(Level base, int maxLevel) {
        List<Level> levels = new ArrayList<>(maxLevel + 1);
        levels.add(base);
        while (levels.size() <= maxLevel) {
            levels.add(reduce(levels.get(levels.size() - 1)));
        }
        return levels;
    }

    /**
     * Reduce already-decoded physical channels. Emission is energy-averaged, normals are averaged then
     * renormalized, and lost normal length raises roughness so distant normal detail does not become a
     * falsely smooth surface. Roughness is linear (GGX alpha) throughout — see {@link RtLabPbr}.
     */
    static Level reduce(Level src) {
        int width = Math.max(1, (src.width + 1) / 2);
        int height = Math.max(1, (src.height + 1) / 2);
        float[] surface0 = new float[width * height * CHANNELS];
        float[] normalAo = new float[surface0.length];
        float[] surface1 = new float[surface0.length];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                float alphaSum = 0.0f;
                float metal = 0.0f, emission = 0.0f, sss = 0.0f;
                float nx = 0.0f, ny = 0.0f, nz = 0.0f, ao = 0.0f, heightValue = 0.0f;
                float f0r = 0.0f, f0g = 0.0f, f0b = 0.0f, transmission = 0.0f;
                int samples = 0;
                for (int oy = 0; oy < 2; oy++) {
                    int sy = y * 2 + oy;
                    if (sy >= src.height) continue;
                    for (int ox = 0; ox < 2; ox++) {
                        int sx = x * 2 + ox;
                        if (sx >= src.width) continue;
                        int si = (sy * src.width + sx) * CHANNELS;
                        alphaSum += src.surface0[si];
                        metal += src.surface0[si + 1];
                        emission += src.surface0[si + 2];
                        sss += src.surface0[si + 3];

                        float tx = src.normalAo[si] * 2.0f - 1.0f;
                        float ty = src.normalAo[si + 1] * 2.0f - 1.0f;
                        float tz = (float) Math.sqrt(Math.max(0.0f, 1.0f - tx * tx - ty * ty));
                        nx += tx;
                        ny += ty;
                        nz += tz;
                        ao += src.normalAo[si + 2];
                        heightValue += src.normalAo[si + 3];

                        f0r += src.surface1[si];
                        f0g += src.surface1[si + 1];
                        f0b += src.surface1[si + 2];
                        transmission += src.surface1[si + 3];
                        samples++;
                    }
                }
                float inv = 1.0f / samples;
                nx *= inv;
                ny *= inv;
                nz *= inv;
                float normalLength = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
                if (normalLength > 1.0e-6f) {
                    nx /= normalLength;
                    ny /= normalLength;
                } else {
                    nx = ny = 0.0f;
                }
                int di = (y * width + x) * CHANNELS;
                // Toksvig-style variance term. This is intentionally conservative and monotonic.
                // Both terms are in linear-roughness (GGX alpha) space, which is where normal-map
                // variance adds: alpha behaves like a variance, so averaging and widening are both
                // plain sums here — no perceptual round-trip.
                surface0[di] = clamp01(alphaSum * inv + Math.max(0.0f, 1.0f - normalLength));
                surface0[di + 1] = clamp01(metal * inv);
                surface0[di + 2] = clamp01(emission * inv);
                surface0[di + 3] = clamp01(sss * inv);
                normalAo[di] = clamp01(nx * 0.5f + 0.5f);
                normalAo[di + 1] = clamp01(ny * 0.5f + 0.5f);
                normalAo[di + 2] = clamp01(ao * inv);
                normalAo[di + 3] = clamp01(heightValue * inv);
                surface1[di] = clamp01(f0r * inv);
                surface1[di + 1] = clamp01(f0g * inv);
                surface1[di + 2] = clamp01(f0b * inv);
                surface1[di + 3] = clamp01(transmission * inv);
            }
        }
        return new Level(width, height, surface0, normalAo, surface1);
    }

    static int unorm8(float value) {
        return Math.round(clamp01(value) * 255.0f);
    }

    /**
     * Resamples interleaved float channels to a new resolution using a separable area/box filter.
     * Destination texel footprints are integrated against source texels and renormalized at the
     * borders; when the destination is larger than the source the one-texel box degenerates to a
     * clamped linear reconstruction. Returning {@code src} for an identical resolution preserves
     * the common same-size path without a copy.
     */
    static float[] resample(float[] src, int srcWidth, int srcHeight,
                            int dstWidth, int dstHeight, int channels) {
        if (srcWidth <= 0 || srcHeight <= 0 || dstWidth <= 0 || dstHeight <= 0 || channels <= 0) {
            throw new IllegalArgumentException("Invalid resample dimensions");
        }
        if (src.length != srcWidth * srcHeight * channels) {
            throw new IllegalArgumentException("Resample input length mismatch");
        }
        if (srcWidth == dstWidth && srcHeight == dstHeight) {
            return src;
        }
        AxisTap[] xTaps = axisTaps(srcWidth, dstWidth);
        AxisTap[] yTaps = axisTaps(srcHeight, dstHeight);
        float[] horizontal = new float[dstWidth * srcHeight * channels];
        for (int y = 0; y < srcHeight; y++) {
            for (int dx = 0; dx < dstWidth; dx++) {
                AxisTap tap = xTaps[dx];
                int dstBase = (y * dstWidth + dx) * channels;
                for (int c = 0; c < channels; c++) {
                    float sum = 0.0f;
                    for (int k = 0; k < tap.weights.length; k++) {
                        int srcIndex = ((y * srcWidth + tap.start + k) * channels) + c;
                        sum += src[srcIndex] * tap.weights[k];
                    }
                    horizontal[dstBase + c] = sum;
                }
            }
        }
        float[] result = new float[dstWidth * dstHeight * channels];
        for (int dy = 0; dy < dstHeight; dy++) {
            AxisTap tap = yTaps[dy];
            for (int x = 0; x < dstWidth; x++) {
                int dstBase = (dy * dstWidth + x) * channels;
                for (int c = 0; c < channels; c++) {
                    float sum = 0.0f;
                    for (int k = 0; k < tap.weights.length; k++) {
                        int srcIndex = (((tap.start + k) * dstWidth + x) * channels) + c;
                        sum += horizontal[srcIndex] * tap.weights[k];
                    }
                    result[dstBase + c] = sum;
                }
            }
        }
        return result;
    }

    private record AxisTap(int start, float[] weights) {
    }

    private static AxisTap[] axisTaps(int srcSize, int dstSize) {
        AxisTap[] taps = new AxisTap[dstSize];
        double scale = (double) srcSize / (double) dstSize;
        double halfSupport = 0.5 * Math.max(1.0, scale);
        for (int dst = 0; dst < dstSize; dst++) {
            double center = (dst + 0.5) * scale;
            double lo = center - halfSupport;
            double hi = center + halfSupport;
            int start = Math.max(0, (int) Math.floor(lo));
            int end = Math.min(srcSize, (int) Math.ceil(hi));
            if (start >= end) {
                int nearest = Math.max(0, Math.min(srcSize - 1, (int) Math.floor(center)));
                taps[dst] = new AxisTap(nearest, new float[]{1.0f});
                continue;
            }
            float[] weights = new float[end - start];
            double sum = 0.0;
            for (int i = start; i < end; i++) {
                double overlap = Math.min(hi, i + 1.0) - Math.max(lo, (double) i);
                if (overlap <= 0.0) {
                    overlap = 0.0;
                }
                weights[i - start] = (float) overlap;
                sum += overlap;
            }
            if (sum <= 1.0e-12) {
                int nearest = Math.max(0, Math.min(srcSize - 1, (int) Math.floor(center)));
                taps[dst] = new AxisTap(nearest, new float[]{1.0f});
                continue;
            }
            float inverse = (float) (1.0 / sum);
            for (int i = 0; i < weights.length; i++) {
                weights[i] *= inverse;
            }
            taps[dst] = new AxisTap(start, weights);
        }
        return taps;
    }

    private static float clamp01(float value) {
        return Math.max(0.0f, Math.min(1.0f, value));
    }
}
