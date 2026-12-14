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
