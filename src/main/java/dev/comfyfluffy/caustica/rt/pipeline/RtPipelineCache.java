package dev.comfyfluffy.caustica.rt.pipeline;

import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtDebugLabels;
import net.minecraft.client.Minecraft;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkPipelineCacheCreateInfo;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

import static dev.comfyfluffy.caustica.rt.RtContext.check;

/**
 * Disk-persistent {@code VkPipelineCache} wrapper validated against GPU identity and SPIR-V hash.
 *
 * <p>Each cache file stores a fixed binary header containing {@code vendorID}, {@code deviceID},
 * {@code driverVersion}, {@code pipelineCacheUUID}, and the SHA-256 digest of the pipeline's SPIR-V
 * inputs and static configuration, followed by the raw Vulkan pipeline cache blob. Any mismatch or
 * truncation causes a clean rebuild and atomic overwrite so stale or cross-driver blobs are never
 * fed to {@code vkCreatePipelineCache}.
 */
public final class RtPipelineCache {
    static final int MAGIC = 0x43525043; // "CRPC"
    static final int FORMAT_VERSION = 1;
    static final int UUID_BYTES = VK10.VK_UUID_SIZE; // 16
    static final int HASH_BYTES = 32; // SHA-256
    static final int HEADER_BYTES = 4 + 4 + 4 + 4 + 4 + UUID_BYTES + HASH_BYTES + 4;
    private static final int MAX_CACHE_FILE_BYTES = 256 * 1024 * 1024;

    private RtPipelineCache() {
    }

    /** Device identity tuple read from {@code VkPhysicalDeviceProperties}. */
    public record DeviceIdentity(int vendorId, int deviceId, int driverVersion, byte[] pipelineCacheUuid) {
        public DeviceIdentity {
            Objects.requireNonNull(pipelineCacheUuid, "pipelineCacheUuid");
            if (pipelineCacheUuid.length != UUID_BYTES) {
                throw new IllegalArgumentException("pipelineCacheUuid must be " + UUID_BYTES + " bytes");
            }
            pipelineCacheUuid = pipelineCacheUuid.clone();
        }

        @Override
        public byte[] pipelineCacheUuid() {
            return pipelineCacheUuid.clone();
        }
    }

    /** One named SPIR-V module contributing to a pipeline's cache key. */
    public record ShaderInput(String name, byte[] spirv) {
        public ShaderInput {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(spirv, "spirv");
        }
    }

    /** Outcome of loading a persisted cache file against the expected device and SPIR-V key. */
    public record LoadOutcome(byte[] blob, String missReason) {
        public boolean hit() {
            return blob != null && blob.length > 0;
        }
    }

    /** Active {@code VkPipelineCache} handle bound to a single pipeline build operation. */
    public static final class Session implements AutoCloseable {
        private final VkDevice vk;
        private final Path cacheFile;
        private final DeviceIdentity identity;
        private final byte[] keyHash;
        private final long handle;
        private final byte[] initialBlob;
        private final String missReason;
        private boolean closed;
        private int persistedBytes;

        private Session(VkDevice vk, Path cacheFile, DeviceIdentity identity, byte[] keyHash,
                        long handle, byte[] initialBlob, String missReason) {
            this.vk = vk;
            this.cacheFile = cacheFile;
            this.identity = identity;
            this.keyHash = keyHash;
            this.handle = handle;
            this.initialBlob = initialBlob;
            this.missReason = missReason;
        }

        public long handle() {
            return handle;
        }

        public boolean initialHit() {
            return initialBlob != null && initialBlob.length > 0;
        }

        public String missReason() {
            return missReason;
        }

        public int persistedBytes() {
            return persistedBytes;
        }

        /** Extract driver cache data and persist it atomically when new or updated. */
        public void save() {
            if (closed || handle == VK10.VK_NULL_HANDLE) {
                return;
            }
            byte[] blob = extractCacheData(vk, handle);
            if (blob.length == 0) {
                return;
            }
            persistedBytes = blob.length;
            if (initialBlob != null && Arrays.equals(initialBlob, blob)) {
                return;
            }
            try {
                writeValidatedBlob(cacheFile, identity, keyHash, blob);
            } catch (IOException e) {
                CausticaMod.LOGGER.warn("Failed to persist Vulkan pipeline cache to {}: {}", cacheFile, e.getMessage());
            }
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            if (handle != VK10.VK_NULL_HANDLE) {
                VK10.vkDestroyPipelineCache(vk, handle, null);
            }
        }
    }

    /** Resolve the default on-disk cache directory ({@code <gameDir>/cache}). */
    public static Path defaultCacheDirectory() {
        try {
            Minecraft client = Minecraft.getInstance();
            if (client != null && client.gameDirectory != null) {
                return client.gameDirectory.toPath().resolve("cache").toAbsolutePath().normalize();
            }
        } catch (Throwable ignored) {
            // Headless / test environment without Minecraft client bootstrap.
        }
        return Path.of("cache").toAbsolutePath().normalize();
    }

    /** Read a SPIR-V classpath resource once so callers can hash and upload the same bytes. */
    public static byte[] readShaderResource(Class<?> anchor, String resourcePath) {
        try (InputStream in = anchor.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IllegalStateException("missing SPIR-V resource: " + resourcePath);
            }
            return in.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException("failed to read SPIR-V resource: " + resourcePath, e);
        }
    }

    /** Compute the deterministic SHA-256 key over static pipeline configuration and SPIR-V binaries. */
    public static byte[] computeKeyHash(String configTag, List<ShaderInput> shaders) {
        Objects.requireNonNull(configTag, "configTag");
        Objects.requireNonNull(shaders, "shaders");
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            updateLengthPrefixed(md, configTag.getBytes(StandardCharsets.UTF_8));
            for (ShaderInput shader : shaders) {
                updateLengthPrefixed(md, shader.name().getBytes(StandardCharsets.UTF_8));
                updateLengthPrefixed(md, shader.spirv());
            }
            return md.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** Query the active physical device's cache compatibility identity. */
    public static DeviceIdentity queryDeviceIdentity(VkDevice vk) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
            VK10.vkGetPhysicalDeviceProperties(vk.getPhysicalDevice(), props);
            byte[] uuid = new byte[UUID_BYTES];
            ByteBuffer uuidBuf = props.pipelineCacheUUID();
            for (int i = 0; i < UUID_BYTES; i++) {
                uuid[i] = uuidBuf.get(i);
            }
            return new DeviceIdentity(props.vendorID(), props.deviceID(), props.driverVersion(), uuid);
        }
    }

    /** Open or initialize a {@code VkPipelineCache} backed by {@code <cacheDir>/<cacheName>.vkcache}. */
    public static Session open(RtContext ctx, String cacheName, byte[] keyHash) {
        return open(ctx, defaultCacheDirectory(), cacheName, keyHash);
    }

    /** Open or initialize a {@code VkPipelineCache} in an explicit directory. */
    public static Session open(RtContext ctx, Path cacheDir, String cacheName, byte[] keyHash) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(cacheDir, "cacheDir");
        Objects.requireNonNull(cacheName, "cacheName");
        validateHash(keyHash);

        VkDevice vk = ctx.vk();
        DeviceIdentity identity = queryDeviceIdentity(vk);
        Path cacheFile = cacheDir.resolve(cacheName + ".vkcache");
        LoadOutcome outcome = readValidatedBlob(cacheFile, identity, keyHash);
        byte[] initialBlob = outcome.hit() ? outcome.blob() : null;

        long handle = createVkPipelineCache(ctx, cacheName, initialBlob);
        return new Session(vk, cacheFile, identity, keyHash.clone(), handle, initialBlob, outcome.missReason());
    }

    /** Read and validate a persisted cache file without touching Vulkan (unit-testable). */
    public static LoadOutcome readValidatedBlob(Path cacheFile, DeviceIdentity expectedIdentity, byte[] expectedHash) {
        Objects.requireNonNull(cacheFile, "cacheFile");
        Objects.requireNonNull(expectedIdentity, "expectedIdentity");
        validateHash(expectedHash);

        if (!Files.isRegularFile(cacheFile)) {
            return new LoadOutcome(null, "not found");
        }
        byte[] raw;
        try {
            long size = Files.size(cacheFile);
            if (size < HEADER_BYTES || size > MAX_CACHE_FILE_BYTES) {
                return new LoadOutcome(null, "invalid size (" + size + " B)");
            }
            raw = Files.readAllBytes(cacheFile);
        } catch (IOException e) {
            return new LoadOutcome(null, "read error (" + e.getMessage() + ")");
        }
        if (raw.length < HEADER_BYTES) {
            return new LoadOutcome(null, "truncated header");
        }
        ByteBuffer buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        int magic = buf.getInt();
        if (magic != MAGIC) {
            return new LoadOutcome(null, "magic mismatch");
        }
        int version = buf.getInt();
        if (version != FORMAT_VERSION) {
            return new LoadOutcome(null, "format version mismatch (" + version + ")");
        }
        int vendorId = buf.getInt();
        int deviceId = buf.getInt();
        int driverVersion = buf.getInt();
        if (vendorId != expectedIdentity.vendorId()
                || deviceId != expectedIdentity.deviceId()
                || driverVersion != expectedIdentity.driverVersion()) {
            return new LoadOutcome(null, "device/driver changed");
        }
        byte[] uuid = new byte[UUID_BYTES];
        buf.get(uuid);
        if (!Arrays.equals(uuid, expectedIdentity.pipelineCacheUuid())) {
            return new LoadOutcome(null, "pipelineCacheUUID mismatch");
        }
        byte[] hash = new byte[HASH_BYTES];
        buf.get(hash);
        if (!Arrays.equals(hash, expectedHash)) {
            return new LoadOutcome(null, "SPIR-V/config hash changed");
        }
        int blobLength = buf.getInt();
        if (blobLength <= 0 || blobLength != raw.length - HEADER_BYTES) {
            return new LoadOutcome(null, "corrupt blob length");
        }
        byte[] blob = new byte[blobLength];
        buf.get(blob);
        return new LoadOutcome(blob, null);
    }

    /** Atomically write a validated cache header + raw driver blob to disk. */
    public static void writeValidatedBlob(Path cacheFile, DeviceIdentity identity,
                                          byte[] keyHash, byte[] blob) throws IOException {
        Objects.requireNonNull(cacheFile, "cacheFile");
        Objects.requireNonNull(identity, "identity");
        validateHash(keyHash);
        Objects.requireNonNull(blob, "blob");
        if (blob.length == 0) {
            return;
        }
        Path parent = cacheFile.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        ByteBuffer out = ByteBuffer.allocate(HEADER_BYTES + blob.length).order(ByteOrder.LITTLE_ENDIAN);
        out.putInt(MAGIC);
        out.putInt(FORMAT_VERSION);
        out.putInt(identity.vendorId());
        out.putInt(identity.deviceId());
        out.putInt(identity.driverVersion());
        out.put(identity.pipelineCacheUuid());
        out.put(keyHash);
        out.putInt(blob.length);
        out.put(blob);

        Path tmp = cacheFile.resolveSibling(cacheFile.getFileName() + "." + Thread.currentThread().threadId() + ".tmp");
        try {
            Files.write(tmp, out.array());
            try {
                Files.move(tmp, cacheFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, cacheFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static long createVkPipelineCache(RtContext ctx, String cacheName, byte[] initialBlob) {
        VkDevice vk = ctx.vk();
        ByteBuffer nativeInitial = null;
        if (initialBlob != null && initialBlob.length > 0) {
            nativeInitial = MemoryUtil.memAlloc(initialBlob.length).put(initialBlob);
            nativeInitial.flip();
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPipelineCacheCreateInfo ci = VkPipelineCacheCreateInfo.calloc(stack).sType$Default();
            if (nativeInitial != null) {
                ci.pInitialData(nativeInitial);
            }
            LongBuffer pCache = stack.mallocLong(1);
            check(VK10.vkCreatePipelineCache(vk, ci, null, pCache), "vkCreatePipelineCache(" + cacheName + ")");
            long handle = pCache.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_PIPELINE_CACHE, handle, cacheName + " pipeline cache");
            return handle;
        } finally {
            if (nativeInitial != null) {
                MemoryUtil.memFree(nativeInitial);
            }
        }
    }

    private static byte[] extractCacheData(VkDevice vk, long cacheHandle) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer pSize = stack.mallocPointer(1);
            int rc = VK10.vkGetPipelineCacheData(vk, cacheHandle, pSize, null);
            if (rc != VK10.VK_SUCCESS) {
                CausticaMod.LOGGER.warn("vkGetPipelineCacheData(size) returned {}", rc);
                return new byte[0];
            }
            long size = pSize.get(0);
            if (size <= 0L || size > MAX_CACHE_FILE_BYTES) {
                return new byte[0];
            }
            ByteBuffer buf = MemoryUtil.memAlloc((int) size);
            try {
                pSize.put(0, size);
                rc = VK10.vkGetPipelineCacheData(vk, cacheHandle, pSize, buf);
                if (rc != VK10.VK_SUCCESS && rc != VK10.VK_INCOMPLETE) {
                    CausticaMod.LOGGER.warn("vkGetPipelineCacheData(data) returned {}", rc);
                    return new byte[0];
                }
                int written = (int) Math.min(pSize.get(0), size);
                byte[] out = new byte[written];
                buf.limit(written).position(0);
                buf.get(out);
                return out;
            } finally {
                MemoryUtil.memFree(buf);
            }
        }
    }

    private static void updateLengthPrefixed(MessageDigest md, byte[] data) {
        int len = data.length;
        md.update((byte) (len & 0xFF));
        md.update((byte) ((len >>> 8) & 0xFF));
        md.update((byte) ((len >>> 16) & 0xFF));
        md.update((byte) ((len >>> 24) & 0xFF));
        md.update(data);
    }

    private static void validateHash(byte[] hash) {
        Objects.requireNonNull(hash, "keyHash");
        if (hash.length != HASH_BYTES) {
            throw new IllegalArgumentException("keyHash must be " + HASH_BYTES + " bytes");
        }
    }
}
