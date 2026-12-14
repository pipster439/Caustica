package dev.comfyfluffy.caustica.rt.light.dynamic;

import java.nio.ByteBuffer;

/**
 * Packed {@code DynamicLightAlias} writer. The Slang std430 record is
 * {@code {uint aliasIndex; float accept}} and occupies exactly 8 bytes, matching
 * {@code LightAlias}.
 */
public final class DynamicLightAliasPacker {
    public static final int BYTES = 8;
    public static final int ALIAS_INDEX_OFFSET = 0;
    public static final int ACCEPT_OFFSET = 4;

    private DynamicLightAliasPacker() {
    }

    public static void write(ByteBuffer dst, int offset, int aliasIndex, float accept) {
        if (offset < 0 || offset > dst.capacity() - BYTES) {
            throw new IndexOutOfBoundsException("DynamicLightAlias write outside buffer");
        }
        dst.putInt(offset + ALIAS_INDEX_OFFSET, aliasIndex);
        dst.putFloat(offset + ACCEPT_OFFSET, accept);
    }
}
