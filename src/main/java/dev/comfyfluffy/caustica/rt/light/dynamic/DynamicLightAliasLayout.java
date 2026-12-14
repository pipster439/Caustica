package dev.comfyfluffy.caustica.rt.light.dynamic;

/**
 * Byte layout shared by the dynamic-light publication buffer and the shader-side alias lookup.
 * Lights occupy the leading {@code capacity * 32} bytes; after them sit an 8-byte header
 * ({@code float invWeightSum}, reserved), {@code capacity} 8-byte alias entries, and
 * {@code capacity} 4-byte proposal weights. The shader derives the same offsets from
 * {@code WorldPush.dynamicLightState.y} (capacity).
 */
public final class DynamicLightAliasLayout {
    public static final int HEADER_BYTES = 8;
    public static final int INV_WEIGHT_SUM_OFFSET = 0;
    public static final int WEIGHT_BYTES = 4;

    private DynamicLightAliasLayout() {
    }

    public static int headerOffset(int capacity) {
        return Math.multiplyExact(capacity, DynamicLightPacker.BYTES);
    }

    public static int aliasEntriesOffset(int capacity) {
        return Math.addExact(headerOffset(capacity), HEADER_BYTES);
    }

    public static int aliasEntryOffset(int capacity, int index) {
        return Math.addExact(aliasEntriesOffset(capacity),
                Math.multiplyExact(index, DynamicLightAliasPacker.BYTES));
    }

    public static int weightsOffset(int capacity) {
        return Math.addExact(aliasEntriesOffset(capacity),
                Math.multiplyExact(capacity, DynamicLightAliasPacker.BYTES));
    }

    public static int weightOffset(int capacity, int index) {
        return Math.addExact(weightsOffset(capacity), Math.multiplyExact(index, WEIGHT_BYTES));
    }

    public static int totalBytes(int capacity) {
        return Math.addExact(weightsOffset(capacity), Math.multiplyExact(capacity, WEIGHT_BYTES));
    }
}
