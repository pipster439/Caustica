package dev.comfyfluffy.caustica.rt.pipeline;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RtPipelineCacheTest {
    private static RtPipelineCache.DeviceIdentity sampleIdentity() {
        byte[] uuid = new byte[RtPipelineCache.UUID_BYTES];
        for (int i = 0; i < uuid.length; i++) {
            uuid[i] = (byte) (0x10 + i);
        }
        return new RtPipelineCache.DeviceIdentity(0x10DE, 0x2684, 0x934C0000, uuid);
    }

    private static byte[] sampleKey(String tag, byte[] spirv) {
        return RtPipelineCache.computeKeyHash(tag,
                List.of(new RtPipelineCache.ShaderInput("indirect.rgen.spv", spirv)));
    }

    @Test
    void roundTripsValidatedBlob(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("world-rt-pipeline.vkcache");
        RtPipelineCache.DeviceIdentity id = sampleIdentity();
        byte[] key = sampleKey("world_rt:ser=true", new byte[]{1, 2, 3, 4});
        byte[] blob = new byte[]{10, 20, 30, 40, 50, 60};

        RtPipelineCache.writeValidatedBlob(file, id, key, blob);
        RtPipelineCache.LoadOutcome loaded = RtPipelineCache.readValidatedBlob(file, id, key);

        assertTrue(loaded.hit());
        assertArrayEquals(blob, loaded.blob());
    }

    @Test
    void rejectsMissingOrDeviceChangedCache(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("world-rt-pipeline.vkcache");
        RtPipelineCache.DeviceIdentity id = sampleIdentity();
        byte[] key = sampleKey("world_rt:ser=true", new byte[]{1, 2, 3, 4});

        RtPipelineCache.LoadOutcome missing = RtPipelineCache.readValidatedBlob(file, id, key);
        assertFalse(missing.hit());
        assertNotNull(missing.missReason());

        RtPipelineCache.writeValidatedBlob(file, id, key, new byte[]{7, 8, 9});

        RtPipelineCache.DeviceIdentity newDriver = new RtPipelineCache.DeviceIdentity(
                id.vendorId(), id.deviceId(), id.driverVersion() + 1, id.pipelineCacheUuid());
        assertFalse(RtPipelineCache.readValidatedBlob(file, newDriver, key).hit());

        RtPipelineCache.DeviceIdentity newVendor = new RtPipelineCache.DeviceIdentity(
                0x1002, id.deviceId(), id.driverVersion(), id.pipelineCacheUuid());
        assertFalse(RtPipelineCache.readValidatedBlob(file, newVendor, key).hit());

        byte[] otherUuid = id.pipelineCacheUuid();
        otherUuid[0] ^= 0x55;
        RtPipelineCache.DeviceIdentity newUuid = new RtPipelineCache.DeviceIdentity(
                id.vendorId(), id.deviceId(), id.driverVersion(), otherUuid);
        assertFalse(RtPipelineCache.readValidatedBlob(file, newUuid, key).hit());
    }

    @Test
    void rejectsSpirvHashChangeAndCorruptFiles(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("world-rt-pipeline.vkcache");
        RtPipelineCache.DeviceIdentity id = sampleIdentity();
        byte[] keyA = sampleKey("world_rt:ser=true", new byte[]{1, 2, 3, 4});
        byte[] keyB = sampleKey("world_rt:ser=true", new byte[]{1, 2, 3, 5});

        RtPipelineCache.writeValidatedBlob(file, id, keyA, new byte[]{11, 22, 33, 44});
        assertFalse(RtPipelineCache.readValidatedBlob(file, id, keyB).hit());

        // Truncate payload by one byte.
        byte[] raw = Files.readAllBytes(file);
        Files.write(file, Arrays.copyOf(raw, raw.length - 1));
        assertFalse(RtPipelineCache.readValidatedBlob(file, id, keyA).hit());

        // Corrupt magic header.
        ByteBuffer bad = ByteBuffer.wrap(raw.clone()).order(ByteOrder.LITTLE_ENDIAN);
        bad.putInt(0, 0xDEADBEEF);
        Files.write(file, bad.array());
        assertFalse(RtPipelineCache.readValidatedBlob(file, id, keyA).hit());
    }

    @Test
    void keyHashIsDeterministicAndSensitiveToOrder() {
        byte[] a = RtPipelineCache.computeKeyHash("cfg", List.of(
                new RtPipelineCache.ShaderInput("a.spv", new byte[]{1, 2}),
                new RtPipelineCache.ShaderInput("b.spv", new byte[]{3, 4})));
        byte[] aAgain = RtPipelineCache.computeKeyHash("cfg", List.of(
                new RtPipelineCache.ShaderInput("a.spv", new byte[]{1, 2}),
                new RtPipelineCache.ShaderInput("b.spv", new byte[]{3, 4})));
        byte[] swapped = RtPipelineCache.computeKeyHash("cfg", List.of(
                new RtPipelineCache.ShaderInput("b.spv", new byte[]{3, 4}),
                new RtPipelineCache.ShaderInput("a.spv", new byte[]{1, 2})));

        assertArrayEquals(a, aAgain);
        assertFalse(Arrays.equals(a, swapped));
    }
}
