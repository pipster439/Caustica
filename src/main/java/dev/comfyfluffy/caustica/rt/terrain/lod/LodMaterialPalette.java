package dev.comfyfluffy.caustica.rt.terrain.lod;

import java.util.Arrays;

/**
 * Compact open-addressing interner for packed voxel materials.
 *
 * <p>Materials are keyed by the exact pair of packed meta and shading words, so equal averaged
 * materials share one palette index across all hierarchy levels or across all chunks of a tile.
 * Indices are zero-based; callers that use zero as an empty sentinel store {@code index + 1}.
 */
final class LodMaterialPalette {
    private static final int INITIAL_TABLE_SIZE = 64;

    private final int maxEntries;
    private long[] meta;
    private int[] shade;
    private int count;
    private long[] tableMeta;
    private int[] tableShade;
    private int[] tableId;
    private int mask;

    LodMaterialPalette(int maxEntries) {
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("Palette capacity must be positive: " + maxEntries);
        }
        this.maxEntries = maxEntries;
        this.meta = new long[16];
        this.shade = new int[16];
        this.tableMeta = new long[INITIAL_TABLE_SIZE];
        this.tableShade = new int[INITIAL_TABLE_SIZE];
        this.tableId = new int[INITIAL_TABLE_SIZE];
        this.mask = INITIAL_TABLE_SIZE - 1;
    }

    int intern(long metaValue, int shadeValue) {
        if (count > 0 && count >= maxEntries) {
            return count - 1;
        }
        if ((count + 1) * 2 > tableId.length) {
            rehash(tableId.length << 1);
        }
        int slot = hash(metaValue, shadeValue) & mask;
        while (tableId[slot] != 0) {
            if (tableMeta[slot] == metaValue && tableShade[slot] == shadeValue) {
                return tableId[slot] - 1;
            }
            slot = (slot + 1) & mask;
        }
        if (count >= maxEntries) {
            return count - 1;
        }
        if (count == meta.length) {
            int next = Math.min(maxEntries, Math.max(16, meta.length << 1));
            meta = Arrays.copyOf(meta, next);
            shade = Arrays.copyOf(shade, next);
        }
        meta[count] = metaValue;
        shade[count] = shadeValue;
        tableMeta[slot] = metaValue;
        tableShade[slot] = shadeValue;
        tableId[slot] = count + 1;
        count++;
        return count - 1;
    }

    int count() {
        return count;
    }

    long meta(int index) {
        return meta[index];
    }

    int shade(int index) {
        return shade[index];
    }

    long[] metaArray() {
        return Arrays.copyOf(meta, count);
    }

    int[] shadeArray() {
        return Arrays.copyOf(shade, count);
    }

    private void rehash(int newSize) {
        long[] newTableMeta = new long[newSize];
        int[] newTableShade = new int[newSize];
        int[] newTableId = new int[newSize];
        int newMask = newSize - 1;
        for (int i = 0; i < count; i++) {
            long metaValue = meta[i];
            int shadeValue = shade[i];
            int slot = hash(metaValue, shadeValue) & newMask;
            while (newTableId[slot] != 0) {
                slot = (slot + 1) & newMask;
            }
            newTableMeta[slot] = metaValue;
            newTableShade[slot] = shadeValue;
            newTableId[slot] = i + 1;
        }
        tableMeta = newTableMeta;
        tableShade = newTableShade;
        tableId = newTableId;
        mask = newMask;
    }

    private static int hash(long metaValue, int shadeValue) {
        long h = metaValue * 0x9E37_79B9_7F4A_7C15L ^ ((long) shadeValue * 0xBF58_476D_1CE4_E5B9L);
        h ^= h >>> 32;
        h ^= h >>> 16;
        return (int) h;
    }
}
