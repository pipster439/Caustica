package dev.comfyfluffy.caustica.rt.terrain.lod;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Bounded on-disk summary cache partitioned by world namespace and dimension.
 *
 * <p>Loads, writes, pruning, and invalidations normally run on one daemon I/O thread. The render thread
 * only submits requests and consumes completion records during normal operation. Close synchronously
 * finishes pending invalidations under the publication lock so a reopened cache cannot observe a stale
 * entry. Loads and writes share a small pending-task cap so a fast-moving player cannot grow an
 * unbounded queue. Entries are named {@code r.<chunkX>.<chunkZ>.lod}; the {@code r} prefix is retained,
 * but the two coordinates are chunk coordinates, not 32x32 region coordinates.
 */
final class LodDiskCache implements AutoCloseable {
    static final long MAX_BYTES = 256L * 1024L * 1024L;
    static final int MAX_FILES = maxFilesForBytes(MAX_BYTES);
    static final int MAX_PENDING_TASKS = 256;
    private static final int PRUNE_INTERVAL_WRITES = 1024;

    record LoadResult(int chunkX, int chunkZ, LodChunkSummary summary, Throwable failure) {
    }

    private final Path directory;
    private final ThreadPoolExecutor executor;
    private final int maxFiles;
    private final long maxBytes;
    private final AtomicInteger pendingTasks = new AtomicInteger();
    private final AtomicInteger writesUntilPrune = new AtomicInteger(PRUNE_INTERVAL_WRITES);
    private final AtomicBoolean initialPruneScheduled = new AtomicBoolean();
    private final Set<Long> pendingInvalidationKeys = ConcurrentHashMap.newKeySet();
    private final Object publicationLock = new Object();
    private long knownFiles = -1L;
    private long knownBytes = -1L;
    private volatile boolean closed;

    LodDiskCache(Path gameDir, String dimension) {
        this(gameDir, null, dimension);
    }

    LodDiskCache(Path gameDir, String namespace, String dimension) {
        this(gameDir, namespace, dimension, MAX_FILES, MAX_BYTES);
    }

    LodDiskCache(Path gameDir, String namespace, String dimension, int maxFiles, long maxBytes) {
        if (maxFiles <= 0 || maxBytes <= 0L) {
            throw new IllegalArgumentException("LOD disk cache limits must be positive");
        }
        this.maxFiles = maxFiles;
        this.maxBytes = maxBytes;
        Path root = gameDir.resolve("caustica").resolve("lod").toAbsolutePath().normalize();
        Path resolved = root.resolve(sanitizeDimension(dimension));
        if (namespace != null) {
            resolved = root.resolve(sanitizeNamespace(namespace)).resolve(sanitizeDimension(dimension));
        }
        if (!resolved.startsWith(root)) {
            throw new IllegalArgumentException("LOD cache path escapes " + root);
        }
        this.directory = resolved;
        String threadSuffix = namespace == null
                ? sanitizeDimension(dimension)
                : sanitizeNamespace(namespace) + "-" + sanitizeDimension(dimension);
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "caustica-lod-disk-" + threadSuffix);
            thread.setDaemon(true);
            thread.setPriority(Thread.MIN_PRIORITY + 1);
            return thread;
        };
        this.executor = new ThreadPoolExecutor(0, 1, 30L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), factory);
        this.executor.allowCoreThreadTimeOut(true);
    }

    Path directory() {
        return directory;
    }

    Path fileFor(int chunkX, int chunkZ) {
        return directory.resolve("r." + chunkX + "." + chunkZ + ".lod");
    }

    static String sanitizeDimension(String dimension) {
        return sanitizeComponent(dimension, "unknown", "dimension");
    }

    static String sanitizeNamespace(String namespace) {
        return sanitizeComponent(namespace, "namespace", "namespace");
    }

    /** File cap that matches {@code maxBytes} at the fixed summary file size, keeping count and byte limits balanced. */
    static int maxFilesForBytes(long maxBytes) {
        if (maxBytes <= 0L) {
            throw new IllegalArgumentException("LOD disk cache byte limit must be positive");
        }
        long files = maxBytes / LodDiskCodec.FILE_BYTES;
        if (files < 1L) {
            return 1;
        }
        return (int) Math.min(Integer.MAX_VALUE, files);
    }

    /** Stable 16-hex-character namespace prefix for a world identity, dimension, data version, and seed. */
    static String namespaceHash(String identity, String dimension, int dataVersion, long worldSeed) {
        String material = identity + "\0" + dimension + "\0" + dataVersion + "\0" + worldSeed;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(material.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static String sanitizeComponent(String value, String blankFallback, String traversalFallback) {
        if (value == null || value.isBlank()) {
            return blankFallback;
        }
        String sanitized = value.replaceAll("[^A-Za-z0-9._-]", "_");
        if (sanitized.equals(".") || sanitized.equals("..")) {
            return traversalFallback;
        }
        return sanitized.length() > 96 ? sanitized.substring(0, 96) : sanitized;
    }

    /**
     * Submit one chunk load. Returns false when the bounded queue is full or the cache is closed; the
     * caller may retry on a later frame.
     */
    boolean tryLoadAsync(int chunkX, int chunkZ, Consumer<LoadResult> completion) {
        if (!reserveTask()) {
            return false;
        }
        try {
            executor.execute(() -> {
                LodChunkSummary summary = null;
                Throwable failure = null;
                try {
                    Path file = fileFor(chunkX, chunkZ);
                    if (Files.isRegularFile(file)) {
                        summary = LodDiskCodec.read(file, chunkX, chunkZ);
                    }
                } catch (Throwable t) {
                    failure = t;
                    try {
                        synchronized (publicationLock) {
                            Path file = fileFor(chunkX, chunkZ);
                            long size = Files.isRegularFile(file) ? Files.size(file) : 0L;
                            if (!closed && Files.deleteIfExists(file)) {
                                noteDeletedLocked(size);
                            }
                        }
                    } catch (Throwable ignored) {
                        pendingInvalidationKeys.add(chunkKey(chunkX, chunkZ));
                    }
                } finally {
                    pendingTasks.decrementAndGet();
                }
                try {
                    completion.accept(new LoadResult(chunkX, chunkZ, summary, failure));
                } catch (Throwable ignored) {
                }
            });
            ensureInitialPrune();
            return true;
        } catch (RejectedExecutionException e) {
            pendingTasks.decrementAndGet();
            return false;
        }
    }

    /** Submit one summary write; dropped when the bounded queue is full or the cache is closed. */
    boolean tryWriteAsync(LodChunkSummary summary) {
        return tryWriteAsync(summary, success -> {
        });
    }

    /**
     * Submit one summary write and report whether it was durably published. A write skipped because the
     * cache closed, or one that failed before its atomic move, reports {@code false}; the caller must
     * retain its pending summary and invalidation tombstone.
     */
    boolean tryWriteAsync(LodChunkSummary summary, Consumer<Boolean> completion) {
        if (!reserveTask()) {
            return false;
        }
        try {
            executor.execute(() -> {
                boolean success = false;
                try {
                    synchronized (publicationLock) {
                        if (!closed) {
                            Path file = fileFor(summary.chunkX(), summary.chunkZ());
                            boolean existed = Files.isRegularFile(file);
                            long previousSize = existed ? Files.size(file) : 0L;
                            LodDiskCodec.write(file, summary);
                            long newSize = Files.size(file);
                            noteWrittenLocked(existed, previousSize, newSize);
                            success = true;
                            if (writesUntilPrune.decrementAndGet() <= 0) {
                                writesUntilPrune.set(PRUNE_INTERVAL_WRITES);
                                pruneLocked();
                            } else if (knownFiles >= 0L
                                    && (knownFiles > maxFiles || knownBytes > maxBytes)) {
                                pruneLocked();
                            }
                        }
                    }
                } catch (Throwable ignored) {
                    // A cache write failure is non-fatal; the in-memory summary remains usable.
                } finally {
                    pendingTasks.decrementAndGet();
                }
                try {
                    completion.accept(success);
                } catch (Throwable ignored) {
                }
            });
            ensureInitialPrune();
            return true;
        } catch (RejectedExecutionException e) {
            pendingTasks.decrementAndGet();
            return false;
        }
    }

    /** Delete a stale entry without touching the render thread. */
    boolean invalidateAsync(int chunkX, int chunkZ) {
        return invalidateAsync(chunkX, chunkZ, success -> {
        });
    }

    /**
     * Delete a stale entry and report whether the file is known to be absent. A task that never runs
     * because the cache closed reports failure; the caller must keep its tombstone.
     */
    boolean invalidateAsync(int chunkX, int chunkZ, Consumer<Boolean> completion) {
        long invalidationKey = chunkKey(chunkX, chunkZ);
        synchronized (publicationLock) {
            if (closed) {
                return false;
            }
            pendingInvalidationKeys.add(invalidationKey);
        }
        if (!reserveTask()) {
            return false;
        }
        try {
            executor.execute(() -> {
                boolean success = false;
                try {
                    synchronized (publicationLock) {
                        if (!closed) {
                            Path file = fileFor(chunkX, chunkZ);
                            long size = Files.isRegularFile(file) ? Files.size(file) : 0L;
                            if (Files.deleteIfExists(file)) {
                                noteDeletedLocked(size);
                            }
                            success = true;
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    pendingTasks.decrementAndGet();
                    if (success) {
                        pendingInvalidationKeys.remove(invalidationKey);
                    }
                }
                try {
                    completion.accept(success);
                } catch (Throwable ignored) {
                }
            });
            return true;
        } catch (RejectedExecutionException e) {
            pendingTasks.decrementAndGet();
            return false;
        }
    }

    private boolean reserveTask() {
        if (closed) {
            return false;
        }
        int pending = pendingTasks.incrementAndGet();
        if (pending > MAX_PENDING_TASKS) {
            pendingTasks.decrementAndGet();
            return false;
        }
        return true;
    }

    private void ensureInitialPrune() {
        if (initialPruneScheduled.compareAndSet(false, true)) {
            try {
                executor.execute(this::prune);
            } catch (RejectedExecutionException ignored) {
            }
        }
    }

    private void prune() {
        synchronized (publicationLock) {
            if (closed) {
                return;
            }
            pruneLocked();
        }
    }

    private void pruneLocked() {
        if (!Files.isDirectory(directory)) {
            return;
        }
        List<Entry> entries = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory, "*.lod")) {
            for (Path file : stream) {
                try {
                    entries.add(new Entry(file, Files.size(file), Files.getLastModifiedTime(file).toMillis()));
                } catch (Throwable ignored) {
                }
            }
        } catch (IOException ignored) {
            return;
        }
        long totalBytes = 0L;
        for (Entry entry : entries) {
            totalBytes += entry.bytes;
        }
        knownFiles = entries.size();
        knownBytes = totalBytes;
        if (entries.size() <= maxFiles && totalBytes <= maxBytes) {
            return;
        }
        entries.sort(Comparator.comparingLong(Entry::modifiedMillis));
        int count = entries.size();
        for (Entry entry : entries) {
            if (count <= maxFiles && totalBytes <= maxBytes) {
                break;
            }
            try {
                if (Files.deleteIfExists(entry.path)) {
                    count--;
                    totalBytes -= entry.bytes;
                }
            } catch (Throwable ignored) {
            }
        }
        knownFiles = count;
        knownBytes = totalBytes;
    }

    private void noteWrittenLocked(boolean existed, long previousSize, long newSize) {
        if (knownFiles >= 0L) {
            if (!existed) {
                knownFiles++;
            }
            knownBytes = Math.max(0L, knownBytes + newSize - previousSize);
        }
    }

    private void noteDeletedLocked(long size) {
        if (knownFiles > 0L) {
            knownFiles--;
        }
        if (knownBytes >= 0L) {
            knownBytes = Math.max(0L, knownBytes - size);
        }
    }

    /**
     * Stop the I/O lane. Closing takes {@link #publicationLock}, so an in-progress file mutation finishes
     * before this method returns, queued writes observe {@code closed} before publishing, and pending
     * invalidations are completed so a later cache opened in the same directory cannot read stale data.
     * {@code await} additionally joins the executor during device/world shutdown. The returned set
     * contains invalidations whose deletion failed; the caller must retain those tombstones until a
     * later cache can retry them. With {@code await}, failed deletions are retried once the I/O lane
     * has terminated.
     */
    Set<Long> close(boolean await) {
        synchronized (publicationLock) {
            closed = true;
        }
        executor.shutdownNow();
        Set<Long> failedInvalidations = deletePendingInvalidations();
        if (!await) {
            return failedInvalidations;
        }
        try {
            executor.awaitTermination(5L, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return deletePendingInvalidations();
    }

    /**
     * Finish deletions that were queued when the executor was stopped. Queued writes are already
     * suppressed by {@link #closed}; deleting their tombstones here prevents a later cache opened in
     * the same directory from reading data that was invalidated before the close.
     */
    private Set<Long> deletePendingInvalidations() {
        if (pendingInvalidationKeys.isEmpty()) {
            return Set.of();
        }
        synchronized (publicationLock) {
            for (Long key : pendingInvalidationKeys) {
                int chunkX = (int) (key >> 32);
                int chunkZ = (int) (long) key;
                try {
                    Path file = fileFor(chunkX, chunkZ);
                    long size = Files.isRegularFile(file) ? Files.size(file) : 0L;
                    if (Files.deleteIfExists(file)) {
                        noteDeletedLocked(size);
                    }
                    pendingInvalidationKeys.remove(key);
                } catch (Throwable ignored) {
                }
            }
        }
        return Set.copyOf(pendingInvalidationKeys);
    }

    private static long chunkKey(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) ^ (chunkZ & 0xFFFF_FFFFL);
    }

    @Override
    public void close() {
        close(true);
    }

    private record Entry(Path path, long bytes, long modifiedMillis) {
    }
}
