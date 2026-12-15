package dev.comfyfluffy.caustica.rt.terrain.lod;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class LodDiskCodecTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void encodedSummaryRoundTripsThroughTheCodec() throws IOException {
        LodChunkSummary summary = summary(4, -9);
        byte[] encoded = LodDiskCodec.encode(summary);

        assertEquals(LodDiskCodec.FILE_BYTES, encoded.length);
        assertEquals(summary, LodDiskCodec.decode(encoded));

        LodChunkSummary.Builder emissiveBuilder = new LodChunkSummary.Builder(2, 3);
        emissiveBuilder.setSurfaceYQ(5, LodChunkSummary.quantizeHeight(64.0f));
        emissiveBuilder.setMaterial(5, 0xCC6600, 0.49f, 0.0f,
                LodChunkSummary.FLAG_LAVA | LodChunkSummary.FLAG_EMISSIVE);
        emissiveBuilder.setEmission(5, 318.0f);
        int sideLinear = (LodChunkSummary.linearChannelFromSrgb8(132) << 16)
                | (LodChunkSummary.linearChannelFromSrgb8(99) << 8)
                | LodChunkSummary.linearChannelFromSrgb8(66);
        emissiveBuilder.setSideMaterial(5, sideLinear);
        LodChunkSummary emissive = emissiveBuilder.build();
        LodChunkSummary decodedEmissive = LodDiskCodec.decode(LodDiskCodec.encode(emissive));
        assertEquals(emissive, decodedEmissive);
        assertEquals(LodChunkSummary.quantizeEmission(318.0f), decodedEmissive.emissionQ(5));
        assertTrue(decodedEmissive.hasSideMaterial(5));
        assertEquals(sideLinear, decodedEmissive.sideAlbedo(5));
    }

    @Test
    void octreeHierarchyRoundTripsThroughTheCodec() throws IOException {
        LodVoxelHierarchy.Builder hierarchyBuilder = new LodVoxelHierarchy.Builder(2);
        LodVoxelMaterial stone = LodVoxelMaterial.of(0x808080, 0x707070, 0, 200, 0, 0);
        LodVoxelMaterial water = LodVoxelMaterial.of(0x204080, 0x204080,
                LodVoxelMaterial.FLAG_WATER, 10, 0, 0);
        LodVoxelMaterial lava = LodVoxelMaterial.of(0xD94A00, 0xD94A00,
                LodVoxelMaterial.FLAG_LAVA | LodVoxelMaterial.FLAG_EMISSIVE, 100, 0, 2000);
        hierarchyBuilder.fill(0, 0, 0, 15, 1, 15, stone);
        hierarchyBuilder.fill(2, 2, 2, 5, 3, 5, water);
        hierarchyBuilder.fill(8, 4, 8, 9, 5, 9, lava);
        hierarchyBuilder.fill(12, 6, 12, 13, 7, 13,
                LodVoxelMaterial.of(0x205010, 0x205010, 0, 240, 0, 0));
        LodVoxelHierarchy hierarchy = hierarchyBuilder.build();

        LodChunkSummary.Builder summaryBuilder = new LodChunkSummary.Builder(-4, 9);
        for (int column = 0; column < LodChunkSummary.COLUMNS; column++) {
            summaryBuilder.setSurfaceYQ(column, LodChunkSummary.quantizeHeight(64.0f));
            summaryBuilder.setMaterial(column, 0x234567, 0.6f, 0.1f, 0);
        }
        summaryBuilder.setOctree(hierarchy);
        LodChunkSummary summary = summaryBuilder.build();

        byte[] encoded = LodDiskCodec.encode(summary);
        assertTrue(encoded.length > LodDiskCodec.FILE_BYTES);
        LodChunkSummary decoded = LodDiskCodec.decode(encoded);
        assertEquals(summary, decoded);
        assertNotNull(decoded.octree());
        assertEquals(hierarchy, decoded.octree());
        assertEquals(LodVoxelHierarchy.KIND_WATER, decoded.octree().kindAt(1, 1, 1, 1));
        assertEquals(LodVoxelHierarchy.KIND_LAVA, decoded.octree().kindAt(1, 4, 2, 4));
    }

    @Test
    void corruptOctreeLengthAndPayloadAreRejected() throws IOException {
        LodVoxelHierarchy.Builder hierarchyBuilder = new LodVoxelHierarchy.Builder(1);
        hierarchyBuilder.fill(0, 0, 0, 1, 1, 1,
                LodVoxelMaterial.of(0x808080, 0x707070, 0, 200, 0, 0));
        LodChunkSummary.Builder summaryBuilder = new LodChunkSummary.Builder(1, 1);
        summaryBuilder.setOctree(hierarchyBuilder.build());
        byte[] encoded = LodDiskCodec.encode(summaryBuilder.build());

        byte[] badLength = encoded.clone();
        badLength[LodDiskCodec.FILE_BYTES] = 0x7F;
        assertThrows(IOException.class, () -> LodDiskCodec.decode(badLength));

        byte[] badPayload = encoded.clone();
        badPayload[LodDiskCodec.FILE_BYTES + LodDiskCodec.OCTREE_LENGTH_BYTES + 4] ^= 0x20;
        assertThrows(IOException.class, () -> LodDiskCodec.decode(badPayload));
    }

    @Test
    void corruptPayloadMagicVersionAndLengthAreRejected() throws IOException {
        byte[] encoded = LodDiskCodec.encode(summary(0, 0));

        byte[] badPayload = encoded.clone();
        badPayload[LodDiskCodec.HEADER_BYTES + 3] ^= 0x40;
        assertThrows(IOException.class, () -> LodDiskCodec.decode(badPayload));

        byte[] badMagic = encoded.clone();
        badMagic[0] ^= 0x01;
        assertThrows(IOException.class, () -> LodDiskCodec.decode(badMagic));

        byte[] badVersion = encoded.clone();
        badVersion[4] = 0x7F;
        assertThrows(IOException.class, () -> LodDiskCodec.decode(badVersion));

        assertThrows(IOException.class, () -> LodDiskCodec.decode(new byte[3]));
    }

    @Test
    void fileReadRejectsCoordinateMismatchAndWriteReplacesAtomically() throws IOException {
        Path file = temporaryDirectory.resolve("summary.lod");
        LodDiskSummaryFixture fixture = new LodDiskSummaryFixture(11, 12);

        LodDiskCodec.write(file, fixture.summary());
        assertEquals(fixture.summary(), LodDiskCodec.read(file, 11, 12));
        assertThrows(IOException.class, () -> LodDiskCodec.read(file, 11, 13));

        LodDiskSummaryFixture replacement = new LodDiskSummaryFixture(11, 12);
        replacement.setHeight(91);
        LodDiskCodec.write(file, replacement.summary());
        assertEquals(replacement.summary(), LodDiskCodec.read(file, 11, 12));
        try (Stream<Path> files = Files.list(temporaryDirectory)) {
            assertEquals(1L, files.count());
        }
    }

    @Test
    void cachePathUsesSanitizedDimensionAndChunkCoordinates() {
        try (LodDiskCache cache = new LodDiskCache(temporaryDirectory, "minecraft:overworld")) {
            assertEquals(temporaryDirectory.resolve("caustica").resolve("lod")
                            .resolve("minecraft_overworld").resolve("r.-2.15.lod"),
                    cache.fileFor(-2, 15));
        }
        assertEquals("unknown", LodDiskCache.sanitizeDimension(""));
        assertEquals("dimension", LodDiskCache.sanitizeDimension(".."));
        assertEquals("a_b_c", LodDiskCache.sanitizeDimension("a:b/c"));
    }

    @Test
    void cacheLoadsWrittenSummaryAsynchronously() throws Exception {
        LodDiskSummaryFixture fixture = new LodDiskSummaryFixture(5, -6);
        CountDownLatch loaded = new CountDownLatch(1);
        AtomicReference<LodDiskCache.LoadResult> result = new AtomicReference<>();
        try (LodDiskCache cache = new LodDiskCache(temporaryDirectory, "minecraft:the_nether")) {
            assertTrue(cache.tryWriteAsync(fixture.summary()));
            assertTrue(cache.tryLoadAsync(5, -6, value -> {
                result.set(value);
                loaded.countDown();
            }));
            assertTrue(loaded.await(5, TimeUnit.SECONDS));
        }

        assertNotNull(result.get());
        assertNull(result.get().failure());
        assertEquals(fixture.summary(), result.get().summary());
    }

    @Test
    void namespaceHashTracksWorldVersionSeedAndDimension() {
        String hash = LodDiskCache.namespaceHash("world", "minecraft:overworld", 4000, 123L);
        assertEquals(16, hash.length());
        assertEquals(hash, LodDiskCache.namespaceHash("world", "minecraft:overworld", 4000, 123L));
        assertNotEquals(hash, LodDiskCache.namespaceHash("world", "minecraft:overworld", 4001, 123L));
        assertNotEquals(hash, LodDiskCache.namespaceHash("world", "minecraft:overworld", 4000, 124L));
        assertNotEquals(hash, LodDiskCache.namespaceHash("world", "minecraft:the_nether", 4000, 123L));
    }

    @Test
    void cacheLimitsAreByteBalancedAndLarger() {
        assertTrue(LodDiskCache.MAX_BYTES >= 256L * 1024L * 1024L);
        assertEquals(LodDiskCache.maxFilesForBytes(LodDiskCache.MAX_BYTES), LodDiskCache.MAX_FILES);
        assertTrue(LodDiskCache.MAX_FILES > 32768);
        assertEquals(1, LodDiskCache.maxFilesForBytes(LodDiskCodec.FILE_BYTES / 2L));
        assertThrows(IllegalArgumentException.class, () -> LodDiskCache.maxFilesForBytes(0L));
    }

    @Test
    void cachePrunesExcessFilesByCountAndBytes() throws Exception {
        Path countDirectory = temporaryDirectory.resolve("cap-count");
        try (LodDiskCache cache = new LodDiskCache(countDirectory, "ns", "dim", 3, 1024L * 1024L)) {
            for (int i = 0; i < 6; i++) {
                writeAndAwait(cache, summary(i, 0));
            }
        }
        try (Stream<Path> files = Files.walk(countDirectory)) {
            long count = files.filter(Files::isRegularFile).count();
            assertTrue(count <= 3, "expected at most 3 cached files, got " + count);
            assertTrue(count > 0);
        }

        Path byteDirectory = temporaryDirectory.resolve("cap-bytes");
        long byteLimit = LodDiskCodec.FILE_BYTES * 2L + LodDiskCodec.FILE_BYTES / 2L;
        try (LodDiskCache cache = new LodDiskCache(byteDirectory, "ns", "dim", 100, byteLimit)) {
            for (int i = 0; i < 4; i++) {
                writeAndAwait(cache, summary(i, 1));
            }
        }
        long[] totalBytes = {0L};
        try (Stream<Path> files = Files.walk(byteDirectory)) {
            files.filter(Files::isRegularFile).forEach(file -> {
                try {
                    totalBytes[0] += Files.size(file);
                } catch (IOException ignored) {
                }
            });
        }
        assertTrue(totalBytes[0] <= byteLimit,
                "expected cached bytes " + totalBytes[0] + " <= " + byteLimit);
        assertTrue(totalBytes[0] > 0L);
    }

    private static void writeAndAwait(LodDiskCache cache, LodChunkSummary summary) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Boolean> success = new AtomicReference<>(false);
        assertTrue(cache.tryWriteAsync(summary, value -> {
            success.set(value);
            latch.countDown();
        }));
        assertTrue(latch.await(5, TimeUnit.SECONDS));
        assertTrue(success.get());
    }

    private static LodChunkSummary summary(int chunkX, int chunkZ) {
        return new LodDiskSummaryFixture(chunkX, chunkZ).summary();
    }

    private static final class LodDiskSummaryFixture {
        private final int chunkX;
        private final int chunkZ;
        private final LodChunkSummary.Builder builder;

        private LodDiskSummaryFixture(int chunkX, int chunkZ) {
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.builder = new LodChunkSummary.Builder(chunkX, chunkZ);
            setHeight(64);
        }

        private void setHeight(int blockY) {
            for (int column = 0; column < LodChunkSummary.COLUMNS; column++) {
                builder.setSurfaceYQ(column, LodChunkSummary.quantizeHeight(blockY));
                builder.setMaterial(column, 0x234567, 0.6f, 0.1f, 0);
            }
        }

        private LodChunkSummary summary() {
            return builder.build();
        }
    }
}
