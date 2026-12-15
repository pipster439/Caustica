package dev.comfyfluffy.caustica.rt.light.dynamic;

import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.rt.gen.WorldPushConstantsData;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
        assertEquals(168, WorldPushConstantsData.BYTE_SIZE);
        ByteBuffer buffer = ByteBuffer.allocate(WorldPushConstantsData.BYTE_SIZE)
                .order(ByteOrder.LITTLE_ENDIAN);
        long address = 0x1122334455667788L;

        new WorldPushConstantsData(0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0, address, 0L,
                0L, 0L, 0, 0L, 0.9f, 0.008f, 0L, 0L, 0)
                .write(buffer);

        assertEquals(address, buffer.getLong(88));
        assertEquals(0.9f, buffer.getFloat(136));
        assertEquals(0.008f, buffer.getFloat(140));
        assertEquals(960, WorldPushData.BYTE_SIZE);
    }

    @Test
    void aliasTableLayoutFollowsTheFixedCapacityLightRecords() {
        int capacity = RtDynamicLightBuffer.CAPACITY;
        assertEquals(256, capacity);
        assertEquals(8, DynamicLightAliasPacker.BYTES);
        assertEquals(8, DynamicLightAliasLayout.HEADER_BYTES);
        assertEquals(8192, DynamicLightAliasLayout.headerOffset(capacity));
        assertEquals(8200, DynamicLightAliasLayout.aliasEntriesOffset(capacity));
        assertEquals(8200, DynamicLightAliasLayout.aliasEntryOffset(capacity, 0));
        assertEquals(8208, DynamicLightAliasLayout.aliasEntryOffset(capacity, 1));
        assertEquals(10248, DynamicLightAliasLayout.weightsOffset(capacity));
        assertEquals(10248, DynamicLightAliasLayout.weightOffset(capacity, 0));
        assertEquals(11272, DynamicLightAliasLayout.totalBytes(capacity));
        assertEquals(11272, RtDynamicLightBuffer.BYTES);

        ByteBuffer entry = ByteBuffer.allocate(DynamicLightAliasPacker.BYTES)
                .order(ByteOrder.LITTLE_ENDIAN);
        DynamicLightAliasPacker.write(entry, 0, 5, 0.25f);
        assertEquals(5, entry.getInt(DynamicLightAliasPacker.ALIAS_INDEX_OFFSET));
        assertEquals(0.25f, entry.getFloat(DynamicLightAliasPacker.ACCEPT_OFFSET));
    }

    @Test
    void stateFlagsPackDynamicLightQualityBits() {
        RtDynamicLightBuffer buffer = new RtDynamicLightBuffer();
        CausticaConfig.IntSetting quality = CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_QUALITY;
        int previous = quality.value();
        try {
            for (int q = DynamicLightFlags.MIN_QUALITY; q <= DynamicLightFlags.MAX_QUALITY; q++) {
                quality.set(q);
                int flags = buffer.stateFlags();
                assertEquals(q, (flags & DynamicLightFlags.STATE_QUALITY_MASK)
                        >>> DynamicLightFlags.STATE_QUALITY_SHIFT);
                assertTrue((flags & DynamicLightFlags.STATE_FADE_ACTIVE) == 0);
            }
        } finally {
            quality.set(previous);
        }
    }
}
