package dev.comfyfluffy.caustica.rt.terrain.lod;

import it.unimi.dsi.fastutil.ints.IntArrayList;

import java.io.IOException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Multi-level 3D voxel hierarchy for one 16x16 chunk column.
 *
 * <p>Levels {@code 1..4} store cubic voxels of {@code 2^level} blocks, each produced by merging
 * {@code 2x2x2} children from the previous level with averaged albedo, side albedo, roughness,
 * metalness, emission, and material flags. Level 0 (single blocks) is consumed while building the
 * hierarchy and is not retained. Every level stores a dense two-bit occupancy kind per cell
 * (empty, opaque, water, lava) plus sparse material entries for voxels that can emit a face;
 * interior solid voxels therefore cost only two bits instead of a full material record.
 *
 * <p>Voxel coordinates are chunk-local horizontally ({@code 0..(16 >> level) - 1}) and relative to
 * the world minimum Y vertically ({@code 0..sectionCount * (16 >> level) - 1}). Exposed entries
 * pack {@code z[0..3]}, {@code x[4..7]}, {@code y[8..18]}, and a 13-bit palette index into one
 * 32-bit word.
 */
public final class LodVoxelHierarchy {
    public static final int MIN_LEVEL = 1;
    public static final int MAX_LEVEL = 4;
    public static final int LEVEL_COUNT = MAX_LEVEL - MIN_LEVEL + 1;
    public static final int KIND_EMPTY = 0;
    public static final int KIND_OPAQUE = 1;
    public static final int KIND_WATER = 2;
    public static final int KIND_LAVA = 3;
    public static final int FLAG_WATER = LodChunkSummary.FLAG_WATER;
    public static final int FLAG_LAVA = LodChunkSummary.FLAG_LAVA;
    public static final int FLAG_EMISSIVE = LodChunkSummary.FLAG_EMISSIVE;
    public static final int MAX_PALETTE = 1 << 13;
    public static final int MAX_SECTIONS = 255;

    private static final int ENTRY_X_SHIFT = 4;
    private static final int ENTRY_Z_MASK = 0xF;
    private static final int ENTRY_X_MASK = 0xF;
    private static final int ENTRY_Y_SHIFT = 8;
    private static final int ENTRY_Y_MASK = 0x7FF;
    private static final int ENTRY_PALETTE_SHIFT = 19;
    private static final int ENTRY_PALETTE_MASK = 0x1FFF;
    private static final int[] NEIGHBOR_X = {1, -1, 0, 0, 0, 0};
    private static final int[] NEIGHBOR_Y = {0, 0, 1, -1, 0, 0};
    private static final int[] NEIGHBOR_Z = {0, 0, 0, 0, 1, -1};

    private final int sectionCount;
    private final long[] paletteMeta;
    private final int[] paletteShade;
    private final long[][] kindBit0;
    private final long[][] kindBit1;
    private final int[][] entries;

    LodVoxelHierarchy(int sectionCount, long[] paletteMeta, int[] paletteShade,
                      long[][] kindBit0, long[][] kindBit1, int[][] entries) {
        if (sectionCount < 1 || sectionCount > MAX_SECTIONS) {
            throw new IllegalArgumentException("Unsupported LOD hierarchy section count " + sectionCount);
        }
        if (paletteMeta.length != paletteShade.length || paletteMeta.length > MAX_PALETTE) {
            throw new IllegalArgumentException("Invalid LOD voxel palette size " + paletteMeta.length);
        }
        if (kindBit0.length != LEVEL_COUNT || kindBit1.length != LEVEL_COUNT
                || entries.length != LEVEL_COUNT) {
            throw new IllegalArgumentException("Expected " + LEVEL_COUNT + " voxel hierarchy levels");
        }
        for (int slot = 0; slot < LEVEL_COUNT; slot++) {
            int level = slot + MIN_LEVEL;
            int dim = voxelDim(level);
            int vertical = sectionCount * dim;
            int cells = dim * dim * vertical;
            int words = (cells + 63) >>> 6;
            if (kindBit0[slot] == null || kindBit0[slot].length != words
                    || kindBit1[slot] == null || kindBit1[slot].length != words) {
                throw new IllegalArgumentException("Invalid occupancy bitset length at LOD level " + level);
            }
            if (entries[slot] == null || entries[slot].length > cells) {
                throw new IllegalArgumentException("Invalid exposed entry count at LOD level " + level);
            }
            for (int entry : entries[slot]) {
                int x = entryX(entry);
                int y = entryY(entry);
                int z = entryZ(entry);
                int paletteIndex = entryPaletteIndex(entry);
                if (x >= dim || z >= dim || y >= vertical || paletteIndex >= paletteMeta.length) {
                    throw new IllegalArgumentException("Out-of-range LOD voxel entry at level " + level);
                }
            }
        }
        this.sectionCount = sectionCount;
        this.paletteMeta = paletteMeta;
        this.paletteShade = paletteShade;
        this.kindBit0 = kindBit0;
        this.kindBit1 = kindBit1;
        this.entries = entries;
    }

    public int sectionCount() {
        return sectionCount;
    }

    public int worldHeightBlocks() {
        return sectionCount * 16;
    }

    public int paletteCount() {
        return paletteMeta.length;
    }

    public static int voxelDim(int level) {
        if (level < MIN_LEVEL || level > MAX_LEVEL) {
            throw new IllegalArgumentException("Unsupported LOD voxel level " + level);
        }
        return 16 >> level;
    }

    public static int voxelSize(int level) {
        return 1 << level;
    }

    public static int levelForStride(int stride) {
        if (stride < 2 || stride > 16 || Integer.bitCount(stride) != 1) {
            throw new IllegalArgumentException("LOD octree stride must be a power of two in 2..16: " + stride);
        }
        return Integer.numberOfTrailingZeros(stride);
    }

    public int verticalCells(int level) {
        return sectionCount * voxelDim(level);
    }

    public int cellCount(int level) {
        int dim = voxelDim(level);
        return dim * dim * verticalCells(level);
    }

    public int kindAt(int level, int x, int y, int z) {
        int dim = voxelDim(level);
        int vertical = sectionCount * dim;
        if (x < 0 || x >= dim || z < 0 || z >= dim || y < 0 || y >= vertical) {
            return KIND_EMPTY;
        }
        int index = (y * dim + z) * dim + x;
        int word = index >>> 6;
        int bit = index & 63;
        int slot = level - MIN_LEVEL;
        int low = (int) ((kindBit0[slot][word] >>> bit) & 1L);
        int high = (int) ((kindBit1[slot][word] >>> bit) & 1L);
        return low | (high << 1);
    }

    public boolean isOpaque(int level, int x, int y, int z) {
        int kind = kindAt(level, x, y, z);
        return kind == KIND_OPAQUE || kind == KIND_LAVA;
    }

    public boolean isWater(int level, int x, int y, int z) {
        return kindAt(level, x, y, z) == KIND_WATER;
    }

    /** Packed exposed entries for {@code level}: coordinate in the low bits, palette index above. */
    public int[] entries(int level) {
        return entries[level - MIN_LEVEL];
    }

    public int entryCount(int level) {
        return entries[level - MIN_LEVEL].length;
    }

    long[] kindBit0Words(int level) {
        return kindBit0[level - MIN_LEVEL];
    }

    long[] kindBit1Words(int level) {
        return kindBit1[level - MIN_LEVEL];
    }

    long paletteMeta(int paletteIndex) {
        return paletteMeta[paletteIndex];
    }

    int paletteShade(int paletteIndex) {
        return paletteShade[paletteIndex];
    }

    public LodVoxelMaterial material(int paletteIndex) {
        if (paletteIndex < 0 || paletteIndex >= paletteMeta.length) {
            throw new IndexOutOfBoundsException("LOD voxel palette index " + paletteIndex);
        }
        return LodVoxelMaterial.fromPacked(paletteMeta[paletteIndex], paletteShade[paletteIndex]);
    }

    /** Material of one exposed voxel, or {@code null} when the voxel is empty or fully enclosed. */
    public LodVoxelMaterial materialAt(int level, int x, int y, int z) {
        if (kindAt(level, x, y, z) == KIND_EMPTY) {
            return null;
        }
        for (int entry : entries[level - MIN_LEVEL]) {
            if (entryX(entry) == x && entryY(entry) == y && entryZ(entry) == z) {
                return material(entryPaletteIndex(entry));
            }
        }
        return null;
    }

    public static int packEntry(int x, int y, int z, int paletteIndex) {
        return ((paletteIndex & ENTRY_PALETTE_MASK) << ENTRY_PALETTE_SHIFT)
                | ((y & ENTRY_Y_MASK) << ENTRY_Y_SHIFT)
                | ((x & ENTRY_X_MASK) << ENTRY_X_SHIFT)
                | (z & ENTRY_Z_MASK);
    }

    public static int entryX(int entry) {
        return (entry >>> ENTRY_X_SHIFT) & ENTRY_X_MASK;
    }

    public static int entryY(int entry) {
        return (entry >>> ENTRY_Y_SHIFT) & ENTRY_Y_MASK;
    }

    public static int entryZ(int entry) {
        return entry & ENTRY_Z_MASK;
    }

    public static int entryPaletteIndex(int entry) {
        return (entry >>> ENTRY_PALETTE_SHIFT) & ENTRY_PALETTE_MASK;
    }

    int encodedBytes() {
        int bytes = 8 + paletteMeta.length * 12;
        for (int slot = 0; slot < LEVEL_COUNT; slot++) {
            bytes += Integer.BYTES
                    + kindBit0[slot].length * Long.BYTES * 2
                    + entries[slot].length * Integer.BYTES;
        }
        return bytes;
    }

    void encode(ByteBuffer buffer) {
        buffer.putInt(sectionCount);
        buffer.putInt(paletteMeta.length);
        for (int i = 0; i < paletteMeta.length; i++) {
            buffer.putLong(paletteMeta[i]);
            buffer.putInt(paletteShade[i]);
        }
        for (int slot = 0; slot < LEVEL_COUNT; slot++) {
            buffer.putInt(entries[slot].length);
            for (long word : kindBit0[slot]) {
                buffer.putLong(word);
            }
            for (long word : kindBit1[slot]) {
                buffer.putLong(word);
            }
            for (int entry : entries[slot]) {
                buffer.putInt(entry);
            }
        }
    }

    static LodVoxelHierarchy decode(ByteBuffer buffer, int byteLength) throws IOException {
        int start = buffer.position();
        try {
            int sectionCount = buffer.getInt();
            if (sectionCount < 1 || sectionCount > MAX_SECTIONS) {
                throw new IOException("Invalid LOD voxel hierarchy section count " + sectionCount);
            }
            int paletteCount = buffer.getInt();
            if (paletteCount < 0 || paletteCount > MAX_PALETTE) {
                throw new IOException("Invalid LOD voxel palette count " + paletteCount);
            }
            long[] paletteMeta = new long[paletteCount];
            int[] paletteShade = new int[paletteCount];
            for (int i = 0; i < paletteCount; i++) {
                paletteMeta[i] = buffer.getLong();
                paletteShade[i] = buffer.getInt();
            }
            long[][] kindBit0 = new long[LEVEL_COUNT][];
            long[][] kindBit1 = new long[LEVEL_COUNT][];
            int[][] entries = new int[LEVEL_COUNT][];
            for (int slot = 0; slot < LEVEL_COUNT; slot++) {
                int level = slot + MIN_LEVEL;
                int dim = voxelDim(level);
                int vertical = sectionCount * dim;
                int cells = dim * dim * vertical;
                int words = (cells + 63) >>> 6;
                int entryCount = buffer.getInt();
                if (entryCount < 0 || entryCount > cells) {
                    throw new IOException("Invalid LOD voxel entry count " + entryCount);
                }
                long[] low = new long[words];
                long[] high = new long[words];
                for (int i = 0; i < words; i++) {
                    low[i] = buffer.getLong();
                }
                for (int i = 0; i < words; i++) {
                    high[i] = buffer.getLong();
                }
                int[] levelEntries = new int[entryCount];
                for (int i = 0; i < entryCount; i++) {
                    levelEntries[i] = buffer.getInt();
                }
                kindBit0[slot] = low;
                kindBit1[slot] = high;
                entries[slot] = levelEntries;
            }
            if (buffer.position() - start != byteLength) {
                throw new IOException("LOD voxel hierarchy payload length mismatch");
            }
            return new LodVoxelHierarchy(sectionCount, paletteMeta, paletteShade,
                    kindBit0, kindBit1, entries);
        } catch (BufferUnderflowException e) {
            throw new IOException("Truncated LOD voxel hierarchy payload", e);
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid LOD voxel hierarchy payload: " + e.getMessage(), e);
        }
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof LodVoxelHierarchy hierarchy)) {
            return false;
        }
        return sectionCount == hierarchy.sectionCount
                && Arrays.equals(paletteMeta, hierarchy.paletteMeta)
                && Arrays.equals(paletteShade, hierarchy.paletteShade)
                && Arrays.deepEquals(kindBit0, hierarchy.kindBit0)
                && Arrays.deepEquals(kindBit1, hierarchy.kindBit1)
                && Arrays.deepEquals(entries, hierarchy.entries);
    }

    @Override
    public int hashCode() {
        int result = 31 * sectionCount + Arrays.hashCode(paletteMeta);
        result = 31 * result + Arrays.hashCode(paletteShade);
        result = 31 * result + Arrays.deepHashCode(kindBit0);
        result = 31 * result + Arrays.deepHashCode(kindBit1);
        return 31 * result + Arrays.deepHashCode(entries);
    }

    private static int kindOf(long meta) {
        int flags = LodVoxelMaterial.flagsOf(meta);
        if ((flags & FLAG_WATER) != 0) {
            return KIND_WATER;
        }
        if ((flags & FLAG_LAVA) != 0) {
            return KIND_LAVA;
        }
        return KIND_OPAQUE;
    }

    /**
     * Mutable level-0 voxel accumulator. Blocks are stored as palette ids and downsampled bottom-up
     * through {@code 2x2x2} merges when {@link #build()} runs.
     */
    public static final class Builder {
        private final int sectionCount;
        private final int heightBlocks;
        private final int[] blocks;
        private final LodMaterialPalette palette = new LodMaterialPalette(MAX_PALETTE);

        public Builder(int sectionCount) {
            if (sectionCount < 1 || sectionCount > MAX_SECTIONS) {
                throw new IllegalArgumentException("Unsupported LOD hierarchy section count " + sectionCount);
            }
            this.sectionCount = sectionCount;
            this.heightBlocks = sectionCount * 16;
            this.blocks = new int[16 * 16 * heightBlocks];
        }

        /** Intern one material and return its one-based block id (zero remains the empty sentinel). */
        public int intern(long meta, int shade) {
            return palette.intern(meta, shade) + 1;
        }

        public void setBlockId(int x, int y, int z, int paletteId) {
            if (x < 0 || x >= 16 || z < 0 || z >= 16 || y < 0 || y >= heightBlocks) {
                throw new IllegalArgumentException("Block coordinate out of range: " + x + "," + y + "," + z);
            }
            blocks[(y * 16 + z) * 16 + x] = Math.max(0, paletteId);
        }

        public void setBlock(int x, int y, int z, LodVoxelMaterial material) {
            if (material == null) {
                setBlockId(x, y, z, 0);
            } else {
                setBlock(x, y, z, material.meta(), material.shade());
            }
        }

        public void setBlock(int x, int y, int z, long meta, int shade) {
            setBlockId(x, y, z, intern(meta, shade));
        }

        public void fill(int minX, int minY, int minZ, int maxX, int maxY, int maxZ,
                         LodVoxelMaterial material) {
            if (material == null) {
                fillId(minX, minY, minZ, maxX, maxY, maxZ, 0);
            } else {
                fillId(minX, minY, minZ, maxX, maxY, maxZ, intern(material.meta(), material.shade()));
            }
        }

        public void fill(int minX, int minY, int minZ, int maxX, int maxY, int maxZ,
                         long meta, int shade) {
            fillId(minX, minY, minZ, maxX, maxY, maxZ, intern(meta, shade));
        }

        private void fillId(int minX, int minY, int minZ, int maxX, int maxY, int maxZ, int paletteId) {
            int x0 = Math.max(0, Math.min(minX, maxX));
            int x1 = Math.min(15, Math.max(minX, maxX));
            int y0 = Math.max(0, Math.min(minY, maxY));
            int y1 = Math.min(heightBlocks - 1, Math.max(minY, maxY));
            int z0 = Math.max(0, Math.min(minZ, maxZ));
            int z1 = Math.min(15, Math.max(minZ, maxZ));
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    int row = (y * 16 + z) * 16;
                    for (int x = x0; x <= x1; x++) {
                        blocks[row + x] = Math.max(0, paletteId);
                    }
                }
            }
        }

        public LodVoxelHierarchy build() {
            long[][] kindBit0 = new long[LEVEL_COUNT][];
            long[][] kindBit1 = new long[LEVEL_COUNT][];
            int[][] entries = new int[LEVEL_COUNT][];
            int[] previous = blocks;
            int previousDim = 16;
            for (int level = MIN_LEVEL; level <= MAX_LEVEL; level++) {
                int dim = 16 >> level;
                int vertical = heightBlocks >> level;
                int cells = dim * dim * vertical;
                int[] current = new int[cells];
                for (int y = 0; y < vertical; y++) {
                    int currentYBase = y * dim * dim;
                    for (int z = 0; z < dim; z++) {
                        int currentRow = currentYBase + z * dim;
                        for (int x = 0; x < dim; x++) {
                            int waterCount = 0;
                            int solidCount = 0;
                            int lavaCount = 0;
                            int upperOpaqueCount = 0;
                            int wR = 0, wG = 0, wB = 0, wRough = 0, wMetal = 0, wEmit = 0;
                            int oR = 0, oG = 0, oB = 0, oSideR = 0, oSideG = 0, oSideB = 0;
                            int uR = 0, uG = 0, uB = 0;
                            int oRough = 0, oMetal = 0, oEmit = 0;
                            for (int dy = 0; dy < 2; dy++) {
                                int py = (y << 1) + dy;
                                for (int dz = 0; dz < 2; dz++) {
                                    int pz = (z << 1) + dz;
                                    int prevRow = (py * previousDim + pz) * previousDim;
                                    int px = x << 1;
                                    for (int dx = 0; dx < 2; dx++) {
                                        int id = previous[prevRow + px + dx];
                                        if (id == 0) {
                                            continue;
                                        }
                                        int paletteIndex = id - 1;
                                        long meta = palette.meta(paletteIndex);
                                        int shade = palette.shade(paletteIndex);
                                        int flags = LodVoxelMaterial.flagsOf(meta);
                                        int albedo = LodVoxelMaterial.albedoOf(meta);
                                        int r = (albedo >>> 16) & 0xFF;
                                        int g = (albedo >>> 8) & 0xFF;
                                        int b = albedo & 0xFF;
                                        int roughness = LodVoxelMaterial.roughnessQOf(meta);
                                        int metalness = LodVoxelMaterial.metalnessQOf(shade);
                                        int emission = LodVoxelMaterial.emissionQOf(shade);
                                        if ((flags & FLAG_WATER) != 0) {
                                            waterCount++;
                                            wR += r;
                                            wG += g;
                                            wB += b;
                                            wRough += roughness;
                                            wMetal += metalness;
                                            wEmit += emission;
                                        } else {
                                            if ((flags & FLAG_LAVA) != 0) {
                                                lavaCount++;
                                            } else {
                                                solidCount++;
                                            }
                                            int side = LodVoxelMaterial.sideAlbedoOf(meta);
                                            oR += r;
                                            oG += g;
                                            oB += b;
                                            if (dy == 1) {
                                                upperOpaqueCount++;
                                                uR += r;
                                                uG += g;
                                                uB += b;
                                            }
                                            oSideR += (side >>> 16) & 0xFF;
                                            oSideG += (side >>> 8) & 0xFF;
                                            oSideB += side & 0xFF;
                                            oRough += roughness;
                                            oMetal += metalness;
                                            oEmit += emission;
                                        }
                                    }
                                }
                            }
                            int opaqueCount = solidCount + lavaCount;
                            boolean water = waterCount > 0 && waterCount >= opaqueCount;
                            if (!water && opaqueCount == 0) {
                                continue;
                            }
                            int albedo;
                            int sideAlbedo;
                            int roughness;
                            int metalness;
                            int emission;
                            int flags;
                            if (water) {
                                int r = average(wR, waterCount);
                                int g = average(wG, waterCount);
                                int b = average(wB, waterCount);
                                albedo = (r << 16) | (g << 8) | b;
                                sideAlbedo = albedo;
                                roughness = average(wRough, waterCount);
                                metalness = 0;
                                emission = 0;
                                flags = FLAG_WATER;
                            } else {
                                // Preserve the visible upper surface crust (grass, snow, sand) when
                                // merging 2x2x2 blocks so subsurface dirt/stone does not wash out
                                // top albedos at coarser octree levels.
                                int r = upperOpaqueCount > 0 ? average(uR, upperOpaqueCount) : average(oR, opaqueCount);
                                int g = upperOpaqueCount > 0 ? average(uG, upperOpaqueCount) : average(oG, opaqueCount);
                                int b = upperOpaqueCount > 0 ? average(uB, upperOpaqueCount) : average(oB, opaqueCount);
                                int sr = average(oSideR, opaqueCount);
                                int sg = average(oSideG, opaqueCount);
                                int sb = average(oSideB, opaqueCount);
                                albedo = (r << 16) | (g << 8) | b;
                                sideAlbedo = (sr << 16) | (sg << 8) | sb;
                                roughness = average(oRough, opaqueCount);
                                metalness = average(oMetal, opaqueCount);
                                emission = average(oEmit, opaqueCount);
                                flags = (emission > 0 ? FLAG_EMISSIVE : 0)
                                        | (lavaCount > solidCount ? FLAG_LAVA : 0);
                            }
                            long meta = LodVoxelMaterial.packMeta(albedo, sideAlbedo, flags, roughness);
                            int shade = LodVoxelMaterial.packShade(metalness, emission);
                            current[currentRow + x] = palette.intern(meta, shade) + 1;
                        }
                    }
                }
                int words = (cells + 63) >>> 6;
                long[] low = new long[words];
                long[] high = new long[words];
                byte[] kinds = new byte[cells];
                for (int index = 0; index < cells; index++) {
                    int id = current[index];
                    if (id == 0) {
                        continue;
                    }
                    int kind = kindOf(palette.meta(id - 1));
                    kinds[index] = (byte) kind;
                    if ((kind & 1) != 0) {
                        low[index >>> 6] |= 1L << (index & 63);
                    }
                    if ((kind & 2) != 0) {
                        high[index >>> 6] |= 1L << (index & 63);
                    }
                }
                IntArrayList exposed = new IntArrayList();
                for (int y = 0; y < vertical; y++) {
                    int yBase = y * dim * dim;
                    for (int z = 0; z < dim; z++) {
                        int row = yBase + z * dim;
                        for (int x = 0; x < dim; x++) {
                            int index = row + x;
                            int id = current[index];
                            if (id == 0) {
                                continue;
                            }
                            int kind = kinds[index] & 0xFF;
                            if (isExposed(kinds, dim, vertical, x, y, z, kind)) {
                                exposed.add(packEntry(x, y, z, id - 1));
                            }
                        }
                    }
                }
                int slot = level - MIN_LEVEL;
                kindBit0[slot] = low;
                kindBit1[slot] = high;
                entries[slot] = exposed.toIntArray();
                previous = current;
                previousDim = dim;
            }
            return new LodVoxelHierarchy(sectionCount, palette.metaArray(), palette.shadeArray(),
                    kindBit0, kindBit1, entries);
        }

        private static boolean isExposed(byte[] kinds, int dim, int vertical,
                                         int x, int y, int z, int kind) {
            for (int direction = 0; direction < 6; direction++) {
                int nx = x + NEIGHBOR_X[direction];
                int ny = y + NEIGHBOR_Y[direction];
                int nz = z + NEIGHBOR_Z[direction];
                if (nx < 0 || nx >= dim || nz < 0 || nz >= dim || ny < 0 || ny >= vertical) {
                    return true;
                }
                int neighbor = kinds[(ny * dim + nz) * dim + nx] & 0xFF;
                if (kind == KIND_OPAQUE) {
                    if (neighbor != KIND_OPAQUE) {
                        return true;
                    }
                } else if (kind == KIND_LAVA) {
                    if (neighbor == KIND_EMPTY || neighbor == KIND_WATER) {
                        return true;
                    }
                } else if (kind == KIND_WATER) {
                    if (neighbor == KIND_EMPTY) {
                        return true;
                    }
                }
            }
            return false;
        }

        private static int average(int sum, int count) {
            return count <= 0 ? 0 : (sum + (count >> 1)) / count;
        }
    }
}
