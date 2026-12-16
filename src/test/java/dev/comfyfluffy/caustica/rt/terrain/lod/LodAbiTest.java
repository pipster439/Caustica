package dev.comfyfluffy.caustica.rt.terrain.lod;

import dev.comfyfluffy.caustica.rt.RtComposite;
import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import dev.comfyfluffy.caustica.rt.gen.WorldPushConstantsData;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.lwjgl.vulkan.KHRSynchronization2.VK_ACCESS_2_ACCELERATION_STRUCTURE_READ_BIT_KHR;
import static org.lwjgl.vulkan.KHRSynchronization2.VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR;
import static org.lwjgl.vulkan.KHRSynchronization2.VK_PIPELINE_STAGE_2_RAY_TRACING_SHADER_BIT_KHR;
import static org.lwjgl.vulkan.VK13.VK_ACCESS_2_SHADER_READ_BIT;

final class LodAbiTest {
    @Test
    void customIndexBitsAndTableEntryWidthMatchTheShaderAbi() {
        assertEquals(0x200000, LodTerrain.LOD_BIT);
        assertEquals(0x1FFFFF, LodTerrain.IDX_MASK);
        assertEquals(0, LodTerrain.LOD_BIT & LodTerrain.IDX_MASK);
        assertEquals(16, LodSectionTable.ENTRY_BYTES);
        assertEquals(Long.BYTES, LodSectionTable.WATER_TRI_BASE_OFFSET);
        assertEquals(RtAccel.SBT_TERRAIN_RADIANCE_OFFSET + RtAccel.BUCKET_SOLID,
                LodSectionTable.SBT_RECORD_BASE);
        assertEquals(RtAccel.SBT_TERRAIN_RADIANCE_OFFSET + RtAccel.BUCKET_WATER,
                LodSectionTable.SBT_RECORD_BASE + RtAccel.BUCKET_WATER);
        assertEquals(RtAccel.SBT_TERRAIN_SHADOW_OFFSET + RtAccel.BUCKET_WATER,
                LodSectionTable.SBT_RECORD_BASE + RtAccel.TERRAIN_BUCKETS + RtAccel.BUCKET_WATER);
        assertTrue(LodTerrain.MAX_DESIRED_TILES >= LodTileLayout.desiredTiles(0, 0, 0, 256).size());
        assertDoesNotThrow(() -> LodSectionTable.requireSlotInRange(0));
        assertDoesNotThrow(() -> LodSectionTable.requireSlotInRange(LodTerrain.IDX_MASK));
        assertThrows(IllegalStateException.class,
                () -> LodSectionTable.requireSlotInRange(LodTerrain.IDX_MASK + 1));
        assertThrows(IllegalStateException.class, () -> LodSectionTable.requireSlotInRange(-1));
    }

    @Test
    void lodUploadBarrierCoversAccelerationStructureAndShaderReads() {
        assertEquals(VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR
                        | VK_PIPELINE_STAGE_2_RAY_TRACING_SHADER_BIT_KHR,
                LodTileBuilder.UPLOAD_DST_STAGE_MASK);
        assertEquals(VK_ACCESS_2_SHADER_READ_BIT | VK_ACCESS_2_ACCELERATION_STRUCTURE_READ_BIT_KHR,
                LodTileBuilder.UPLOAD_DST_ACCESS_MASK);
    }

    @Test
    void lodPrimAndDiskRecordWidthsRemainStable() {
        assertEquals(4, LodChunkSummary.WORDS_PER_COLUMN);
        assertEquals(LodChunkSummary.COLUMNS * LodChunkSummary.WORDS_PER_COLUMN,
                LodChunkSummary.WORD_COUNT);
        assertEquals(LodChunkSummary.WORD_COUNT * Integer.BYTES, LodDiskCodec.PAYLOAD_BYTES);
        assertEquals(24, LodDiskCodec.HEADER_BYTES);
        assertEquals(LodDiskCodec.HEADER_BYTES
                        + LodChunkSummary.WORD_COUNT * Integer.BYTES,
                LodDiskCodec.FILE_BYTES);
        assertEquals(1, LodChunkSummary.FLAG_WATER);
        assertEquals(2, LodChunkSummary.FLAG_LAVA);
        assertEquals(4, LodChunkSummary.FLAG_EMISSIVE);
        assertEquals(7, LodDiskCodec.VERSION);
    }

    @Test
    void lodTableAddressRemainsAtPushConstantOffset96() {
        ByteBuffer pushConstants = ByteBuffer.allocate(WorldPushConstantsData.BYTE_SIZE);
        new WorldPushConstantsData(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L, 11, 12L, 0x1234_5678_9ABC_DEF0L,
                0L, 0L, 0, 0L, 0.9f, 0.008f, 0L, 0L, 0)
                .write(pushConstants);

        assertEquals(168, WorldPushConstantsData.BYTE_SIZE);
        assertEquals(0x1234_5678_9ABC_DEF0L, pushConstants.getLong(96));
    }

    @Test
    void restirGiPushConstantsAppendAfterTheExistingAbi() {
        ByteBuffer pushConstants = ByteBuffer.allocate(WorldPushConstantsData.BYTE_SIZE);
        new WorldPushConstantsData(0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0, 0L, 0L,
                0L, 0L, 0, 0L, 0.9f, 0.008f, 0x1111_2222_3333_4444L, 0x5555_6666_7777_8888L,
                0x7F)
                .write(pushConstants);

        assertEquals(0x1111_2222_3333_4444L, pushConstants.getLong(144));
        assertEquals(0x5555_6666_7777_8888L, pushConstants.getLong(152));
        assertEquals(0x7F, pushConstants.getInt(160));
    }

    @Test
    void lodDynamicLightFlagUsesWorldPushBit28() {
        assertEquals(1 << 28, RtComposite.WORLD_FLAG_LOD_DYNAMIC_LIGHTS);
        assertEquals(0, RtComposite.WORLD_FLAG_LOD_DYNAMIC_LIGHTS & 0x0FFFFFFF);
        assertTrue(RtComposite.WORLD_FLAG_LOD_DYNAMIC_LIGHTS > 0);
    }

    @Test
    void tileKeysRoundTripIncludingNegativeCoordinates() {
        LodTileKey key = new LodTileKey(-17, 23);
        assertEquals(key, LodTileKey.fromPacked(key.packed()));
        assertEquals(new LodTileKey(-1, 0), LodTileKey.containingChunk(-1, 0));
        assertEquals(new LodTileKey(-2, -1), LodTileKey.containingChunk(-5, -1));
    }
}
