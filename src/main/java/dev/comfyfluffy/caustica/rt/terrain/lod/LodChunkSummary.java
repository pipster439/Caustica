package dev.comfyfluffy.caustica.rt.terrain.lod;

import java.util.Arrays;

/**
 * Immutable far-terrain summary for one 16x16 chunk.
 *
 * <p>Column words store fixed-point surface/fluid heights, representative linear-BT.709 albedo,
 * roughness, metalness, LOD material flags, emission luminance in cd/m², compact seabed material,
 * and compact side-face albedo for the 2D column mesher. An optional {@link LodVoxelHierarchy}
 * carries the chunk's multi-level 3D voxel hierarchy for the voxel octree mesher. The packed column
 * representation is also the on-disk payload unit; keeping the same quantized values in memory and
 * on disk avoids a second conversion path between extraction, meshing, and cache reloads.
 */
public final class LodChunkSummary {
    public static final int COLUMNS = 16 * 16;
    public static final int WORDS_PER_COLUMN = 4;
    public static final int WORD_COUNT = COLUMNS * WORDS_PER_COLUMN;
    public static final int NO_SURFACE = Short.MIN_VALUE;
    public static final int NO_WATER = Short.MIN_VALUE;
    public static final int FLAG_WATER = 1;
    public static final int FLAG_LAVA = 2;
    public static final int FLAG_EMISSIVE = 4;
    /** Upper bound of the 16-bit emission lane, matching {@code MaterialHeader.features} strength encoding. */
    public static final float MAX_EMISSION = 65504.0f;
    public static final int MAX_EMISSION_Q = 0xFFFF;

    private static final int ALBEDO_MASK = 0x00FF_FFFF;
    private static final int FLAGS_SHIFT = 24;
    private static final int HEIGHT_SCALE = 16;
    private static final int SEABED_PRESENT = 0x8000;
    private static final int EMISSION_MASK = 0xFFFF;
    private static final int SIDE_PRESENT = 0x8000;
    private static final int SIDE_CHANNEL_MASK = 0x1F;

    private final int chunkX;
    private final int chunkZ;
    private final int[] columns;
    private final LodVoxelHierarchy octree;

    public LodChunkSummary(int chunkX, int chunkZ, int[] columns) {
        this(chunkX, chunkZ, columns, null);
    }

    public LodChunkSummary(int chunkX, int chunkZ, int[] columns, LodVoxelHierarchy octree) {
        if (columns.length != WORD_COUNT) {
            throw new IllegalArgumentException("Expected " + WORD_COUNT + " column words, got " + columns.length);
        }
        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
        this.columns = columns.clone();
        this.octree = octree;
    }

    public int chunkX() {
        return chunkX;
    }

    public int chunkZ() {
        return chunkZ;
    }

    /** Multi-level 3D voxel hierarchy for this chunk, or {@code null} for column-only summaries. */
    public LodVoxelHierarchy octree() {
        return octree;
    }

    public boolean hasOctree() {
        return octree != null;
    }

    public int surfaceYQ(int column) {
        return (short) (columns[column * WORDS_PER_COLUMN] & 0xFFFF);
    }

    public int waterYQ(int column) {
        return (short) ((columns[column * WORDS_PER_COLUMN] >>> 16) & 0xFFFF);
    }

    public boolean hasSurface(int column) {
        return surfaceYQ(column) != NO_SURFACE;
    }

    public boolean hasWater(int column) {
        return waterYQ(column) != NO_WATER;
    }

    public float surfaceY(int column) {
        int value = surfaceYQ(column);
        return value == NO_SURFACE ? Float.NaN : value / (float) HEIGHT_SCALE;
    }

    public float waterY(int column) {
        int value = waterYQ(column);
        return value == NO_WATER ? Float.NaN : value / (float) HEIGHT_SCALE;
    }

    public float topY(int column) {
        int surface = surfaceYQ(column);
        int water = waterYQ(column);
        if (surface == NO_SURFACE) {
            return water == NO_WATER ? Float.NaN : water / (float) HEIGHT_SCALE;
        }
        if (water == NO_WATER || surface >= water) {
            return surface / (float) HEIGHT_SCALE;
        }
        return water / (float) HEIGHT_SCALE;
    }

    public int albedo(int column) {
        return columns[column * WORDS_PER_COLUMN + 1] & ALBEDO_MASK;
    }

    public int flags(int column) {
        return (columns[column * WORDS_PER_COLUMN + 1] >>> FLAGS_SHIFT) & 0xFF;
    }

    public int roughnessQ(int column) {
        return columns[column * WORDS_PER_COLUMN + 2] & 0xFF;
    }

    public int metalnessQ(int column) {
        return (columns[column * WORDS_PER_COLUMN + 2] >>> 8) & 0xFF;
    }

    /** Quantized emission luminance in word 3 bits 0..15, matching the shader's 16-bit emission lane. */
    public int emissionQ(int column) {
        return columns[column * WORDS_PER_COLUMN + 3] & EMISSION_MASK;
    }

    /** Emission luminance in cd/m²; zero for non-emissive surfaces. */
    public float emission(int column) {
        return emissionFromQ(emissionQ(column));
    }

    public boolean hasEmission(int column) {
        return emissionQ(column) > 0;
    }

    /** True when word 3 bits 16..31 carry a compact side-face albedo. */
    public boolean hasSideMaterial(int column) {
        return ((columns[column * WORDS_PER_COLUMN + 3] >>> 16) & SIDE_PRESENT) != 0;
    }

    /** Linear 8-bit RGB side-face albedo; zero when no side material was recorded. */
    public int sideAlbedo(int column) {
        int packed = columns[column * WORDS_PER_COLUMN + 3] >>> 16;
        if ((packed & SIDE_PRESENT) == 0) {
            return 0;
        }
        int r = linearChannelFromSrgb8(srgb8From5((packed >>> 10) & SIDE_CHANNEL_MASK));
        int g = linearChannelFromSrgb8(srgb8From5((packed >>> 5) & SIDE_CHANNEL_MASK));
        int b = linearChannelFromSrgb8(srgb8From5(packed & SIDE_CHANNEL_MASK));
        return (r << 16) | (g << 8) | b;
    }

    /** True when the column carries the compact under-water seabed material in word 2 bits 16..31. */
    public boolean hasSeabedMaterial(int column) {
        return ((columns[column * WORDS_PER_COLUMN + 2] >>> 16) & SEABED_PRESENT) != 0;
    }

    /** Linear 8-bit RGB seabed albedo; zero when no seabed material was recorded. */
    public int seabedAlbedo(int column) {
        int packed = columns[column * WORDS_PER_COLUMN + 2] >>> 16;
        if ((packed & SEABED_PRESENT) == 0) {
            return 0;
        }
        int r = ((packed >> 11) & 0xF) * 255 / 15;
        int g = ((packed >> 7) & 0xF) * 255 / 15;
        int b = ((packed >> 3) & 0xF) * 255 / 15;
        return (r << 16) | (g << 8) | b;
    }

    /** Seabed roughness quantized to 0..255; zero when no seabed material was recorded. */
    public int seabedRoughnessQ(int column) {
        int packed = columns[column * WORDS_PER_COLUMN + 2] >>> 16;
        if ((packed & SEABED_PRESENT) == 0) {
            return 0;
        }
        return (packed & 0x7) * 255 / 7;
    }

    public float roughness(int column) {
        return roughnessQ(column) / 255.0f;
    }

    public float metalness(int column) {
        return metalnessQ(column) / 255.0f;
    }

    public float albedoRed(int column) {
        return ((albedo(column) >>> 16) & 0xFF) / 255.0f;
    }

    public float albedoGreen(int column) {
        return ((albedo(column) >>> 8) & 0xFF) / 255.0f;
    }

    public float albedoBlue(int column) {
        return (albedo(column) & 0xFF) / 255.0f;
    }

    /** Internal packed words for the disk codec; callers must not mutate the returned array. */
    int[] words() {
        return columns;
    }

    public int[] copyWords() {
        return columns.clone();
    }

    public static int columnIndex(int localX, int localZ) {
        return (localZ & 15) * 16 + (localX & 15);
    }

    public static long key(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) ^ (chunkZ & 0xFFFF_FFFFL);
    }

    public static int keyX(long key) {
        return (int) (key >> 32);
    }

    public static int keyZ(long key) {
        return (int) key;
    }

    public static int quantizeHeight(float worldY) {
        if (!Float.isFinite(worldY)) {
            return NO_SURFACE;
        }
        long value = Math.round((double) worldY * HEIGHT_SCALE);
        if (value <= NO_SURFACE + 1L) {
            return NO_SURFACE;
        }
        if (value >= Short.MAX_VALUE) {
            return Short.MAX_VALUE;
        }
        return (int) value;
    }

    public static int packLinear(float red, float green, float blue) {
        int r = quantizeUnit(red);
        int g = quantizeUnit(green);
        int b = quantizeUnit(blue);
        return (r << 16) | (g << 8) | b;
    }

    public static int linearChannelFromSrgb8(int value) {
        float srgb = (value & 0xFF) / 255.0f;
        float linear = srgb <= 0.04045f
                ? srgb / 12.92f
                : (float) Math.pow((srgb + 0.055f) / 1.055f, 2.4f);
        return quantizeUnit(linear);
    }

    public static int linearRgbFromSrgb(int rgb) {
        return (linearChannelFromSrgb8(rgb >>> 16) << 16)
                | (linearChannelFromSrgb8(rgb >>> 8) << 8)
                | linearChannelFromSrgb8(rgb);
    }

    public static int quantizeEmission(float cdM2) {
        if (!Float.isFinite(cdM2) || cdM2 <= 0.0f) {
            return 0;
        }
        float clamped = Math.min(MAX_EMISSION, cdM2);
        return Math.round(clamped * (MAX_EMISSION_Q / MAX_EMISSION));
    }

    public static float emissionFromQ(int quantized) {
        return (quantized & EMISSION_MASK) * (MAX_EMISSION / (float) MAX_EMISSION_Q);
    }

    public static int quantizeUnit(float value) {
        if (!Float.isFinite(value) || value <= 0.0f) {
            return 0;
        }
        if (value >= 1.0f) {
            return 255;
        }
        return Math.round(value * 255.0f);
    }

    private static int srgb8From5(int value) {
        return (value * 255 + 15) / 31;
    }

    private static int srgb5FromLinear8(int linear8) {
        float linear = (linear8 & 0xFF) / 255.0f;
        float srgb = linear <= 0.0031308f
                ? linear * 12.92f
                : (float) (1.055 * Math.pow(linear, 1.0 / 2.4) - 0.055);
        return Math.round(quantizeUnit(srgb) * 31 / 255.0f);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof LodChunkSummary summary)) {
            return false;
        }
        return chunkX == summary.chunkX && chunkZ == summary.chunkZ
                && Arrays.equals(columns, summary.columns)
                && java.util.Objects.equals(octree, summary.octree);
    }

    @Override
    public int hashCode() {
        return 31 * (31 * (31 * chunkX + chunkZ) + Arrays.hashCode(columns))
                + java.util.Objects.hashCode(octree);
    }

    /** Mutable extractor-side accumulator; values are quantized exactly once when written. */
    public static final class Builder {
        private final int chunkX;
        private final int chunkZ;
        private final int[] columns = new int[WORD_COUNT];
        private LodVoxelHierarchy octree;

        public Builder(int chunkX, int chunkZ) {
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            for (int column = 0; column < COLUMNS; column++) {
                setSurfaceYQ(column, NO_SURFACE);
                setWaterYQ(column, NO_WATER);
            }
        }

        public void setSurfaceYQ(int column, int quantizedY) {
            int base = column * WORDS_PER_COLUMN;
            columns[base] = (columns[base] & 0xFFFF_0000) | (quantizedY & 0xFFFF);
        }

        public void setWaterYQ(int column, int quantizedY) {
            int base = column * WORDS_PER_COLUMN;
            columns[base] = (columns[base] & 0x0000_FFFF) | ((quantizedY & 0xFFFF) << 16);
        }

        public void setMaterial(int column, int linearAlbedo, float roughness, float metalness, int flags) {
            int base = column * WORDS_PER_COLUMN;
            columns[base + 1] = (linearAlbedo & ALBEDO_MASK) | ((flags & 0xFF) << FLAGS_SHIFT);
            columns[base + 2] = (columns[base + 2] & 0xFFFF_0000)
                    | (quantizeUnit(roughness) & 0xFF)
                    | ((quantizeUnit(metalness) & 0xFF) << 8);
        }

        /** Record the compact under-water floor color and roughness without disturbing the column surface material. */
        public void setSeabedMaterial(int column, int linearAlbedo, float roughness) {
            int r4 = Math.round(quantizeUnit(((linearAlbedo >>> 16) & 0xFF) / 255.0f) * 15 / 255.0f);
            int g4 = Math.round(quantizeUnit(((linearAlbedo >>> 8) & 0xFF) / 255.0f) * 15 / 255.0f);
            int b4 = Math.round(quantizeUnit((linearAlbedo & 0xFF) / 255.0f) * 15 / 255.0f);
            int rough3 = Math.round(Math.clamp(roughness, 0.0f, 1.0f) * 7.0f);
            int packed = SEABED_PRESENT | (r4 << 11) | (g4 << 7) | (b4 << 3) | rough3;
            int base = column * WORDS_PER_COLUMN;
            columns[base + 2] = (columns[base + 2] & 0x0000_FFFF) | (packed << 16);
        }

        /** Record emission luminance in cd/m² without disturbing the other column lanes. */
        public void setEmission(int column, float cdM2) {
            int base = column * WORDS_PER_COLUMN;
            columns[base + 3] = (columns[base + 3] & 0xFFFF_0000)
                    | (quantizeEmission(cdM2) & EMISSION_MASK);
        }

        /** Record a compact side-face albedo in word 3 bits 16..31 without disturbing emission or top material. */
        public void setSideMaterial(int column, int linearAlbedo) {
            int r5 = srgb5FromLinear8((linearAlbedo >>> 16) & 0xFF);
            int g5 = srgb5FromLinear8((linearAlbedo >>> 8) & 0xFF);
            int b5 = srgb5FromLinear8(linearAlbedo & 0xFF);
            int packed = SIDE_PRESENT | (r5 << 10) | (g5 << 5) | b5;
            int base = column * WORDS_PER_COLUMN;
            columns[base + 3] = (columns[base + 3] & 0x0000_FFFF) | (packed << 16);
        }

        public void setOctree(LodVoxelHierarchy octree) {
            this.octree = octree;
        }

        public LodChunkSummary build() {
            return new LodChunkSummary(chunkX, chunkZ, columns, octree);
        }
    }
}
