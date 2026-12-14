package dev.comfyfluffy.caustica.rt.terrain.lod;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.zip.CRC32;

/**
 * Compact binary representation of one {@link LodChunkSummary}.
 *
 * <p>The payload is the summary's three packed words per column, little-endian. The header carries a
 * magic value, format version, chunk coordinates, payload word count, and CRC32. A writer publishes a
 * complete file with a temporary-file move so a crash cannot leave a partially written cache entry.
 */
public final class LodDiskCodec {
    static final int MAGIC = 0x434C_4F44; // "CLOD"
    static final int VERSION = 2;
    static final int HEADER_BYTES = 24;
    static final int PAYLOAD_BYTES = LodChunkSummary.WORD_COUNT * Integer.BYTES;
    static final int FILE_BYTES = HEADER_BYTES + PAYLOAD_BYTES;

    private LodDiskCodec() {
    }

    public static byte[] encode(LodChunkSummary summary) {
        ByteBuffer buffer = ByteBuffer.allocate(FILE_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(MAGIC);
        buffer.putInt(VERSION);
        buffer.putInt(summary.chunkX());
        buffer.putInt(summary.chunkZ());
        buffer.putInt(LodChunkSummary.WORD_COUNT);
        int crcOffset = buffer.position();
        buffer.putInt(0);
        int payloadOffset = buffer.position();
        int[] words = summary.copyWords();
        for (int word : words) {
            buffer.putInt(word);
        }
        CRC32 crc = new CRC32();
        crc.update(buffer.array(), payloadOffset, PAYLOAD_BYTES);
        buffer.putInt(crcOffset, (int) crc.getValue());
        return buffer.array();
    }

    /**
     * Decode a complete cache entry. Structural, checksum, and coordinate mismatches are rejected as
     * corrupt data rather than interpreted as a partially valid summary.
     */
    public static LodChunkSummary decode(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length != FILE_BYTES) {
            throw new IOException("LOD summary has " + (bytes == null ? 0 : bytes.length)
                    + " bytes, expected " + FILE_BYTES);
        }
        ByteBuffer buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int magic = buffer.getInt();
        if (magic != MAGIC) {
            throw new IOException("Invalid LOD summary magic 0x" + Integer.toHexString(magic));
        }
        int version = buffer.getInt();
        if (version != VERSION) {
            throw new IOException("Unsupported LOD summary version " + version);
        }
        int chunkX = buffer.getInt();
        int chunkZ = buffer.getInt();
        int wordCount = buffer.getInt();
        if (wordCount != LodChunkSummary.WORD_COUNT) {
            throw new IOException("Invalid LOD summary word count " + wordCount);
        }
        int expectedCrc = buffer.getInt();
        int payloadOffset = buffer.position();
        CRC32 crc = new CRC32();
        crc.update(bytes, payloadOffset, PAYLOAD_BYTES);
        if ((int) crc.getValue() != expectedCrc) {
            throw new IOException("LOD summary CRC mismatch");
        }
        int[] words = new int[LodChunkSummary.WORD_COUNT];
        for (int i = 0; i < words.length; i++) {
            words[i] = buffer.getInt();
        }
        return new LodChunkSummary(chunkX, chunkZ, words);
    }

    public static LodChunkSummary read(Path file, int expectedChunkX, int expectedChunkZ) throws IOException {
        LodChunkSummary summary = decode(Files.readAllBytes(file));
        if (summary.chunkX() != expectedChunkX || summary.chunkZ() != expectedChunkZ) {
            throw new IOException("LOD summary coordinates " + summary.chunkX() + "," + summary.chunkZ()
                    + " do not match " + expectedChunkX + "," + expectedChunkZ);
        }
        return summary;
    }

    /** Atomically replace {@code file} with {@code summary}, falling back on filesystems without atomic moves. */
    public static void write(Path file, LodChunkSummary summary) throws IOException {
        writeBytes(file, encode(summary));
    }

    static void writeBytes(Path file, byte[] bytes) throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp-"
                + ProcessHandle.current().pid() + "-" + System.nanoTime());
        try {
            Files.write(temporary, bytes,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, StandardOpenOption.SYNC);
            try {
                Files.move(temporary, file,
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
