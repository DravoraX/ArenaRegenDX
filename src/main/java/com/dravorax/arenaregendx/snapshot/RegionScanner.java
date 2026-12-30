/*
 * ArenaRegenDX - High-performance arena regeneration
 * Copyright (C) 2026 DravoraX. All rights reserved.
 * Licensed exclusively to DravoraX.
 */

package com.dravorax.arenaregendx.snapshot;

import com.dravorax.arenaregendx.ArenaRegenDXPlugin;
import com.dravorax.arenaregendx.scheduler.ServerAccess;
import com.dravorax.arenaregendx.config.Settings;
import com.dravorax.arenaregendx.scheduler.SchedulerAdapter;
import com.dravorax.arenaregendx.scheduler.TaskHandle;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import com.dravorax.arenaregendx.nms.ChunkSections;
import org.bukkit.block.BlockState;
import org.bukkit.block.TileState;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Entity;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Captures a cuboid into a {@link Snapshot} without holding a repeating task
 * after the last chunk finishes (the original scanner leaked that timer).
 *
 * @author DravoraX
 */
public final class RegionScanner {

    private final ArenaRegenDXPlugin plugin;
    private final SchedulerAdapter scheduler;
    private final java.util.function.Supplier<Settings.PerformanceSettings> perfSupplier;
    private final java.util.Set<CompletableFuture<Snapshot>> active = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    public RegionScanner(@NotNull final ArenaRegenDXPlugin plugin,
                         @NotNull final SchedulerAdapter scheduler,
                         @NotNull final Settings.PerformanceSettings perf) {
        this(plugin, scheduler, () -> perf);
    }

    public RegionScanner(@NotNull final ArenaRegenDXPlugin plugin,
                         @NotNull final SchedulerAdapter scheduler,
                         @NotNull final java.util.function.Supplier<Settings.PerformanceSettings> perfSupplier) {
        this.plugin = plugin;
        this.scheduler = scheduler;
        this.perfSupplier = perfSupplier;
    }

    public @NotNull CompletableFuture<Snapshot> scan(@NotNull final World world,
                                                     @NotNull final Location min,
                                                     @NotNull final Location max) {
        final CompletableFuture<Snapshot> future = new CompletableFuture<>();

        final int minX = Math.min(min.getBlockX(), max.getBlockX());
        final int minY = Math.min(min.getBlockY(), max.getBlockY());
        final int minZ = Math.min(min.getBlockZ(), max.getBlockZ());
        final int maxX = Math.max(min.getBlockX(), max.getBlockX());
        final int maxY = Math.max(min.getBlockY(), max.getBlockY());
        final int maxZ = Math.max(min.getBlockZ(), max.getBlockZ());
        final Snapshot.Origin origin = new Snapshot.Origin(world.getUID(), minX, minY, minZ);
        final int sizeX = maxX - minX + 1;
        final int sizeY = maxY - minY + 1;
        final int sizeZ = maxZ - minZ + 1;
        final int totalBlocks;
        try {
            totalBlocks = SnapshotSerializer.checkedBlockCount(sizeX, sizeY, sizeZ);
        } catch (final java.io.IOException error) {
            return CompletableFuture.failedFuture(error);
        }
        final long maxBlocks = Math.min(SnapshotSerializer.MAX_BLOCKS, Runtime.getRuntime().maxMemory() / 24);
        if (totalBlocks <= 0L || totalBlocks > maxBlocks) {
            future.completeExceptionally(new IllegalArgumentException(
                    "Region too large: " + totalBlocks + " blocks (limit " + maxBlocks + " for this server heap)."));
            return future;
        }
        active.add(future);
        future.whenComplete((result, error) -> active.remove(future));
        if (closed) {
            future.completeExceptionally(new IllegalStateException("Snapshot capture is shutting down"));
            return future;
        }

        final int[] blockDataIds = new int[totalBlocks];
        final Map<BlockData, Integer> dedup = new ConcurrentHashMap<>(256);
        final List<BlockData> palette = new ArrayList<>(256);
        final Object dedupLock = new Object();
        final Map<Integer, byte[]> tileEntities = new ConcurrentHashMap<>();
        final List<Snapshot.EntityPayload> entities = new ArrayList<>();

        final int minChunkX = minX >> 4;
        final int minChunkZ = minZ >> 4;
        final int chunksX = (maxX >> 4) - minChunkX + 1;
        final int chunksZ = (maxZ >> 4) - minChunkZ + 1;
        final int totalChunks = Math.multiplyExact(chunksX, chunksZ);
        final AtomicInteger remaining = new AtomicInteger(totalChunks);
        final AtomicInteger cursor = new AtomicInteger();
        final AtomicInteger pending = new AtomicInteger();
        final Settings.PerformanceSettings performance = perfSupplier.get();
        final int batchSize = ServerAccess.PAPER ? Math.clamp(performance.chunkBatchSize, 1, 32) : 1;
        // Reuse only a window of offsets, even for arenas spanning thousands of chunks.
        final int[] offsets = new int[batchSize];
        final long createdAt = System.currentTimeMillis();
        final TaskHandle[] handle = new TaskHandle[1];

        try {
            handle[0] = scheduler.runGlobalRepeating(() -> {
                if (future.isDone()) {
                    cancelDriver(handle);
                    return;
                }
                if (pending.get() != 0) return;
                // No region owns these slots while pending is zero.
                if (offsets[0] < 0) {
                    boolean complete = true;
                    for (int i = 0; i < Math.min(batchSize, totalChunks - cursor.get()); i++) {
                        if (offsets[i] >= 0) complete = false;
                    }
                    if (complete) {
                        cursor.addAndGet(batchSize);
                        java.util.Arrays.fill(offsets, 0);
                    }
                }
                final int start = cursor.get();
                final int end = Math.min(totalChunks, start + batchSize);
                if (start == end) return;
                final long budget = plugin.tpsMonitor().adaptiveNanosBudget()
                        / Math.max(1, active.size() + (plugin.regenManager().isRegenerating() ? 1 : 0));
                final Map<Thread, Long> deadlines = new ConcurrentHashMap<>();
                pending.set(end - start);
                for (int i = start; i < end; i++) {
                    final int slot = i - start;
                    if (offsets[slot] < 0) {
                        pending.decrementAndGet();
                        continue;
                    }
                    final int cx = minChunkX + i % chunksX;
                    final int cz = minChunkZ + i / chunksX;
                    final Location chunkCenter = new Location(world, (cx << 4) + 8, minY, (cz << 4) + 8);
                    final var settled = new java.util.concurrent.atomic.AtomicBoolean();
                    final java.util.function.Consumer<Throwable> settle = error -> {
                        if (!settled.compareAndSet(false, true)) return;
                        try {
                            if (error != null) {
                                future.completeExceptionally(new IllegalStateException(
                                        "Snapshot capture failed at chunk " + cx + "," + cz, error));
                            } else if (offsets[slot] < 0 && remaining.decrementAndGet() == 0 && !future.isDone()) {
                                finishScan(future, sizeX, sizeY, sizeZ, createdAt, origin,
                                        palette, blockDataIds, tileEntities, entities, dedupLock);
                            }
                        } catch (final Throwable failure) {
                            future.completeExceptionally(failure);
                        } finally {
                            pending.decrementAndGet();
                        }
                    };
                    try {
                        ServerAccess.load(world, cx, cz).whenComplete((chunk, loadError) -> {
                            if (loadError != null || chunk == null) {
                                settle.accept(loadError != null ? loadError : new IllegalStateException("Chunk not loaded"));
                                return;
                            }
                            if (future.isDone()) {
                                settle.accept(null);
                                return;
                            }
                            try {
                                scheduler.runAtLocation(chunkCenter, () -> {
                                    try {
                                        if (!future.isDone()) {
                                            final long now = System.nanoTime();
                                            final long deadline = deadlines.computeIfAbsent(Thread.currentThread(),
                                                    thread -> now + budget);
                                            if (now < deadline && world.isChunkLoaded(cx, cz)) {
                                                offsets[slot] = scanChunk(world, cx, cz, minX, minY, minZ, sizeX, sizeY, sizeZ,
                                                        blockDataIds, dedup, palette, dedupLock, tileEntities, entities,
                                                        performance.nbtTiles, offsets[slot], deadline);
                                            }
                                        }
                                        settle.accept(null);
                                    } catch (final Throwable error) {
                                        settle.accept(error);
                                    }
                                }, () -> settle.accept(new IllegalStateException("Region scheduler rejected chunk")));
                            } catch (final Throwable error) {
                                settle.accept(error);
                            }
                        });
                    } catch (final Throwable error) {
                        settle.accept(error);
                    }
                }
            }, 1L, 1L);
        } catch (final Throwable error) {
            future.completeExceptionally(error);
        }

        future.whenComplete((snapshot, failure) -> cancelDriver(handle));
        return future;
    }

    private static void cancelDriver(final TaskHandle[] handle) {
        final TaskHandle h = handle[0];
        if (h != null) {
            try {
                h.cancel();
            } catch (final Throwable ignored) {
            }
            handle[0] = null;
        }
    }

    public void shutdown() {
        closed = true;
        for (final CompletableFuture<Snapshot> scan : active) {
            scan.completeExceptionally(new IllegalStateException("Snapshot capture stopped for shutdown"));
        }
    }

    private void finishScan(@NotNull final CompletableFuture<Snapshot> future,
                            final int sizeX, final int sizeY, final int sizeZ,
                            final long createdAt, final Snapshot.Origin origin,
                            @NotNull final List<BlockData> palette,
                            @NotNull final int[] blockDataIds,
                            @NotNull final Map<Integer, byte[]> tileEntities,
                            @NotNull final List<Snapshot.EntityPayload> entities,
                            @NotNull final Object dedupLock) {
        final String[] uniqueBlockData;
        synchronized (dedupLock) {
            uniqueBlockData = new String[palette.size()];
            for (int i = 0; i < palette.size(); i++) {
                uniqueBlockData[i] = palette.get(i).getAsString();
            }
        }
        final Snapshot snapshot = new Snapshot(
                sizeX, sizeY, sizeZ, createdAt,
                uniqueBlockData, blockDataIds,
                new HashMap<>(tileEntities),
                entities.toArray(new Snapshot.EntityPayload[0]), origin
        );
        snapshot.resolvePalette();
        future.complete(snapshot);
    }

    private int scanChunk(@NotNull final World world, final int chunkX, final int chunkZ,
                           final int originX, final int originY, final int originZ,
                           final int sizeX, final int sizeY, final int sizeZ,
                           final int[] blockDataIds,
                           @NotNull final Map<BlockData, Integer> dedup,
                           @NotNull final List<BlockData> palette,
                           @NotNull final Object dedupLock,
                           @NotNull final Map<Integer, byte[]> tileEntities,
                           @NotNull final List<Snapshot.EntityPayload> entities, final boolean preferNbt,
                           int offset, final long deadline) {
        final Chunk chunk;
        try {
            chunk = world.getChunkAt(chunkX, chunkZ);
        } catch (final Throwable t) {
            ArenaRegenDXPlugin.LOG.warn("Could not load chunk {},{}", chunkX, chunkZ, t);
            throw new IllegalStateException("Chunk load failed at " + chunkX + "," + chunkZ, t);
        }

        final int blockStartX = Math.max(originX, chunkX << 4);
        final int blockEndX = Math.min(originX + sizeX - 1, (chunkX << 4) + 15);
        final int blockStartZ = Math.max(originZ, chunkZ << 4);
        final int blockEndZ = Math.min(originZ + sizeZ - 1, (chunkZ << 4) + 15);
        final int width = blockEndX - blockStartX + 1;
        final int depth = blockEndZ - blockStartZ + 1;
        final int count = width * depth * sizeY;
        final ChunkSections reader = com.dravorax.arenaregendx.regen.FastBlockWriter.nmsEnabled()
                ? ChunkSections.read(chunk, world.getMinHeight()) : null;
        Object previous = null;
        int dataId = -1;
        final int start = offset;
        while (offset < count) {
            if (offset > start && System.nanoTime() >= deadline) return offset;
            final int y = originY + offset / (width * depth);
            final int z = blockStartZ + offset / width % depth;
            final int rowBase = sizeX * (z - originZ + sizeZ * (y - originY));
            for (int x = blockStartX; x <= blockEndX; x++) {
                final Object state = reader == null ? null : reader.stateAt(x, y, z);
                if (state == null || previous != state) {
                    final BlockData data = chunk.getBlock(x & 15, y, z & 15).getBlockData();
                    dataId = intern(data, dedup, palette, dedupLock);
                    previous = state;
                }
                blockDataIds[(x - originX) + rowBase] = dataId;
            }
            offset += width;
        }
        if (offset > start && System.nanoTime() >= deadline) return offset;

        // Tile entities: iterate the chunk's tile list instead of getState() per block.
        for (final BlockState state : chunk.getTileEntities()) {
            if (!(state instanceof TileState)) {
                continue;
            }
            final int x = state.getX();
            final int y = state.getY();
            final int z = state.getZ();
            if (x < originX || x >= originX + sizeX
                    || y < originY || y >= originY + sizeY
                    || z < originZ || z >= originZ + sizeZ) {
                continue;
            }
            final byte[] payload = TileEntitySerializer.capture(state, preferNbt);
            if (payload == null) {
                throw new IllegalStateException("Could not capture " + state.getType() + " tile at " + x + "," + y + "," + z);
            }
            final int flat = (x - originX) + sizeX * ((z - originZ) + sizeZ * (y - originY));
            tileEntities.put(flat, payload);
        }

        for (final Entity entity : chunk.getEntities()) {
            final Location loc = entity.getLocation();
            if (loc.getBlockX() < originX || loc.getBlockX() >= originX + sizeX) continue;
            if (loc.getBlockY() < originY || loc.getBlockY() >= originY + sizeY) continue;
            if (loc.getBlockZ() < originZ || loc.getBlockZ() >= originZ + sizeZ) continue;
            final Snapshot.EntityPayload payload = EntitySerializer.capture(entity);
            if (payload != null) {
                synchronized (entities) {
                    entities.add(payload);
                }
            }
        }
        return -1;
    }

    private int intern(@NotNull final BlockData data,
                       @NotNull final Map<BlockData, Integer> dedup,
                       @NotNull final List<BlockData> palette,
                       @NotNull final Object lock) {
        final Integer existing = dedup.get(data);
        if (existing != null) {
            return existing;
        }
        synchronized (lock) {
            final Integer cached = dedup.get(data);
            if (cached != null) {
                return cached;
            }
            final int id = palette.size();
            palette.add(data);
            dedup.put(data, id);
            return id;
        }
    }
}
