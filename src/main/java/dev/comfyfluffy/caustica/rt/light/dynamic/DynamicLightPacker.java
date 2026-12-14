package dev.comfyfluffy.caustica.rt.light.dynamic;

import java.nio.ByteBuffer;

/**
 * Packed {@code DynamicLight} writer. The Slang std430 record is
 * {@code {float3 pos; float radius; float3 intensity; uint flags}} and occupies exactly 32 bytes.
 */
public final class DynamicLightPacker {
    public static final int BYTES = 32;
    public static final int POSITION_OFFSET = 0;
    public static final int RADIUS_OFFSET = 12;
    public static final int INTENSITY_OFFSET = 16;
    public static final int FLAGS_OFFSET = 28;

    private DynamicLightPacker() {
    }

    public static void write(ByteBuffer dst, int offset,
                             float x, float y, float z, float radius,
                             float r, float g, float b, int flags) {
        if (offset < 0 || offset > dst.capacity() - BYTES) {
            throw new IndexOutOfBoundsException("DynamicLight write outside buffer");
        }
        dst.putFloat(offset + POSITION_OFFSET, x);
        dst.putFloat(offset + POSITION_OFFSET + 4, y);
        dst.putFloat(offset + POSITION_OFFSET + 8, z);
        dst.putFloat(offset + RADIUS_OFFSET, radius);
        dst.putFloat(offset + INTENSITY_OFFSET, r);
        dst.putFloat(offset + INTENSITY_OFFSET + 4, g);
        dst.putFloat(offset + INTENSITY_OFFSET + 8, b);
        dst.putInt(offset + FLAGS_OFFSET, flags);
    }
}
