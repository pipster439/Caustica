package dev.comfyfluffy.caustica.rt.light.dynamic;

import dev.comfyfluffy.caustica.rt.gen.WorldPushConstantsData;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class DynamicLightAbiTest {
    @Test
    void dynamicLightRecordMatchesTheFrozenSlangLayout() {
        assertEquals(32, DynamicLightPacker.BYTES);
        ByteBuffer buffer = ByteBuffer.allocate(DynamicLightPacker.BYTES)
                .order(ByteOrder.LITTLE_ENDIAN);

        DynamicLightPacker.write(buffer, 0, 1.0f, 2.0f, 3.0f, 4.0f,
                5.0f, 6.0f, 7.0f, 0x89ABCDEF);

        assertEquals(1.0f, buffer.getFloat(0));
        assertEquals(2.0f, buffer.getFloat(4));
        assertEquals(3.0f, buffer.getFloat(8));
        assertEquals(4.0f, buffer.getFloat(12));
        assertEquals(5.0f, buffer.getFloat(16));
        assertEquals(6.0f, buffer.getFloat(20));
        assertEquals(7.0f, buffer.getFloat(24));
        assertEquals(0x89ABCDEF, buffer.getInt(28));
    }

    @Test
    void frozenPushConstantsKeepTheDynamicAddressAtOffset88() {
        assertEquals(136, WorldPushConstantsData.BYTE_SIZE);
        ByteBuffer buffer = ByteBuffer.allocate(WorldPushConstantsData.BYTE_SIZE)
                .order(ByteOrder.LITTLE_ENDIAN);
        long address = 0x1122334455667788L;

        new WorldPushConstantsData(0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0, address, 0L,
                0L, 0L, 0, 0L)
                .write(buffer);

        assertEquals(address, buffer.getLong(88));
        assertEquals(928, WorldPushData.BYTE_SIZE);
    }
}
