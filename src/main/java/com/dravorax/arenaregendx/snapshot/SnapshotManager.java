/*
 * ArenaRegenDX - Premium Arena Regeneration Plugin
 * Copyright (C) 2024 DravoraX
 */

package com.dravorax.arenaregendx.snapshot;

import com.dravorax.arenaregendx.ArenaRegenDXPlugin;
import com.dravorax.arenaregendx.arena.Arena;
import com.dravorax.arenaregendx.arena.ExclusionIndex;
import com.dravorax.arenaregendx.config.ConfigManager;
import com.dravorax.arenaregendx.config.Settings;
import com.dravorax.arenaregendx.scheduler.SchedulerAdapter;
import com.dravorax.arenaregendx.util.AtomicFile;
import com.dravorax.arenaregendx.util.ColorUtil;
import org.bukkit.Location;
import org.bukkit.World;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * High-level orchestrator for snapshot lifecycle: scan → serialize → compress →
 * write to disk, and the reverse for loading.
 *
 * <h2>Threading model</h2>
 * <ul>
 *   <li><b>Scanning</b> happens on region threads (Folia) or main thread (Paper)
 *       via {@link RegionScanner}.</li>
 *   <li><b>Serialization & compression</b> happens on a bounded async pool.</li>
 *   <li><b>Disk I/O</b> happens on a dedicated single-thread executor so writes
 *       are ordered per arena (avoids file corruption from concurrent writes).</li>
 * </ul>
 *
 * <h2>Caching</h2>
 * Access-ordered cache with byte and entry limits. Concurrent loads of a
 * snapshot share the same read until completion or invalidation.
 *
 * @author DravoraX
 * @since 1.0.0
 */
public final class SnapshotManager {

    private final ArenaRegenDXPlugin plugin;
    private final ConfigManager configManager;
    private final SchedulerAdapter scheduler;

    private final RegionScanner scanner;

    /** Single-thread executor for ordered disk writes (per arena). */
    private final ExecutorService diskWriter = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "arenaregendx-disk-writer");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });

    /** Bounded async pool for compression/serialization (CPU-bound). */
    private final ExecutorService compressionPool;
    private final java.util.concurrent.Semaphore captures = new java.util.concurrent.Semaphore(2);

    /** Snapshot-id generator per arena (persisted alongside arena metadata). */
    private final Map<String, AtomicLong> idCounters = new ConcurrentHashMap<>();

    /** In-memory cache of loaded snapshots. */
    private record Cached(Snapshot snapshot, long bytes) {}
    private final Map<String, Cached> cache = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<String, CompletableFuture<Snapshot>> reads = new java.util.HashMap<>();
    private static final long MAX_CACHED_BYTES = Math.min(128L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 8);
    private static final long MAX_FILE_BYTES = 512L * 1024 * 1024;
    private long cachedBytes;

    public SnapshotManager(@NotNull final ArenaRegenDXPlugin plugin,
                           @NotNull final ConfigManager configManager,
                           @NotNull final SchedulerAdapter scheduler) {
        this.plugin = plugin;
        this.configManager = configManager;
        this.scheduler = scheduler;
        this.scanner = new RegionScanner(plugin, scheduler, configManager::performance);
        final int threads = configManager.performance().queueWorkerThreads;
        this.compressionPool = Executors.newFixedThreadPool(threads, r -> {
            final Thread t = new Thread(r, "arenaregendx-compression");
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY);
            return t;
        });
    }

    /**
     * Async initialization (creates snapshot directories).
     */
    public void initializeAsync() {
        scheduler.runAsync(() -> {
            final File dir = snapshotsRoot();
            if (!dir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            }
            plugin.getSLF4JLogger().info("Snapshot storage ready at {}", dir.getAbsolutePath());
        });
    }

    /**
     * Save a snapshot of the given region under the given arena name.
     *
     * @param arenaName the arena name (sanitized).
     * @param world     the world.
     * @param min       min corner.
     * @param max       max corner.
     * @return a future completed with the snapshot metadata once written to disk.
     */
    public @NotNull CompletableFuture<SnapshotMetadata> saveSnapshot(@NotNull final String arenaName,
                                                                     @NotNull final World world,
                                                                     @NotNull final Location min,
                                                                     @NotNull final Location max) {
        if (!captures.tryAcquire()) {
            return CompletableFuture.failedFuture(new IllegalStateException("Two snapshots are already being captured"));
        }
        try {
            return capture(arenaName, world, min, max).whenComplete((snapshot, error) -> captures.release()).copy();
        } catch (final RuntimeException error) {
            captures.release();
            return CompletableFuture.failedFuture(error);
        }
    }

    private CompletableFuture<SnapshotMetadata> capture(final String arenaName, final World world,
                                                        final Location min, final Location max) {
        // 1. Scan (region-thread reads), then serialize+compress+write in a single
        //    composed stage so the snapshot reference stays in scope throughout.
        return scanner.scan(world, min, max).thenCompose(snapshot -> {
            // 2. Serialize + compress (CPU pool).
            return CompletableFuture.supplyAsync(() -> {
                final Settings.StorageSettings storage = configManager.storage();
                final int compression = switch (storage.compression) {
                    case NONE -> SnapshotSerializer.COMPRESSION_NONE;
                    case GZIP -> SnapshotSerializer.COMPRESSION_GZIP;
                    case ZLIB -> SnapshotSerializer.COMPRESSION_ZLIB;
                };
                try {
                    return new Encoded(SnapshotSerializer.serialize(snapshot, compression, storage.compressionLevel), compression);
                } catch (final IOException e) {
                    throw new RuntimeException("Snapshot serialization failed", e);
                }
            }, compressionPool).thenCompose(encoded -> {
                // 3. Write to disk (single-thread executor). `snapshot` still in scope.
                return CompletableFuture.supplyAsync(() -> {
                    final long snapshotId = nextSnapshotId(arenaName);
                    final File file = snapshotFile(arenaName, snapshotId);
                    try {
                        if (encoded.bytes().length > maxFileBytes()) throw new IOException("Snapshot exceeds the file size limit");
                        AtomicFile.write(file.toPath(), encoded.bytes());
                    } catch (final IOException e) {
                        throw new RuntimeException("Snapshot write failed: " + file, e);
                    }
                    final SnapshotMetadata meta = new SnapshotMetadata(
                            arenaName, snapshotId, world.getName(),
                            min.getBlockX(), min.getBlockY(), min.getBlockZ(),
                            snapshot.sizeX(), snapshot.sizeY(), snapshot.sizeZ(),
                            snapshot.createdAt(), snapshot.blockCount(),
                            file.length(), encoded.compression() != SnapshotSerializer.COMPRESSION_NONE
                    );
                    // Cache the snapshot so an immediate regen doesn't re-read from disk.
                    cacheSnapshot(cacheKey(arenaName, snapshotId), snapshot, estimateBytes(snapshot));
                    return meta;
                }, diskWriter);
            });
        });
    }

    /**
     * Load a snapshot from disk (async), with caching.
     *
     * @param arenaName  the arena name.
     * @param snapshotId the snapshot id.
     * @return a future completed with the snapshot.
     */
    public @NotNull CompletableFuture<Snapshot> loadSnapshot(@NotNull final String arenaName,
                                                             final long snapshotId) {
        final String key = cacheKey(arenaName, snapshotId);
        synchronized (cache) {
            final Cached cached = cache.get(key);
            if (cached != null) return CompletableFuture.completedFuture(cached.snapshot());
            final var pending = reads.get(key);
            if (pending != null) return pending.copy();
            final var read = new CompletableFuture<Snapshot>();
            reads.put(key, read);
            try {
                diskWriter.execute(() -> {
                    try {
                        final File file = snapshotFile(arenaName, snapshotId);
                        if (Files.size(file.toPath()) > maxFileBytes()) {
                            throw new IOException("Snapshot exceeds the file size limit");
                        }
                        final Snapshot snapshot = SnapshotSerializer.deserialize(Files.readAllBytes(file.toPath()));
                        snapshot.resolvePalette();
                        final long bytes = estimateBytes(snapshot);
                        synchronized (cache) {
                            if (!reads.remove(key, read)) throw new IOException("Snapshot changed during load");
                            cacheSnapshot(key, snapshot, bytes);
                        }
                        read.complete(snapshot);
                    } catch (final Throwable error) {
                        synchronized (cache) {
                            reads.remove(key, read);
                        }
                        read.completeExceptionally(error);
                    }
                });
            } catch (final RuntimeException error) {
                reads.remove(key, read);
                read.completeExceptionally(error);
            }
            return read.copy();
        }
    }

    private record Encoded(byte[] bytes, int compression) {}

    private static long maxFileBytes() {
        return Math.min(MAX_FILE_BYTES, Runtime.getRuntime().maxMemory() / 4);
    }

    private static long estimateBytes(final Snapshot snapshot) {
        long bytes = (long) snapshot.blockCount() * Integer.BYTES;
        for (final String state : snapshot.uniqueBlockData()) bytes += 96L + 2L * state.length();
        for (final byte[] payload : snapshot.tileEntities().values()) bytes += 64L + payload.length;
        for (final Snapshot.EntityPayload entity : snapshot.entities()) bytes += 80L + entity.payload().length;
        return bytes;
    }

    private void cacheSnapshot(final String key, final Snapshot snapshot, final long bytes) {
        if (bytes > MAX_CACHED_BYTES) return;
        synchronized (cache) {
            evictSnapshot(key);
            cache.put(key, new Cached(snapshot, bytes));
            cachedBytes += bytes;
            final var entries = cache.values().iterator();
            while ((cachedBytes > MAX_CACHED_BYTES || cache.size() > 48) && entries.hasNext()) {
                cachedBytes -= entries.next().bytes();
                entries.remove();
            }
        }
    }

    private void evictSnapshot(final String key) {
        synchronized (cache) {
            reads.remove(key);
            final Cached previous = cache.remove(key);
            if (previous != null) cachedBytes -= previous.bytes();
        }
    }

    public @NotNull CompletableFuture<Snapshot> loadForRestore(final Arena arena, final World world,
                                                               final long id, final ExclusionIndex exclusions) {
        return loadSnapshot(arena.name(), id).thenApplyAsync(snapshot -> {
            if (snapshot.sizeX() != arena.sizeX() || snapshot.sizeY() != arena.sizeY()
                    || snapshot.sizeZ() != arena.sizeZ() || arena.originY() < world.getMinHeight()
                    || (long) arena.originY() + arena.sizeY() > world.getMaxHeight()) {
                throw new IllegalArgumentException("Snapshot #" + id + " does not match the arena bounds");
            }
            final Snapshot.Origin origin = snapshot.origin();
            if (origin != null && (!origin.worldId().equals(world.getUID()) || origin.x() != arena.originX()
                    || origin.y() != arena.originY() || origin.z() != arena.originZ())) {
                throw new IllegalArgumentException("Snapshot #" + id + " belongs to a different world or origin");
            }
            snapshot.validateForRestore(arena.originX(), arena.originY(), arena.originZ(), exclusions);
            if (configManager.performance().deltaSkip && com.dravorax.arenaregendx.regen.FastBlockWriter.nmsEnabled()) {
                snapshot.prepareUniformSections(arena.originX(), arena.originY(), arena.originZ());
            }
            return snapshot;
        }, compressionPool);
    }

    /**
     * List all snapshot metadata for an arena (reads file headers only — fast).
     *
     * @param arenaName the arena name.
     * @return a future completed with the list (newest first).
     */
    public @NotNull CompletableFuture<List<SnapshotMetadata>> listSnapshots(@NotNull final String arenaName) {
        return CompletableFuture.supplyAsync(() -> {
            final File dir = arenaDir(arenaName);
            final List<SnapshotMetadata> list = new ArrayList<>();
            if (!dir.exists()) {
                return list;
            }
            final File[] files = dir.listFiles((d, name) -> name.endsWith(".ardx") || name.endsWith(".sarp"));
            if (files == null) {
                return list;
            }
            for (final File f : files) {
                try {
                    if (Files.isSymbolicLink(f.toPath())) continue;
                    final byte[] bytes;
                    try (final var input = Files.newInputStream(f.toPath())) {
                        bytes = input.readNBytes(28);
                    }
                    final SnapshotSerializer.HeaderInfo h = SnapshotSerializer.readHeader(bytes);
                    final long snapshotId = parseSnapshotId(f.getName());
                    list.add(new SnapshotMetadata(
                            arenaName, snapshotId, "", 0, 0, 0,
                            h.sizeX(), h.sizeY(), h.sizeZ(),
                            h.createdAt(), h.sizeX() * h.sizeY() * h.sizeZ(),
                            f.length(), h.compressed()
                    ));
                } catch (final Exception e) {
                    plugin.getSLF4JLogger().warn("Skipping corrupt snapshot file: {}", f.getName(), e);
                }
            }
            list.sort((a, b) -> Long.compare(b.createdAt(), a.createdAt()));
            return list;
        }, diskWriter);
    }

    /**
     * Delete a snapshot file.
     */
    public @NotNull CompletableFuture<Boolean> deleteSnapshot(@NotNull final String arenaName, final long snapshotId) {
        evictSnapshot(cacheKey(arenaName, snapshotId));
        return CompletableFuture.supplyAsync(() -> {
            final File file = snapshotFile(arenaName, snapshotId);
            return file.exists() && file.delete();
        }, diskWriter);
    }

    /**
     * Delete all snapshots for an arena (used when an arena is deleted).
     */
    public CompletableFuture<Void> deleteAllSnapshots(@NotNull final String arenaName) {
        // Evict cache entries.
        synchronized (cache) {
            reads.keySet().removeIf(key -> key.startsWith(arenaName + ":"));
            for (final String key : List.copyOf(cache.keySet())) {
                if (key.startsWith(arenaName + ":")) evictSnapshot(key);
            }
        }
        return CompletableFuture.runAsync(() -> {
            final File dir = arenaDir(arenaName);
            idCounters.remove(arenaName);
            if (!dir.exists()) return;
            final File[] files = dir.listFiles();
            try {
                if (files == null) throw new IOException("Could not list " + dir);
                for (final File f : files) {
                    if (f.getName().matches("[1-9][0-9]*[.](ardx|sarp)") && !f.isDirectory()) {
                        Files.deleteIfExists(f.toPath());
                    }
                }
                try {
                    Files.deleteIfExists(dir.toPath());
                } catch (final java.nio.file.DirectoryNotEmptyException kept) {
                    plugin.getSLF4JLogger().warn("Preserved unrelated files in {}", dir);
                }
            } catch (final IOException e) {
                throw new java.io.UncheckedIOException("Could not delete arena snapshots", e);
            }
        }, diskWriter);
    }

    /**
     * Evict all cached snapshots (frees memory; next load re-reads from disk).
     */
    public void clearCache() {
        synchronized (cache) {
            cache.clear();
            cachedBytes = 0;
        }
    }

    /**
     * Shutdown: flush pending disk writes, then close executors.
     */
    public void shutdown() {
        scanner.shutdown();
        compressionPool.shutdown();
        try {
            if (!compressionPool.awaitTermination(5, TimeUnit.SECONDS)) {
                plugin.getSLF4JLogger().warn("Snapshot compression did not drain before shutdown");
            }
            diskWriter.shutdown();
            if (!diskWriter.awaitTermination(10, TimeUnit.SECONDS)) {
                plugin.getSLF4JLogger().warn("Snapshot writes are still draining during shutdown");
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            diskWriter.shutdown();
            clearCache();
        }
    }

    // -----------------------------------------------------------------------
    // Filesystem helpers
    // -----------------------------------------------------------------------

    @NotNull File snapshotsRoot() {
        return new File(plugin.getDataFolder(), "snapshots");
    }

    @NotNull File arenaDir(@NotNull final String arenaName) {
        if (arenaName.isEmpty() || !ColorUtil.sanitizeName(arenaName).equals(arenaName)) {
            throw new IllegalArgumentException("Invalid snapshot arena name");
        }
        final Path path = snapshotsRoot().toPath().resolve(arenaName);
        if (Files.isSymbolicLink(path)) throw new IllegalArgumentException("Snapshot arena directory is a symbolic link");
        return path.toFile();
    }

    @NotNull File snapshotFile(@NotNull final String arenaName, final long snapshotId) {
        final File dir = arenaDir(arenaName);
        final File ardx = new File(dir, snapshotId + ".ardx");
        final File legacy = new File(dir, snapshotId + ".sarp");
        final File chosen = !ardx.exists() && legacy.exists() ? legacy : ardx;
        if (Files.isSymbolicLink(chosen.toPath())) throw new IllegalArgumentException("Snapshot file is a symbolic link");
        return chosen;
    }

    private long nextSnapshotId(@NotNull final String arenaName) {
        return idCounters.computeIfAbsent(arenaName, k -> new AtomicLong(loadMaxSnapshotId(k)))
                .incrementAndGet();
    }

    /**
     * Remap in-memory id counters and soft cache keys when an arena is renamed.
     */
    public void remapArenaName(@NotNull final String oldName, @NotNull final String newName) {
        final AtomicLong counter = idCounters.remove(oldName);
        if (counter != null) {
            idCounters.put(newName, counter);
        }
        final String oldPrefix = oldName + ":";
        synchronized (cache) {
            reads.keySet().removeIf(key -> key.startsWith(oldPrefix) || key.startsWith(newName + ":"));
            for (final String key : List.copyOf(cache.keySet())) {
                if (key.startsWith(oldPrefix)) {
                    cache.put(newName + key.substring(oldName.length()), cache.remove(key));
                }
            }
        }
    }

    /** Move the directory on the caller's async worker while the arena is reserved. */
    public boolean renameSnapshotDirectory(@NotNull final String oldName, @NotNull final String newName) {
        try {
            final Path from = arenaDir(oldName).toPath();
            final Path to = arenaDir(newName).toPath();
            if (Files.notExists(from)) return true;
            if (Files.exists(to)) throw new IOException("Target snapshot directory already exists");
            Files.move(from, to, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            return true;
        } catch (final IOException | IllegalArgumentException error) {
            plugin.getSLF4JLogger().error("Snapshot directory rename failed {} to {}", oldName, newName, error);
            return false;
        }
    }

    private long loadMaxSnapshotId(@NotNull final String arenaName) {
        final File dir = arenaDir(arenaName);
        if (!dir.exists()) return 0L;
        final File[] files = dir.listFiles((d, name) -> name.endsWith(".ardx") || name.endsWith(".sarp"));
        if (files == null) return 0L;
        long max = 0L;
        for (final File f : files) {
            final long id = parseSnapshotId(f.getName());
            if (id > max) max = id;
        }
        return max;
    }

    private static long parseSnapshotId(@NotNull final String filename) {
        final int dot = filename.lastIndexOf('.');
        if (dot <= 0) return 0L;
        try {
            return Long.parseLong(filename.substring(0, dot));
        } catch (final NumberFormatException e) {
            return 0L;
        }
    }

    private static @NotNull String cacheKey(@NotNull final String arenaName, final long snapshotId) {
        return arenaName + ":" + snapshotId;
    }

    /** @return the configured maximum snapshots per arena (older ones are pruned). */
    public int maxSnapshotsPerArena() {
        return configManager.storage().maxSnapshotsPerArena;
    }

    /**
     * Prune old snapshots beyond the configured limit.
     * Must run entirely on {@code diskWriter} — never nest another diskWriter future.
     */
    public void pruneOldSnapshots(@NotNull final String arenaName) {
        diskWriter.submit(() -> {
            try {
                final File dir = arenaDir(arenaName);
                if (!dir.exists()) return;
                final File[] files = dir.listFiles((d, name) -> name.endsWith(".ardx") || name.endsWith(".sarp"));
                if (files == null || files.length == 0) return;
                final List<File> sorted = new ArrayList<>(List.of(files));
                sorted.removeIf(f -> parseSnapshotId(f.getName()) <= 0);
                sorted.sort((a, b) -> Long.compare(parseSnapshotId(b.getName()), parseSnapshotId(a.getName())));
                final int max = maxSnapshotsPerArena();
                final long current = java.util.Optional.ofNullable(plugin.arenaManager().getArena(arenaName))
                        .map(Arena::latestSnapshotId).orElse(0L);
                final java.util.Set<Long> keep = new java.util.HashSet<>();
                if (current > 0) keep.add(current);
                for (final File f : sorted) {
                    final long id = parseSnapshotId(f.getName());
                    if (keep.contains(id)) continue;
                    if (keep.size() < max) {
                        keep.add(id);
                        continue;
                    }
                    if (!f.delete()) {
                        plugin.getSLF4JLogger().warn("Could not delete old snapshot {}", f.getName());
                    }
                    evictSnapshot(cacheKey(arenaName, id));
                }
            } catch (final Exception e) {
                plugin.getSLF4JLogger().warn("Snapshot prune failed for {}", arenaName, e);
            }
        });
    }
}
