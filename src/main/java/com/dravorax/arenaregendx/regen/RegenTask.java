/*
 * ArenaRegenDX - High-performance arena regeneration
 * Copyright (C) 2026 DravoraX. All rights reserved.
 * Licensed exclusively to DravoraX.
 */

package com.dravorax.arenaregendx.regen;

import com.dravorax.arenaregendx.ArenaRegenDXPlugin;
import com.dravorax.arenaregendx.scheduler.ServerAccess;
import com.dravorax.arenaregendx.arena.ChangeTracker;
import com.dravorax.arenaregendx.arena.ExclusionIndex;
import com.dravorax.arenaregendx.nms.ChunkSections;
import com.dravorax.arenaregendx.nms.NmsAccess;
import com.dravorax.arenaregendx.scheduler.SchedulerAdapter;
import com.dravorax.arenaregendx.scheduler.SchedulerProvider;
import com.dravorax.arenaregendx.snapshot.EntitySerializer;
import com.dravorax.arenaregendx.snapshot.Snapshot;
import com.dravorax.arenaregendx.snapshot.TileEntitySerializer;
import com.dravorax.arenaregendx.snapshot.UniformSections;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.IntFunction;

/** Applies a validated snapshot in resumable batches on the owning chunk regions. */
public final class RegenTask {

    // Allow cheap loaded work to use spare time. Cold prefetch remains bounded separately.
    private static final int LOCAL_CHUNKS_PER_BATCH = 96;
    private static final int ORDERED_CHUNKS_PER_BATCH = 24;

    private enum Phase { EVACUATE, BLOCKS, ENTITIES }

    private final ArenaRegenDXPlugin plugin;
    private final SchedulerAdapter scheduler;
    // Completed tasks are returned by the public API. Detach bulk data before handing
    // the result to callers that may keep their futures for statistics.
    private Snapshot snapshot;
    private final World world;
    private final int originX, originY, originZ;
    private final RegenMode mode;
    private final boolean safeMode;
    private final ExclusionIndex exclusions;
    private final boolean deltaSkip;
    private long @Nullable [] dirty;
    private final int parallelism;
    private @Nullable Consumer<RegenTask> onComplete;
    private @Nullable Consumer<Float> onProgress;

    private final int sizeX, sizeY, sizeZ;
    private final int minChunkX, minChunkZ, chunksX, totalChunks;
    private final int maxRadius;
    private int[] ids;
    private BlockData[] palette;
    private boolean[] airFlags;
    private Map<Integer, byte[]> tiles;
    private boolean[] tilePalette;
    private Map<Integer, List<Snapshot.EntityPayload>> entitiesByChunk = new HashMap<>();
    private final Map<Integer, CompletableFuture<Chunk>> lookahead = new HashMap<>();
    private @Nullable UniformSections uniformSections;
    private Object @Nullable [] nativePalette;
    private final boolean singleThreaded;

    /** Offsets survive a change in the number of chunks scheduled in a batch. */
    private int[] chunkOffsets;
    private boolean[] cleanedChunks;
    private int chunkCursor;
    private int orderedOffset;
    private int layerY;
    private int waveRadius;
    private int dirtyCursor;
    private int phaseChunk;

    private final AtomicInteger visited = new AtomicInteger();
    private final AtomicInteger written = new AtomicInteger();
    private final AtomicInteger skipped = new AtomicInteger();
    private final AtomicInteger sectionSkipped = new AtomicInteger();
    private final AtomicInteger excluded = new AtomicInteger();
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private final int totalBlocks;
    private final int dirtySize;
    private boolean applying;
    private @Nullable WorkerQuota workerQuota;

    /** A global driver tick can dispatch work for several regions. Charge only
     * time spent executing on each worker, never the wait for chunk I/O. */
    static final class WorkerQuota {
        private final long limit;
        private final Map<Thread, Long> used = new ConcurrentHashMap<>();

        WorkerQuota(long limit) { this.limit = limit; }

        long remaining() {
            return Math.max(0, limit - used.getOrDefault(Thread.currentThread(), 0L));
        }

        void charge(long elapsed) {
            used.merge(Thread.currentThread(), elapsed, Long::sum);
        }
    }

    private long deadline(Map<Thread, Long> deadlines, long nanoBudget) {
        final long now = System.nanoTime();
        final long own = deadlines.computeIfAbsent(Thread.currentThread(), thread -> now + nanoBudget);
        return workerQuota == null ? own : Math.min(own, now + workerQuota.remaining());
    }
    private volatile boolean done;
    private volatile boolean cancelled;
    private volatile Phase phase;
    private @Nullable Location spawn;
    private boolean spawnChecked;
    private boolean skipUnchangedTiles;
    private @Nullable Consumer<Player> playerEvacuated;

    public RegenTask(@NotNull final ArenaRegenDXPlugin plugin,
                     @NotNull final SchedulerAdapter scheduler,
                     @NotNull final Snapshot snapshot,
                     @NotNull final World world,
                     final int originX, final int originY, final int originZ,
                     @NotNull final RegenMode mode,
                     final boolean safeMode,
                     @NotNull final ExclusionIndex exclusions,
                     final boolean deltaSkip,
                     @Nullable final List<Long> dirtyBlocks,
                     final int parallelism,
                     @Nullable final Consumer<RegenTask> onComplete,
                     @Nullable final Consumer<Float> onProgress) {
        this.plugin = plugin;
        this.scheduler = scheduler;
        this.snapshot = snapshot;
        this.world = world;
        this.originX = originX;
        this.originY = originY;
        this.originZ = originZ;
        this.mode = mode;
        this.safeMode = safeMode;
        this.exclusions = exclusions;
        this.deltaSkip = deltaSkip;
        if (dirtyBlocks == null || dirtyBlocks.isEmpty()) {
            this.dirty = null;
        } else {
            final var sorted = new ArrayList<>(dirtyBlocks);
            sorted.sort(Comparator.comparingInt((Long packed) -> ChangeTracker.unpackX(packed) >> 4)
                    .thenComparingInt(packed -> ChangeTracker.unpackZ(packed) >> 4).thenComparingLong(Long::longValue));
            this.dirty = sorted.stream().mapToLong(Long::longValue).toArray();
        }
        this.parallelism = Math.max(1, parallelism);
        this.onComplete = onComplete;
        this.onProgress = onProgress;
        this.sizeX = snapshot.sizeX();
        this.sizeY = snapshot.sizeY();
        this.sizeZ = snapshot.sizeZ();
        this.ids = snapshot.blockDataIds();
        this.palette = snapshot.palette();
        this.airFlags = snapshot.airFlags();
        this.tiles = snapshot.tileEntities();
        this.tilePalette = new boolean[palette.length];
        for (final int flat : tiles.keySet()) tilePalette[ids[flat]] = true;
        this.singleThreaded = !SchedulerProvider.isFolia();
        if (FastBlockWriter.nmsEnabled()) {
            this.nativePalette = new Object[palette.length];
            for (int i = 0; i < palette.length; i++) nativePalette[i] = NmsAccess.nmsState(palette[i]);
            this.uniformSections = deltaSkip ? snapshot.uniformSections(originX, originY, originZ) : null;
        } else {
            this.nativePalette = null;
            this.uniformSections = null;
        }
        this.totalBlocks = snapshot.blockCount();
        this.dirtySize = dirty == null ? 0 : dirty.length;
        this.minChunkX = originX >> 4;
        this.minChunkZ = originZ >> 4;
        this.chunksX = ((originX + sizeX - 1) >> 4) - minChunkX + 1;
        final int chunksZ = ((originZ + sizeZ - 1) >> 4) - minChunkZ + 1;
        this.totalChunks = chunksX * chunksZ;
        this.chunkOffsets = new int[totalChunks];
        this.cleanedChunks = new boolean[totalChunks];
        this.maxRadius = Math.max(sizeX / 2, Math.max(sizeY / 2, sizeZ / 2));
        this.phase = safeMode ? Phase.EVACUATE : Phase.BLOCKS;
        for (final Snapshot.EntityPayload payload : snapshot.entities()) {
            final Location at = new Location(world, payload.x(), payload.y(), payload.z());
            if (inRestoreArea(at)) {
                final int local = ((at.getBlockZ() >> 4) - minChunkZ) * chunksX
                        + (at.getBlockX() >> 4) - minChunkX;
                entitiesByChunk.computeIfAbsent(local, key -> new ArrayList<>()).add(payload);
            }
        }
    }

    void setSpawn(final Location destination) {
        spawn = destination;
        phase = Phase.EVACUATE;
    }

    void setSkipUnchangedTiles(final boolean skip) {
        skipUnchangedTiles = skip;
    }

    void onPlayerEvacuated(final Consumer<Player> listener) {
        playerEvacuated = listener;
    }

    String progressLabel() {
        return switch (phase) {
            case EVACUATE -> "Moving players";
            case BLOCKS -> "Restoring";
            case ENTITIES -> "Decorations";
        };
    }

    public boolean isDone() { return done; }
    public boolean isFailed() { return failure.get() != null; }
    @Nullable Throwable failure() { return failure.get(); }
    public boolean isCancelled() { return cancelled; }
    public boolean dirtyMode() { return dirtySize > 0; }
    public @NotNull RegenMode mode() { return mode; }
    public int blocksApplied() { return written.get(); }
    public int blocksSkipped() { return skipped.get(); }
    public int blocksSkippedBySection() { return sectionSkipped.get(); }
    public int blocksExcluded() { return excluded.get(); }
    public int totalBlocks() { return totalBlocks; }

    public float progress() {
        final int total = dirtyMode() ? dirtySize : totalBlocks;
        return done && !cancelled && !isFailed() ? 1f : Math.min(0.99f, visited.get() / (float) Math.max(1, total));
    }

    public void markFailed() {
        synchronized (this) {
            if (done) return;
            failure.compareAndSet(null, new IllegalStateException("Regeneration dispatch failed"));
            if (applying) return;
        }
        finish();
    }

    void markFailed(final Throwable error) {
        failure.compareAndSet(null, error);
        finish();
    }

    public void cancel() {
        synchronized (this) {
            if (done) return;
            cancelled = true;
            if (applying) return;
        }
        finish();
    }

    private void finish() {
        synchronized (this) {
            if (done) return;
            done = true;
        }
        workerQuota = null;
        lookahead.clear();
        entitiesByChunk = Map.of();
        snapshot = null;
        ids = null;
        palette = null;
        nativePalette = null;
        uniformSections = null;
        airFlags = null;
        tilePalette = null;
        tiles = null;
        chunkOffsets = null;
        cleanedChunks = null;
        dirty = null;
        spawn = null;
        playerEvacuated = null;
        reportProgress();
        onProgress = null;
        final var callback = onComplete;
        onComplete = null;
        if (callback != null) {
            try {
                callback.accept(this);
            } catch (final Throwable error) {
                ArenaRegenDXPlugin.LOG.error("Regen completion handler failed", error);
            }
        }
    }

    private void reportProgress() {
        if (onProgress != null) {
            try {
                onProgress.accept(progress());
            } catch (final RuntimeException error) {
                ArenaRegenDXPlugin.LOG.debug("Regen progress handler failed", error);
            }
        }
    }

    /** The driver dispatches another batch only after the current callback fires. */
    public void applyBatch(final int blockBudget, final long nanoBudget, @NotNull final Runnable onBatchDone) {
        applyBatch(blockBudget, nanoBudget, null, onBatchDone);
    }

    void applyBatch(final int blockBudget, final long nanoBudget, @Nullable final WorkerQuota quota,
                    @NotNull final Runnable onBatchDone) {
        synchronized (this) {
            if (done || cancelled) {
                onBatchDone.run();
                return;
            }
            applying = true;
            workerQuota = quota;
        }
        if (phase == Phase.EVACUATE && spawn != null && !spawnChecked) {
            runRegion(spawn, () -> {
                if (!isSafeDestination(spawn)) {
                    throw new IllegalStateException("The arena spawn needs two clear blocks above a solid floor");
                }
                spawnChecked = true;
                return CompletableFuture.completedFuture(null);
            }, () -> completeBatch(onBatchDone));
        } else if (phase == Phase.EVACUATE || phase == Phase.ENTITIES) {
            final boolean evacuating = phase == Phase.EVACUATE;
            prefetch(phaseChunk);
            if (!evacuating) {
                applyDecorationsBatch(nanoBudget, onBatchDone);
                return;
            }
            if (canRunLocally(phaseChunk)) {
                final long deadline = System.nanoTime() + nanoBudget;
                final int limit = Math.min(totalChunks, phaseChunk + LOCAL_CHUNKS_PER_BATCH);
                final List<CompletableFuture<Void>> moves = new ArrayList<>();
                do {
                    moves.add(evacuateChunk(phaseChunk++));
                } while (phaseChunk < limit && !cancelled && System.nanoTime() < deadline && canRunLocally(phaseChunk));
                CompletableFuture.allOf(moves.toArray(CompletableFuture[]::new)).whenComplete((ignored, error) -> {
                    if (error != null) failure.compareAndSet(null, error);
                    endEvacuationBatch(onBatchDone);
                });
                return;
            }
            applyRegionEntities(true, nanoBudget, onBatchDone);
        } else if (dirty != null) {
            applyDirtyBatch(blockBudget, nanoBudget, onBatchDone);
        } else if (mode == RegenMode.LAYER_BY_LAYER || mode == RegenMode.ANIMATED) {
            applyOrderedBatch(blockBudget, nanoBudget, onBatchDone);
        } else {
            applyChunkBatch(blockBudget, nanoBudget, onBatchDone);
        }
    }

    private void endEvacuationBatch(final Runnable onBatchDone) {
        if (!cancelled && !isFailed() && phaseChunk == totalChunks) {
            phase = Phase.BLOCKS;
            phaseChunk = 0;
        }
        completeBatch(onBatchDone);
    }

    private void applyDecorationsBatch(final long nanoBudget, final Runnable onBatchDone) {
        if (canRunLocally(phaseChunk)) {
            final long deadline = System.nanoTime() + nanoBudget;
            final int end = Math.min(totalChunks, phaseChunk + LOCAL_CHUNKS_PER_BATCH);
            do {
                restoreDecorations(phaseChunk++);
            } while (phaseChunk < end && !cancelled && !isFailed() && System.nanoTime() < deadline
                    && canRunLocally(phaseChunk));
            if (phaseChunk == totalChunks) finish();
            completeBatch(onBatchDone);
            return;
        }
        applyRegionEntities(false, nanoBudget, onBatchDone);
    }

    // Dispatch disjoint ranges. Each worker may continue into adjacent chunks only while
    // loaded and owned by this region. Unfinished ranges are revisited next tick.
    private List<Integer> ranges(final int first, final int width, final int stride, final boolean blocks) {
        final List<Integer> starts = new ArrayList<>(width);
        for (int i = first; i < totalChunks && starts.size() < width;) {
            if (blocks ? chunkOffsets[i] >= 0 : !cleanedChunks[i]) {
                starts.add(i);
                i += stride;
            } else {
                i++;
            }
        }
        return starts;
    }

    private boolean canContinue(final int local) {
        return world.isChunkLoaded(chunkX(local), chunkZ(local))
                && ServerAccess.owns(world, chunkX(local), chunkZ(local));
    }

    private void applyRegionEntities(final boolean evacuating, final long nanoBudget, final Runnable onBatchDone) {
        final int width = singleThreaded ? 1 : parallelism;
        final int stride = singleThreaded ? 1 : Math.clamp(LOCAL_CHUNKS_PER_BATCH / width, 1, 24);
        final Map<Thread, Long> deadlines = new ConcurrentHashMap<>();
        dispatch(ranges(phaseChunk, width, stride, false), start -> {
            final long deadline = deadline(deadlines, nanoBudget);
            final List<CompletableFuture<Void>> moves = new ArrayList<>();
            for (int local = start; local < Math.min(totalChunks, start + stride); local++) {
                if (cancelled || isFailed() || System.nanoTime() >= deadline) break;
                if (cleanedChunks[local]) continue;
                if (local != start && !canContinue(local)) break;
                if (evacuating) moves.add(evacuateChunk(local));
                else restoreDecorations(local);
                cleanedChunks[local] = true;
            }
            return CompletableFuture.allOf(moves.toArray(CompletableFuture[]::new));
        }, () -> {
            while (phaseChunk < totalChunks && cleanedChunks[phaseChunk]) phaseChunk++;
            if (evacuating) {
                if (phaseChunk == totalChunks) java.util.Arrays.fill(cleanedChunks, false);
                endEvacuationBatch(onBatchDone);
            } else {
                if (phaseChunk == totalChunks && !cancelled && !isFailed()) finish();
                completeBatch(onBatchDone);
            }
        });
    }

    private void applyChunkBatch(final int blockBudget, final long nanoBudget, final Runnable onBatchDone) {
        prefetch(chunkCursor);
        if (canRunLocally(chunkCursor)) {
            applyLocalBlockBatch(blockBudget, nanoBudget, onBatchDone);
            return;
        }
        final int width = mode == RegenMode.CHUNK_BY_CHUNK ? 1
                : Math.min(parallelism, Math.max(1, Math.min(blockBudget / 256, (int) (nanoBudget / 500_000L))));
        final int stride = singleThreaded || mode == RegenMode.CHUNK_BY_CHUNK ? 1
                : Math.clamp(LOCAL_CHUNKS_PER_BATCH / width, 1, 24);
        final AtomicInteger remainingChecks = new AtomicInteger(blockBudget);
        final Map<Thread, Long> deadlines = new ConcurrentHashMap<>();
        dispatch(ranges(chunkCursor, width, stride, true), start -> {
            final long deadline = deadline(deadlines, nanoBudget);
            for (int local = start; local < Math.min(totalChunks, start + stride); local++) {
                if (cancelled || isFailed() || System.nanoTime() >= deadline) break;
                if (chunkOffsets[local] < 0) continue;
                if (local != start && !canContinue(local)) break;
                final Slice volume = slice(local, originY, originY + sizeY - 1, false);
                final int wanted = volume.count() - chunkOffsets[local];
                final int before = remainingChecks.getAndUpdate(value -> Math.max(0, value - wanted));
                final int budget = Math.min(wanted, before);
                if (budget == 0) break;
                final SliceResult result = restoreSlice(local, volume, chunkOffsets[local], budget, deadline, false);
                remainingChecks.addAndGet(budget - result.checks);
                chunkOffsets[local] = result.next == volume.count() ? -1 : result.next;
                if (result.next != volume.count()) break;
            }
            return CompletableFuture.completedFuture(null);
        }, () -> {
            while (chunkCursor < totalChunks && chunkOffsets[chunkCursor] < 0) chunkCursor++;
            if (chunkCursor == totalChunks) beginDecorations(deadlines.getOrDefault(Thread.currentThread(), 0L));
            completeBatch(onBatchDone);
        });
    }

    private void applyLocalBlockBatch(final int blockBudget, final long nanoBudget, final Runnable onBatchDone) {
        final long deadline = System.nanoTime() + nanoBudget;
        final int end = Math.min(totalChunks, chunkCursor
                + (mode == RegenMode.CHUNK_BY_CHUNK ? 1 : LOCAL_CHUNKS_PER_BATCH));
        int remaining = blockBudget;
        do {
            final int local = chunkCursor;
            final Slice volume = slice(local, originY, originY + sizeY - 1, false);
            final SliceResult result = restoreSlice(local, volume, chunkOffsets[local], remaining, deadline, false);
            chunkOffsets[local] = result.next;
            remaining -= result.checks;
            if (result.next != volume.count()) break;
            chunkCursor++;
        } while (chunkCursor < end && remaining > 0 && !cancelled && !isFailed()
                && System.nanoTime() < deadline && canRunLocally(chunkCursor));
        if (chunkCursor == totalChunks) beginDecorations(deadline);
        completeBatch(onBatchDone);
    }

    private void beginDecorations(final long deadline) {
        phase = Phase.ENTITIES;
        if (totalChunks > LOCAL_CHUNKS_PER_BATCH) return;
        // A small arena often fits in one region and still has time left in the final block batch.
        try {
            while (phaseChunk < totalChunks && !cancelled && !isFailed() && System.nanoTime() < deadline
                    && world.isChunkLoaded(chunkX(phaseChunk), chunkZ(phaseChunk))
                    && ServerAccess.owns(world, chunkX(phaseChunk), chunkZ(phaseChunk))) {
                restoreDecorations(phaseChunk++);
            }
            if (phaseChunk == totalChunks && !cancelled && !isFailed()) finish();
        } catch (final Throwable error) {
            failure.compareAndSet(null, error);
        }
    }

    private boolean canRunLocally(final int local) {
        return singleThreaded && local < totalChunks && ServerAccess.owns(world, chunkX(local), chunkZ(local))
                && world.isChunkLoaded(chunkX(local), chunkZ(local));
    }

    private void prefetch(final int first) {
        if (!ServerAccess.PAPER) return;
        final int end = Math.min(totalChunks, first + Math.min(24, Math.max(8, parallelism * 6)));
        lookahead.keySet().removeIf(local -> local < first || local >= end);
        for (int local = first; local < end; local++) {
            if (world.isChunkLoaded(chunkX(local), chunkZ(local))) continue;
            final int x = chunkX(local), z = chunkZ(local);
            try {
                lookahead.computeIfAbsent(local, ignored -> world.getChunkAtAsync(x, z, true));
            } catch (final RuntimeException unavailable) {
                // The normal region dispatch will report a failure if this chunk is needed.
                return;
            }
        }
    }

    private void applyOrderedBatch(final int blockBudget, final long nanoBudget, final Runnable onBatchDone) {
        final boolean wave = mode == RegenMode.ANIMATED;
        final int middleY = originY + sizeY / 2;
        final int lowY = wave ? Math.max(originY, middleY - waveRadius) : originY + layerY;
        final int highY = wave ? Math.min(originY + sizeY - 1, middleY + waveRadius) : lowY;
        // Only visit chunk columns intersecting this wave. Preserve the layer/radius
        // barrier while filling the rest of a tick with adjacent owned chunks.
        final int minX = wave ? Math.max(originX, originX + sizeX / 2 - waveRadius) : originX;
        final int maxX = wave ? Math.min(originX + sizeX - 1, originX + sizeX / 2 + waveRadius) : originX + sizeX - 1;
        final int minZ = wave ? Math.max(originZ, originZ + sizeZ / 2 - waveRadius) : originZ;
        final int maxZ = wave ? Math.min(originZ + sizeZ - 1, originZ + sizeZ / 2 + waveRadius) : originZ + sizeZ - 1;
        final int first = ((minZ >> 4) - minChunkZ) * chunksX + (minX >> 4) - minChunkX;
        final int columns = (maxX >> 4) - (minX >> 4) + 1;
        final int count = columns * ((maxZ >> 4) - (minZ >> 4) + 1);
        final int start = first + chunkCursor / columns * chunksX + chunkCursor % columns;
        dispatch(List.of(start), ignored -> {
            final long deadline = System.nanoTime() + nanoBudget;
            int remaining = blockBudget;
            int local = start;
            for (int i = 0; i < ORDERED_CHUNKS_PER_BATCH && !cancelled && !isFailed(); i++) {
                final Slice volume = slice(local, lowY, highY, wave);
                final SliceResult result = restoreSlice(local, volume, orderedOffset, remaining, deadline, wave);
                remaining -= result.checks;
                orderedOffset = result.next;
                if (orderedOffset != volume.count()) break;
                orderedOffset = 0;
                if (++chunkCursor == count) {
                    chunkCursor = 0;
                    if (wave ? ++waveRadius > maxRadius : ++layerY == sizeY) phase = Phase.ENTITIES;
                    break;
                }
                if (remaining <= 0 || System.nanoTime() >= deadline) break;
                local = first + chunkCursor / columns * chunksX + chunkCursor % columns;
                if (!world.isChunkLoaded(chunkX(local), chunkZ(local))
                        || !ServerAccess.owns(world, chunkX(local), chunkZ(local))) break;
            }
            return CompletableFuture.completedFuture(null);
        }, () -> completeBatch(onBatchDone));
    }

    private void applyDirtyBatch(final int blockBudget, final long nanoBudget, final Runnable onBatchDone) {
        final long first = dirty[dirtyCursor];
        final int cx = ChangeTracker.unpackX(first) >> 4;
        final int cz = ChangeTracker.unpackZ(first) >> 4;
        final Location at = chunkLocation(cx, cz);
        runRegion(at, () -> {
            final Chunk chunk = world.getChunkAt(cx, cz);
            final long deadline = System.nanoTime() + nanoBudget;
            final Counts counts = new Counts();
            for (int work = 0; dirtyCursor < dirty.length && work < blockBudget && !cancelled; work++) {
                final long packed = dirty[dirtyCursor];
                final int x = ChangeTracker.unpackX(packed);
                final int z = ChangeTracker.unpackZ(packed);
                if ((x >> 4) != cx || (z >> 4) != cz || (work > 0 && System.nanoTime() >= deadline)) break;
                restoreVoxel(chunk, null, x, ChangeTracker.unpackY(packed), z, counts);
                dirtyCursor++;
            }
            counts.publish();
            if (dirtyCursor == dirty.length) phase = Phase.ENTITIES;
            return CompletableFuture.completedFuture(null);
        }, () -> completeBatch(onBatchDone));
    }

    private Slice slice(final int local, final int lowY, final int highY, final boolean wave) {
        int minX = Math.max(originX, chunkX(local) << 4);
        int maxX = Math.min(originX + sizeX - 1, (chunkX(local) << 4) + 15);
        int minZ = Math.max(originZ, chunkZ(local) << 4);
        int maxZ = Math.min(originZ + sizeZ - 1, (chunkZ(local) << 4) + 15);
        if (wave) {
            minX = Math.max(minX, originX + sizeX / 2 - waveRadius);
            maxX = Math.min(maxX, originX + sizeX / 2 + waveRadius);
            minZ = Math.max(minZ, originZ + sizeZ / 2 - waveRadius);
            maxZ = Math.min(maxZ, originZ + sizeZ / 2 + waveRadius);
        }
        return new Slice(minX, lowY, minZ, Math.max(0, maxX - minX + 1), Math.max(0, maxZ - minZ + 1), highY - lowY + 1);
    }

    private SliceResult restoreSlice(final int local, final Slice slice, int offset,
                                     final int blockBudget, final long deadline, final boolean wave) {
        final int count = slice.count();
        if (offset == count) return new SliceResult(offset, 0);
        final Chunk chunk = world.getChunkAt(chunkX(local), chunkZ(local));
        final ChunkSections reader = !deltaSkip || nativePalette == null ? null : ChunkSections.read(chunk, world.getMinHeight());
        final Object level = !wave && reader != null && FastBlockWriter.nmsEnabled()
                ? NmsAccess.levelHandle(world) : null;
        final int plane = slice.width * slice.depth;
        final int centerX = originX + sizeX / 2;
        final int centerY = originY + sizeY / 2;
        final int centerZ = originZ + sizeZ / 2;
        final Counts counts = new Counts();
        int checks = 0;
        int lastWrites = 0;
        while (offset < count && checks < blockBudget && !cancelled && !isFailed()) {
            // A native equality check is cheap. Check the clock after a changed row, individual write or 32 reads.
            if (checks > 0 && (counts.writes != lastWrites || (checks & 31) == 0)) {
                if (System.nanoTime() >= deadline) break;
                lastWrites = counts.writes;
            }
            checks++;
            final int x = slice.x + offset % slice.width;
            final int y = slice.y + offset / plane;
            final int z = slice.z + offset / slice.width % slice.depth;
            if (!wave && reader != null && uniformSections != null && offset % plane == 0 && (offset == 0 || (y & 15) == 0)) {
                final int lastY = Math.min(slice.y + slice.height - 1, y | 15);
                final int id = uniformSections.paletteId(chunkX(local), y, chunkZ(local));
                if (id >= 0 && !exclusions.canIntersect(slice.x, y, slice.z,
                        slice.x + slice.width - 1, lastY, slice.z + slice.depth - 1)
                        && reader.allMatch(y, nativePalette[id], airFlags[id])) {
                    final int unchanged = (lastY - y + 1) * plane;
                    counts.skips += unchanged;
                    counts.sections += unchanged;
                    offset += unchanged;
                    continue;
                }
            }
            if (!wave && reader != null && x == slice.x && slice.width > 1
                    && !exclusions.canIntersect(x, y, z, x + slice.width - 1, y, z)) {
                final int flat = snapshot.flatIndex(x - originX, y - originY, z - originZ);
                if (reader.matchesRow(x, y, z, slice.width, ids, flat, nativePalette, tilePalette)) {
                    counts.skips += slice.width;
                    offset += slice.width;
                    continue;
                }
                // A changed row still compares each voxel. Reuse the coordinates and flat
                // offset, and only enter the general writer for tiles or unsupported states.
                if (level != null && checks - 1 + slice.width <= blockBudget) {
                    final int processed = restoreRow(chunk, reader, level, x, y, z, flat, slice.width, counts);
                    offset += processed;
                    checks += processed - 1;
                    // A tile can end the fast path mid-row. Resume the slice at the next
                    // voxel while time remains, including when every row contains a tile.
                    if (System.nanoTime() >= deadline) break;
                    lastWrites = counts.writes;
                    continue;
                }
            }
            if (wave && Math.abs(y - centerY) < waveRadius && Math.abs(z - centerZ) < waveRadius
                    && Math.abs(x - centerX) < waveRadius) {
                offset += Math.min(slice.x + slice.width, centerX + waveRadius) - x;
                continue;
            }
            restoreVoxel(chunk, reader, x, y, z, counts);
            offset++;
        }
        counts.publish();
        return new SliceResult(offset, checks);
    }

    private int restoreRow(final Chunk chunk, final ChunkSections reader, final Object level,
                           final int x, final int y, final int z, final int flat, final int width,
                           final Counts counts) {
        for (int i = 0; i < width; i++) {
            final int id = ids[flat + i];
            final Object state = nativePalette[id];
            if (!tilePalette[id] && state != null) {
                final Boolean match = reader.matches(x + i, y, z, state, airFlags[id]);
                if (Boolean.TRUE.equals(match)) {
                    counts.skips++;
                    continue;
                }
                if (match != null && NmsAccess.write(level, x + i, y, z, state)) {
                    counts.writes++;
                    continue;
                }
            }
            // Preserve the per-write time check for expensive tile or fallback work.
            restoreVoxel(chunk, reader, x + i, y, z, counts);
            return i + 1;
        }
        return width;
    }

    // A slice belongs to one region. Publish statistics once, avoiding shared writes per voxel.
    private final class Counts {
        int writes, skips, sections, protectedBlocks;

        void publish() {
            if (writes != 0) written.addAndGet(writes);
            if (skips != 0) skipped.addAndGet(skips);
            if (sections != 0) sectionSkipped.addAndGet(sections);
            if (protectedBlocks != 0) excluded.addAndGet(protectedBlocks);
            visited.addAndGet(writes + skips + protectedBlocks);
        }
    }

    private void restoreVoxel(final Chunk chunk, final @Nullable ChunkSections reader,
                              final int x, final int y, final int z, final Counts counts) {
        final int flat = snapshot.flatIndex(x, y, z, originX, originY, originZ);
        if (flat < 0) return;
        if (exclusions.contains(x, y, z)) {
            counts.protectedBlocks++;
            return;
        }
        final int id = ids[flat];
        final byte[] tile = tilePalette[id] ? tiles.get(flat) : null;
        final Object state = nativePalette == null ? null : nativePalette[id];
        final Boolean nativeMatch = reader == null ? null : reader.matches(x, y, z, state, airFlags[id]);
        Block block = null;
        boolean same = Boolean.TRUE.equals(nativeMatch);
        if (nativeMatch == null && deltaSkip) {
            block = chunk.getBlock(x & 15, y, z & 15);
            same = airFlags[id] ? block.getType().isAir() : block.getBlockData().equals(palette[id]);
        }
        if (same && (tile == null || skipUnchangedTiles)) {
            counts.skips++;
            return;
        }
        if (!same && (state == null || !FastBlockWriter.nmsEnabled() || !NmsAccess.setBlock(world, x, y, z, state))) {
            if (block == null) block = chunk.getBlock(x & 15, y, z & 15);
            if (!FastBlockWriter.setBukkit(block, palette[id])) {
                throw new IllegalStateException("Could not restore block at " + x + "," + y + "," + z);
            }
        }
        if (tile != null) {
            if (block == null) block = chunk.getBlock(x & 15, y, z & 15);
            try {
                TileEntitySerializer.restore(block.getState(), tile);
            } catch (final RuntimeException error) {
                throw new IllegalStateException("Could not restore tile at " + x + "," + y + "," + z, error);
            }
        }
        counts.writes++;
    }

    private CompletableFuture<Void> evacuateChunk(final int local) {
        final Chunk chunk = world.getChunkAt(chunkX(local), chunkZ(local));
        final List<CompletableFuture<Void>> moves = new ArrayList<>();
        for (final Entity entity : chunk.getEntities()) {
            if (!(entity instanceof LivingEntity) || EntitySerializer.supports(entity)) continue;
            final Location at = entity.getLocation();
            if (!inRestoreArea(at) && !(spawn != null && entity instanceof Player && inBounds(at))) continue;
            final boolean moveToSpawn = spawn != null && entity instanceof Player;
            if (!moveToSpawn && (!safeMode || !willFill(at) && !willFill(at.clone().add(0, 1, 0)))) continue;
            if (playerEvacuated != null && entity instanceof Player player) playerEvacuated.accept(player);
            moves.add(moveEntity(entity, moveToSpawn ? spawn : safeAbove(at)));
        }
        return CompletableFuture.allOf(moves.toArray(CompletableFuture[]::new));
    }

    private CompletableFuture<Void> moveEntity(final Entity entity, final Location destination) {
        final CompletableFuture<Void> move = new CompletableFuture<>();
        final Runnable retired = () -> move.complete(null);
        ServerAccess.onEntity(plugin, entity, () -> {
            if (cancelled || isFailed()) {
                move.complete(null);
                return;
            }
            try {
                ServerAccess.teleport(entity, destination).whenComplete((success, error) -> {
                    if (error != null) move.completeExceptionally(error);
                    else if (Boolean.TRUE.equals(success)) move.complete(null);
                    else move.completeExceptionally(new IllegalStateException("Could not move entity to safety"));
                });
            } catch (final Throwable error) {
                move.completeExceptionally(error);
            }
        }, retired);
        return move;
    }

    private Location safeAbove(final Location at) {
        final Location candidate = at.clone();
        for (int y = at.getBlockY() + 1; y < world.getMaxHeight() - 1; y++) {
            candidate.setY(y);
            if (isSafeDestination(candidate)) return candidate;
        }
        throw new IllegalStateException("No safe location for an entity above " + at);
    }

    private boolean isSafeDestination(final Location at) {
        final int y = at.getBlockY();
        if (y <= world.getMinHeight() || y >= world.getMaxHeight() - 1) return false;
        final Location head = at.clone().add(0, 1, 0);
        final Location floor = at.clone().subtract(0, 1, 0);
        return !willFill(at) && !willFill(head) && clearSpace(at.getBlock()) && clearSpace(head.getBlock())
                && floor.getBlock().getType().isSolid()
                && (!inRestoreArea(floor) || willFill(floor));
    }

    private static boolean clearSpace(final Block block) {
        return block.isPassable() && !block.isLiquid() && switch (block.getType()) {
            case FIRE, SOUL_FIRE, POWDER_SNOW, NETHER_PORTAL, END_PORTAL -> false;
            default -> true;
        };
    }

    private boolean willFill(final Location at) {
        if (!inRestoreArea(at)) return false;
        final int flat = snapshot.flatIndex(at.getBlockX(), at.getBlockY(), at.getBlockZ(), originX, originY, originZ);
        return palette[ids[flat]].getMaterial().isSolid();
    }

    private CompletableFuture<Void> restoreDecorations(final int local) {
        final Chunk chunk = world.getChunkAt(chunkX(local), chunkZ(local));
        final List<Entity> existing = new ArrayList<>();
        for (final Entity entity : chunk.getEntities()) {
            if (EntitySerializer.supports(entity) && inRestoreArea(entity.getLocation())) existing.add(entity);
        }
        final List<Snapshot.EntityPayload> desired = entitiesByChunk.getOrDefault(local, List.of());
        final List<Entity> spawned = new ArrayList<>(desired.size());
        try {
            for (final Snapshot.EntityPayload payload : desired) {
                final Entity entity = EntitySerializer.restore(payload, world);
                if (entity == null) throw new IllegalStateException("Could not spawn saved " + payload.type());
                spawned.add(entity);
            }
        } catch (final Throwable error) {
            spawned.forEach(Entity::remove);
            throw error;
        }
        existing.forEach(Entity::remove);
        return CompletableFuture.completedFuture(null);
    }

    private boolean inBounds(final Location at) {
        return snapshot.flatIndex(at.getBlockX(), at.getBlockY(), at.getBlockZ(), originX, originY, originZ) >= 0;
    }

    private boolean inRestoreArea(final Location at) {
        return inBounds(at) && !exclusions.contains(at.getBlockX(), at.getBlockY(), at.getBlockZ());
    }

    private int chunkX(final int local) { return minChunkX + local % chunksX; }
    private int chunkZ(final int local) { return minChunkZ + local / chunksX; }
    private Location chunkLocation(final int x, final int z) {
        return new Location(world, (x << 4) + 8, originY, (z << 4) + 8);
    }

    private void dispatch(final List<Integer> chunks, final IntFunction<CompletableFuture<Void>> operation,
                          final Runnable completed) {
        final AtomicInteger remaining = new AtomicInteger(chunks.size());
        if (chunks.isEmpty()) {
            completed.run();
            return;
        }
        for (final int local : chunks) {
            runRegion(chunkLocation(chunkX(local), chunkZ(local)), () -> {
                final WorkerQuota quota = workerQuota;
                if (quota == null) return operation.apply(local);
                if (quota.remaining() == 0) return CompletableFuture.completedFuture(null);
                final long start = System.nanoTime();
                try {
                    return operation.apply(local);
                } finally {
                    quota.charge(System.nanoTime() - start);
                }
            }, () -> {
                if (remaining.decrementAndGet() == 0) completed.run();
            }, lookahead.get(local));
        }
    }

    private void runRegion(final Location at, final java.util.function.Supplier<CompletableFuture<Void>> operation,
                           final Runnable completed) {
        runRegion(at, operation, completed, null);
    }

    private void runRegion(final Location at, final java.util.function.Supplier<CompletableFuture<Void>> operation,
                           final Runnable completed, final @Nullable CompletableFuture<Chunk> prefetched) {
        final AtomicBoolean settled = new AtomicBoolean();
        final Consumer<Throwable> settle = error -> {
            if (!settled.compareAndSet(false, true)) return;
            if (error != null) failure.compareAndSet(null, error);
            completed.run();
        };
        final Runnable ownedWork = () -> {
            if (cancelled || isFailed()) {
                settle.accept(null);
                return;
            }
            try {
                operation.get().whenComplete((result, error) -> settle.accept(error));
            } catch (final Throwable error) {
                settle.accept(error);
            }
        };
        final Runnable schedule = () -> {
            if (ServerAccess.owns(at)) ownedWork.run();
            else scheduler.runAtLocation(at, ownedWork,
                    () -> settle.accept(new IllegalStateException("Could not schedule restore at " + at)));
        };
        try {
            if (world.isChunkLoaded(at.getBlockX() >> 4, at.getBlockZ() >> 4)) {
                schedule.run();
            } else {
                final var load = prefetched != null && !prefetched.isDone() ? prefetched : ServerAccess.load(world, at.getBlockX() >> 4, at.getBlockZ() >> 4);
                load.whenComplete((chunk, loadFailure) -> {
                    if (loadFailure != null || chunk == null) {
                        settle.accept(loadFailure != null ? loadFailure : new IllegalStateException("Could not load " + at));
                        return;
                    }
                    try {
                        if (cancelled || isFailed()) settle.accept(null);
                        else schedule.run();
                    } catch (final Throwable error) {
                        settle.accept(error);
                    }
                });
            }
        } catch (final Throwable error) {
            settle.accept(error);
        }
    }

    private void completeBatch(final Runnable onBatchDone) {
        try {
            synchronized (this) {
                workerQuota = null;
                applying = false;
            }
            if (isFailed() || cancelled) finish();
            else if (!done) reportProgress();
        } finally {
            onBatchDone.run();
        }
    }

    private record Slice(int x, int y, int z, int width, int depth, int height) {
        int count() { return width * depth * height; }
    }

    private record SliceResult(int next, int checks) {}
}
