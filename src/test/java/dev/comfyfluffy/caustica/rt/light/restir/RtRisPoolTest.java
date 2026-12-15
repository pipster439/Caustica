package dev.comfyfluffy.caustica.rt.light.restir;

import dev.comfyfluffy.caustica.rt.gen.RisPoolPushData;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class RtRisPoolTest {
    @Test
    void poolGeometryAndSizingMatchTheShaderLayout() {
        assertEquals(16, RtRisPool.TILE_SIZE);
        assertEquals(128, RtRisPool.POOL_SIZE);
        assertEquals(8, RtRisPool.ENTRY_BYTES);
        assertEquals(120, RtRisPool.tilesX(1920));
        assertEquals(68, RtRisPool.tilesY(1080));
        assertEquals(1, RtRisPool.tilesX(1));
        assertEquals(2, RtRisPool.tilesX(17));
        long expected = 120L * 68L * 128L * 8L;
        assertEquals(expected, RtRisPool.bufferBytes(1920, 1080));
        assertThrows(IllegalArgumentException.class, () -> RtRisPool.bufferBytes(0, 1080));
        assertThrows(IllegalArgumentException.class, () -> RtRisPool.bufferBytes(1920, -1));
        assertThrows(ArithmeticException.class,
                () -> RtRisPool.bufferBytes(Integer.MAX_VALUE, Integer.MAX_VALUE));
    }

    @Test
    void risPoolPushConstantsMatchTheShaderAbi() {
        assertEquals(72, RisPoolPushData.BYTE_SIZE);
        ByteBuffer data = ByteBuffer.allocateDirect(RisPoolPushData.BYTE_SIZE)
                .order(ByteOrder.nativeOrder());
        new RisPoolPushData(1L, 2L, 3L, 4L, 5L, 6L, 7L, 1920, 1080, 16, 128).write(data);
        assertEquals(1L, data.getLong(0));
        assertEquals(2L, data.getLong(8));
        assertEquals(6L, data.getLong(40));
        assertEquals(7L, data.getLong(48));
        assertEquals(1920, data.getInt(56));
        assertEquals(1080, data.getInt(60));
        assertEquals(16, data.getInt(64));
        assertEquals(128, data.getInt(68));
    }
}
