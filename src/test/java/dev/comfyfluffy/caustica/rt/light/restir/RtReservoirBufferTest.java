package dev.comfyfluffy.caustica.rt.light.restir;

import dev.comfyfluffy.caustica.CausticaConfig;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RtReservoirBufferTest {
    @Test
    void bufferSizingMatchesThe64ByteReservoirRecord() {
        assertEquals(64, RtReservoirBuffer.RECORD_BYTES);
        assertEquals(64L * 1920L * 1080L, RtReservoirBuffer.bufferBytes(1920, 1080));
        assertThrows(IllegalArgumentException.class, () -> RtReservoirBuffer.bufferBytes(0, 1080));
        assertThrows(IllegalArgumentException.class, () -> RtReservoirBuffer.bufferBytes(1920, -1));
        assertThrows(ArithmeticException.class,
                () -> RtReservoirBuffer.bufferBytes(Integer.MAX_VALUE, Integer.MAX_VALUE));
    }

    @Test
    void qualityTiersIncreaseSpatialCoverageAndReuseStrength() {
        assertEquals(1, RtReservoirBuffer.spatialRadius(RtReservoirBuffer.QUALITY_LOW));
        assertEquals(1, RtReservoirBuffer.spatialRadius(RtReservoirBuffer.QUALITY_MEDIUM));
        assertEquals(2, RtReservoirBuffer.spatialRadius(RtReservoirBuffer.QUALITY_HIGH));
        assertEquals(4, RtReservoirBuffer.spatialSamples(RtReservoirBuffer.QUALITY_LOW));
        assertEquals(8, RtReservoirBuffer.spatialSamples(RtReservoirBuffer.QUALITY_MEDIUM));
        assertEquals(8, RtReservoirBuffer.spatialSamples(RtReservoirBuffer.QUALITY_HIGH));
        assertEquals(0.5f, RtReservoirBuffer.reuseStrength(RtReservoirBuffer.QUALITY_LOW));
        assertEquals(0.75f, RtReservoirBuffer.reuseStrength(RtReservoirBuffer.QUALITY_MEDIUM));
        assertEquals(1.0f, RtReservoirBuffer.reuseStrength(RtReservoirBuffer.QUALITY_HIGH));
        assertEquals(10.0f, RtReservoirBuffer.maxSampleCount(RtReservoirBuffer.QUALITY_LOW));
        assertEquals(16.0f, RtReservoirBuffer.maxSampleCount(RtReservoirBuffer.QUALITY_MEDIUM));
        assertEquals(20.0f, RtReservoirBuffer.maxSampleCount(RtReservoirBuffer.QUALITY_HIGH));
    }

    @Test
    void packedConfigMatchesShaderBitLayoutAndClampsInvalidQuality() {
        int disabledReset = RtReservoirBuffer.packConfig(false, RtReservoirBuffer.QUALITY_HIGH, true, false);
        assertEquals(RtReservoirBuffer.CONFIG_RESET | (2 << RtReservoirBuffer.CONFIG_QUALITY_SHIFT),
                disabledReset);
        assertFalse((disabledReset & RtReservoirBuffer.CONFIG_ENABLED) != 0);
        assertFalse((disabledReset & RtReservoirBuffer.CONFIG_TILE_POOL) != 0);

        int enabled = RtReservoirBuffer.packConfig(true, -5, false, true);
        assertTrue((enabled & RtReservoirBuffer.CONFIG_ENABLED) != 0);
        assertEquals(0, (enabled >> RtReservoirBuffer.CONFIG_QUALITY_SHIFT) & 3);
        assertTrue((enabled & RtReservoirBuffer.CONFIG_TILE_POOL) != 0);
        assertEquals(1 << 4, RtReservoirBuffer.CONFIG_TILE_POOL);

        int high = RtReservoirBuffer.packConfig(true, 99, false, false);
        assertEquals(2, (high >> RtReservoirBuffer.CONFIG_QUALITY_SHIFT) & 3);
        assertEquals(0, high & RtReservoirBuffer.CONFIG_RESET);
        assertEquals(0, high & RtReservoirBuffer.CONFIG_TILE_POOL);
        assertEquals(0, high & RtReservoirBuffer.CONFIG_DISOCLUSION_BOOST);

        int boosted = RtReservoirBuffer.packConfig(true, RtReservoirBuffer.QUALITY_MEDIUM,
                false, true, true);
        assertEquals(1 << 5, RtReservoirBuffer.CONFIG_DISOCLUSION_BOOST);
        assertTrue((boosted & RtReservoirBuffer.CONFIG_DISOCLUSION_BOOST) != 0);
        int notBoosted = RtReservoirBuffer.packConfig(true, RtReservoirBuffer.QUALITY_MEDIUM,
                false, true, false);
        assertEquals(0, notBoosted & RtReservoirBuffer.CONFIG_DISOCLUSION_BOOST);

        int visibilityReuse = RtReservoirBuffer.packConfig(true, RtReservoirBuffer.QUALITY_MEDIUM,
                false, true, true, true);
        assertEquals(1 << 6, RtReservoirBuffer.CONFIG_VISIBILITY_REUSE);
        assertTrue((visibilityReuse & RtReservoirBuffer.CONFIG_VISIBILITY_REUSE) != 0);
        int noVisibilityReuse = RtReservoirBuffer.packConfig(true, RtReservoirBuffer.QUALITY_MEDIUM,
                false, true, true, false);
        assertEquals(0, noVisibilityReuse & RtReservoirBuffer.CONFIG_VISIBILITY_REUSE);
    }

    @Test
    void disocclusionBoostRaisesCandidatesWithinTheTilePoolCap() {
        assertEquals(0, RtReservoirBuffer.disocclusionCandidateCount(0, 32));
        assertEquals(0, RtReservoirBuffer.disocclusionCandidateCount(8, 0));
        assertEquals(16, RtReservoirBuffer.disocclusionCandidateCount(8, 32));
        assertEquals(16, RtReservoirBuffer.disocclusionCandidateCount(4, 32));
        assertEquals(32, RtReservoirBuffer.disocclusionCandidateCount(16, 32));
        assertEquals(32, RtReservoirBuffer.disocclusionCandidateCount(24, 32));
        assertEquals(32, RtReservoirBuffer.disocclusionCandidateCount(32, 32));
        assertEquals(16, RtReservoirBuffer.disocclusionCandidateCount(8, 16));
        assertEquals(1, RtReservoirBuffer.disocclusionCandidateCount(1, 1));
    }

    @Test
    void restirQualityConfigRejectsUnknownTiersAndClampsToMediumDefault() {
        CausticaConfig.IntSetting quality = CausticaConfig.Rt.Lights.RESTIR_QUALITY;
        int previous = quality.value();
        try {
            quality.set(0);
            assertEquals(0, quality.value());
            quality.set(2);
            assertEquals(2, quality.value());
            quality.set(7);
            assertEquals(1, quality.value());
        } finally {
            quality.set(previous);
        }
    }

    @Test
    void giBufferSizingUsesHalfResolutionAtLowAndFullAtMediumHighOrOverride() {
        assertEquals(64, RtGiReservoirBuffer.RECORD_BYTES);
        assertEquals(960, RtGiReservoirBuffer.resolutionWidth(1920, RtGiReservoirBuffer.QUALITY_LOW, false));
        assertEquals(540, RtGiReservoirBuffer.resolutionHeight(1080, RtGiReservoirBuffer.QUALITY_LOW, false));
        assertEquals(1080, RtGiReservoirBuffer.resolutionHeight(1080, RtGiReservoirBuffer.QUALITY_MEDIUM, false));
        assertEquals(1920, RtGiReservoirBuffer.resolutionWidth(1920, RtGiReservoirBuffer.QUALITY_HIGH, false));
        assertEquals(1080, RtGiReservoirBuffer.resolutionHeight(1080, RtGiReservoirBuffer.QUALITY_HIGH, false));
        assertEquals(1920, RtGiReservoirBuffer.resolutionWidth(1920, RtGiReservoirBuffer.QUALITY_LOW, true));
        assertEquals(1080, RtGiReservoirBuffer.resolutionHeight(1080, RtGiReservoirBuffer.QUALITY_MEDIUM, true));
        assertEquals(64L * 960L * 540L, RtGiReservoirBuffer.bufferBytes(960, 540));
        assertThrows(IllegalArgumentException.class, () -> RtGiReservoirBuffer.bufferBytes(0, 540));
        assertThrows(IllegalArgumentException.class,
                () -> RtGiReservoirBuffer.resolutionWidth(0, RtGiReservoirBuffer.QUALITY_MEDIUM, false));
        assertThrows(ArithmeticException.class,
                () -> RtGiReservoirBuffer.bufferBytes(Integer.MAX_VALUE, Integer.MAX_VALUE));
    }

    @Test
    void giQualityTiersMapCandidatesSpatialCoverageAndMaxM() {
        assertEquals(1, RtGiReservoirBuffer.candidateCount(RtGiReservoirBuffer.QUALITY_LOW));
        assertEquals(2, RtGiReservoirBuffer.candidateCount(RtGiReservoirBuffer.QUALITY_MEDIUM));
        assertEquals(2, RtGiReservoirBuffer.candidateCount(RtGiReservoirBuffer.QUALITY_HIGH));
        assertEquals(1, RtGiReservoirBuffer.spatialRadius(RtGiReservoirBuffer.QUALITY_LOW));
        assertEquals(1, RtGiReservoirBuffer.spatialRadius(RtGiReservoirBuffer.QUALITY_MEDIUM));
        assertEquals(2, RtGiReservoirBuffer.spatialRadius(RtGiReservoirBuffer.QUALITY_HIGH));
        assertEquals(4, RtGiReservoirBuffer.spatialSamples(RtGiReservoirBuffer.QUALITY_LOW));
        assertEquals(8, RtGiReservoirBuffer.spatialSamples(RtGiReservoirBuffer.QUALITY_MEDIUM));
        assertEquals(8, RtGiReservoirBuffer.spatialSamples(RtGiReservoirBuffer.QUALITY_HIGH));
        assertEquals(0.5f, RtGiReservoirBuffer.reuseStrength(RtGiReservoirBuffer.QUALITY_LOW));
        assertEquals(0.75f, RtGiReservoirBuffer.reuseStrength(RtGiReservoirBuffer.QUALITY_MEDIUM));
        assertEquals(1.0f, RtGiReservoirBuffer.reuseStrength(RtGiReservoirBuffer.QUALITY_HIGH));
        assertEquals(8.0f, RtGiReservoirBuffer.maxSampleCount(RtGiReservoirBuffer.QUALITY_LOW));
        assertEquals(16.0f, RtGiReservoirBuffer.maxSampleCount(RtGiReservoirBuffer.QUALITY_MEDIUM));
        assertEquals(20.0f, RtGiReservoirBuffer.maxSampleCount(RtGiReservoirBuffer.QUALITY_HIGH));
        assertEquals(2, RtGiReservoirBuffer.disocclusionCandidateCount(1));
        assertEquals(4, RtGiReservoirBuffer.disocclusionCandidateCount(2));
        assertEquals(4, RtGiReservoirBuffer.disocclusionCandidateCount(4));
        assertEquals(0, RtGiReservoirBuffer.disocclusionCandidateCount(0));
    }

    @Test
    void giPackedConfigMatchesShaderBitLayout() {
        int disabled = RtGiReservoirBuffer.packConfig(false, RtGiReservoirBuffer.QUALITY_HIGH, true,
                true, true, true);
        assertEquals(RtGiReservoirBuffer.CONFIG_RESET | (2 << RtGiReservoirBuffer.CONFIG_QUALITY_SHIFT)
                        | RtGiReservoirBuffer.CONFIG_FULL_RES
                        | RtGiReservoirBuffer.CONFIG_DISOCLUSION_BOOST
                        | RtGiReservoirBuffer.CONFIG_VISIBILITY_REUSE,
                disabled);
        assertFalse((disabled & RtGiReservoirBuffer.CONFIG_ENABLED) != 0);

        int enabled = RtGiReservoirBuffer.packConfig(true, -5, false, false, false, false);
        assertTrue((enabled & RtGiReservoirBuffer.CONFIG_ENABLED) != 0);
        assertEquals(0, (enabled >> RtGiReservoirBuffer.CONFIG_QUALITY_SHIFT) & 3);
        assertEquals(1, RtGiReservoirBuffer.CONFIG_ENABLED);
        assertEquals(1 << 4, RtGiReservoirBuffer.CONFIG_FULL_RES);
        assertEquals(1 << 5, RtGiReservoirBuffer.CONFIG_DISOCLUSION_BOOST);
        assertEquals(1 << 6, RtGiReservoirBuffer.CONFIG_VISIBILITY_REUSE);

        int clamped = RtGiReservoirBuffer.packConfig(true, 99, false, false, false, false);
        assertEquals(2, (clamped >> RtGiReservoirBuffer.CONFIG_QUALITY_SHIFT) & 3);
    }

    @Test
    void slangGiReservoirLayoutMatchesThe64ByteRecord() throws IOException {
        String source = Files.readString(Path.of("shaders", "pipelines", "world", "restir_gi.slang"));
        int start = source.indexOf("public struct RestirGiReservoir");
        assertTrue(start >= 0, "RestirGiReservoir struct must exist in restir_gi.slang");
        int end = source.indexOf("};", start);
        assertTrue(end > start, "RestirGiReservoir struct must be terminated");
        List<String> fields = new ArrayList<>();
        for (String line : source.substring(start, end).split("\\R")) {
            String trimmed = line.replaceAll("//.*", "").trim();
            if (!trimmed.startsWith("public ") || !trimmed.endsWith(";")) {
                continue;
            }
            String declaration = trimmed.substring("public ".length(), trimmed.length() - 1).trim();
            String[] parts = declaration.split("\\s+");
            assertEquals(2, parts.length, "Unexpected reservoir field: " + trimmed);
            fields.add(parts[0] + " " + parts[1]);
        }
        assertEquals(List.of(
                "float3 secondaryCamRel",
                "float M",
                "float3 radiance",
                "float W",
                "float3 primaryHitCamRel",
                "uint secondaryNormal",
                "uint primaryNormal",
                "uint frameTag",
                "uint flags",
                "float lastVisibility"), fields);

        Map<String, Integer> expectedOffsets = new LinkedHashMap<>();
        expectedOffsets.put("secondaryCamRel", 0);
        expectedOffsets.put("M", 12);
        expectedOffsets.put("radiance", 16);
        expectedOffsets.put("W", 28);
        expectedOffsets.put("primaryHitCamRel", 32);
        expectedOffsets.put("secondaryNormal", 44);
        expectedOffsets.put("primaryNormal", 48);
        expectedOffsets.put("frameTag", 52);
        expectedOffsets.put("flags", 56);
        expectedOffsets.put("lastVisibility", 60);
        int offset = 0;
        for (String field : fields) {
            String[] parts = field.split(" ");
            boolean vec3 = parts[0].equals("float3");
            int align = vec3 ? 16 : 4;
            int size = vec3 ? 12 : 4;
            offset = (offset + align - 1) / align * align;
            assertEquals(expectedOffsets.get(parts[1]), offset, "Offset of " + parts[1]);
            offset += size;
        }
        offset = (offset + 15) / 16 * 16;
        assertEquals(RtGiReservoirBuffer.RECORD_BYTES, offset);
    }

    @Test
    void giQualityModeChangesInvalidateHistoryEvenAtTheSameResolution() {
        assertTrue(RtGiReservoirBuffer.qualityModeChanged(-1, false, 1, false));
        assertTrue(RtGiReservoirBuffer.qualityModeChanged(0, false, 1, false));
        assertTrue(RtGiReservoirBuffer.qualityModeChanged(1, false, 1, true));
        assertTrue(RtGiReservoirBuffer.qualityModeChanged(1, true, 2, false));
        assertFalse(RtGiReservoirBuffer.qualityModeChanged(1, false, 1, false));
        assertFalse(RtGiReservoirBuffer.qualityModeChanged(2, false, 2, false));
        assertFalse(RtGiReservoirBuffer.qualityModeChanged(1, true, 1, true));
    }

    @Test
    void inactiveGiBufferReportsResetAndDestroyIsIdempotent() {
        RtGiReservoirBuffer buffer = new RtGiReservoirBuffer();
        assertFalse(buffer.active());
        assertEquals(-1, buffer.width());
        assertEquals(-1, buffer.height());
        RtGiReservoirBuffer.Frame frame = buffer.beginFrame(null);
        assertEquals(0L, frame.previousAddress());
        assertEquals(0L, frame.currentAddress());
        assertTrue(frame.resetHistory());
        buffer.resetHistory();
        buffer.destroy();
        buffer.destroy();
        assertFalse(buffer.active());
    }
}
