/*
 * ArenaRegenDX - Premium Arena Regeneration Plugin
 * Copyright (C) 2024 DravoraX
 */

package com.dravorax.arenaregendx.regen;

import com.dravorax.arenaregendx.ArenaRegenDXPlugin;
import com.dravorax.arenaregendx.arena.Arena;
import com.dravorax.arenaregendx.arena.ArenaManager;
import com.dravorax.arenaregendx.arena.ExclusionIndex;
import com.dravorax.arenaregendx.config.ConfigManager;
import com.dravorax.arenaregendx.arena.ArenaStatus;
import com.dravorax.arenaregendx.scheduler.SchedulerAdapter;
import com.dravorax.arenaregendx.snapshot.Snapshot;
import com.dravorax.arenaregendx.snapshot.SnapshotManager;
import com.dravorax.arenaregendx.tps.TPSMonitor;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.bukkit.command.CommandSender;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;

/**
 * Manages the regeneration queue with adaptive TPS-based throttling.
 *
 * <h2>Queue model</h2>
 * <p>A single global repeating task (period = 1 tick) drives the queue. Each tick:</p>
 * <ol>
 *   <li>Read the adaptive block budget from {@link TPSMonitor#adaptiveBlockBudget()}.</li>
 *   <li>If a batch from the head task is in-flight, skip (wait for completion).</li>
 *   <li>Otherwise, dispatch a new batch of up to {@code budget} blocks from the head task.</li>
 *   <li>When the head task completes, pop it and start the next.</li>
 * </ol>
 *
 * <p>This guarantees the server thread is never overwhelmed: at most one batch
 * (≤ budget blocks) is in flight at any time, and the budget scales down
 * automatically as TPS drops.</p>
 *
 * <h2>Concurrency</h2>
 * <p>Only one task runs at a time (serial queue). Concurrent regeneration of
 * multiple arenas would compete for the same budget; serializing keeps TPS
 * stable. If parallelism is needed, multiple queues can be added later.</p>
 *
 * @author DravoraX
 * @since 1.0.0
 */
public final class RegenManager {

    private final ArenaRegenDXPlugin plugin;
    private final SnapshotManager snapshotManager;
    private final ArenaManager arenaManager;
    private final TPSMonitor tpsMonitor;
    private final ConfigManager configManager;
    private final SchedulerAdapter scheduler;

    // Only the running restore and one staged restore may pin decoded snapshots.
    private record Request(Arena arena, RegenMode mode, boolean safe, boolean dirty, long snapshotId,
                           @Nullable CommandSender requester, UUID token, CompletableFuture<RegenTask> future) {}
    private final ConcurrentLinkedQueue<Request> waiting = new ConcurrentLinkedQueue<>();
    private final java.util.concurrent.atomic.AtomicBoolean loading = new java.util.concurrent.atomic.AtomicBoolean();
    private final ConcurrentLinkedQueue<ActiveJob> queue = new ConcurrentLinkedQueue<>();

    /** Currently-executing job (null if idle). */
    private volatile ActiveJob current;

    /** True if a batch from {@link #current} is in-flight (awaiting completion). */
    private volatile boolean batchInFlight = false;
    private volatile boolean shuttingDown;

    /** All known active jobs (queue + current), keyed by job id, for status queries. */
    private final ConcurrentMap<UUID, ActiveJob> allJobs = new ConcurrentHashMap<>();

    /** The repeating driver task. */
    private com.dravorax.arenaregendx.scheduler.TaskHandle driver;

    /**
     * Arenas that have a restore in-flight or about to be queued.
     * Value is a generation token invalidated by {@link #cancel(String)}.
     */
    private final ConcurrentMap<String, UUID> starting = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, CompletableFuture<RegenTask>> pendingFutures = new ConcurrentHashMap<>();

    public RegenManager(@NotNull final ArenaRegenDXPlugin plugin,
                        @NotNull final SnapshotManager snapshotManager,
                        @NotNull final ArenaManager arenaManager,
                        @NotNull final TPSMonitor tpsMonitor,
                        @NotNull final ConfigManager configManager,
                        @NotNull final SchedulerAdapter scheduler) {
        this.plugin = plugin;
        this.snapshotManager = snapshotManager;
        this.arenaManager = arenaManager;
        this.tpsMonitor = tpsMonitor;
        this.configManager = configManager;
        this.scheduler = scheduler;
    }

    /**
     * Start the queue driver. Called once during plugin enable.
     */
    public void start() {
        if (driver != null) {
            return;
        }
        // Apply TPS thresholds from config.
        final var p = configManager.performance();
        tpsMonitor.configure(p.maxBlockBudget, p.tpsFull, p.tpsThrottle, p.tpsCrawl, p.maxTickMillis);
        driver = scheduler.runGlobalRepeating(this::tick, 1L, 1L);
        plugin.getSLF4JLogger().info("Restore driver started ({} blocks/tick, {}ms budget @ 20 TPS).",
                p.maxBlockBudget, p.maxTickMillis);
    }

    /**
     * Per-tick driver: dispatch the next batch if idle.
     */
    private void tick() {
        if (shuttingDown) return;
        stageNext();
        final ActiveJob active = current;
        if (active != null && !active.task.isDone()) updateFeedback(active);
        if (batchInFlight) return;
        // Pop the next job once the current job and its batch have finished.
        if (active != null && active.task.isDone()) {
            current = null;
        }
        ActiveJob next = current;
        if (next == null) {
            next = queue.poll();
            if (next == null) {
                return; // queue empty
            }
            current = next;
        }
        // Dispatch the next batch.
        batchInFlight = true;
        final int speedPercent = Math.max(10, Math.min(500, next.speedPercent));
        final double speedMul = speedPercent / 100.0;
        // Floor before multiply so slow presets actually reduce throughput.
        final int budget = Math.clamp(Math.round(tpsMonitor.adaptiveBlockBudget() * speedMul), 1, Integer.MAX_VALUE);
        final long nanoBudget = Math.max(50_000L, (long) (
                tpsMonitor.adaptiveNanosBudget() * Math.min(1.0, speedMul)));
        final ActiveJob job = next;
        if (!job.started) {
            job.started = true;
            if (!job.task.isDone()) {
                plugin.changeTracker().clear(job.arenaName);
                updateFeedback(job);
            }
        }
        try {
            job.task.applyBatch(budget, nanoBudget, () -> batchInFlight = false);
        } catch (final Throwable t) {
            plugin.getSLF4JLogger().error("Regen batch dispatch failed for job {}", job.id, t);
            batchInFlight = false;
            job.task.markFailed(t);
            if (!job.future.isDone()) {
                job.future.completeExceptionally(t);
            }
            allJobs.remove(job.id);
            starting.remove(job.arenaName.toLowerCase(java.util.Locale.ROOT), job.token);
            current = null;
        }
    }

    private void updateFeedback(final ActiveJob job) {
        try {
            job.feedback.update(job.task);
        } catch (final RuntimeException error) {
            plugin.getSLF4JLogger().debug("Could not send regeneration progress", error);
        }
    }

    /**
     * Submit a regeneration job for an arena using its latest snapshot.
     *
     * @param arenaName the arena name.
     * @param mode      the regeneration mode.
     * @param safeMode  if true, teleport entities out of voxels before placing solid blocks.
     * @return a future completed when regeneration finishes.
     */
    public @NotNull CompletableFuture<RegenTask> regen(@NotNull final String arenaName,
                                                       @NotNull final RegenMode mode,
                                                       final boolean safeMode) {
        return regen(arenaName, mode, safeMode, false);
    }

    /**
     * @param allowDirty if true, restore only tracked dirty voxels when that set
     *                   is warm. Manual / GUI regen must pass {@code false} so the
     *                   full snapshot is always written.
     */
    public @NotNull CompletableFuture<RegenTask> regen(@NotNull final String arenaName,
                                                       @NotNull final RegenMode mode,
                                                       final boolean safeMode,
                                                       final boolean allowDirty) {
        return submit(arenaName, mode, safeMode, allowDirty, 0, null);
    }

    public @NotNull CompletableFuture<RegenTask> regenSnapshot(@NotNull final String arenaName,
                                                              @NotNull final RegenMode mode,
                                                              final boolean safeMode, final long snapshotId) {
        return regenSnapshot(arenaName, mode, safeMode, snapshotId, null);
    }

    public @NotNull CompletableFuture<RegenTask> regenSnapshot(@NotNull final String arenaName,
                                                              @NotNull final RegenMode mode,
                                                              final boolean safeMode, final long snapshotId,
                                                              @Nullable final CommandSender requester) {
        return submit(arenaName, mode, safeMode, false, snapshotId, requester);
    }

    private CompletableFuture<RegenTask> submit(final String arenaName, final RegenMode mode,
                                                final boolean safeMode, final boolean allowDirty,
                                                final long requestedSnapshotId, @Nullable final CommandSender requester) {
        final CompletableFuture<RegenTask> future = new CompletableFuture<>();
        final Arena arena = arenaManager.getArena(arenaName);
        if (arena == null) {
            future.completeExceptionally(new IllegalArgumentException("Arena not found: " + arenaName));
            return future;
        }
        final String key = arena.name().toLowerCase(java.util.Locale.ROOT);
        final UUID token = UUID.randomUUID();
        final long snapshotId;
        synchronized (arena) {
            if (shuttingDown || arenaManager.getArena(arena.name()) != arena || isRegenerating(arena.name())) {
                return CompletableFuture.failedFuture(new IllegalStateException("Arena unavailable or already regenerating: " + arenaName));
            }
            snapshotId = requestedSnapshotId == 0 ? arena.latestSnapshotId() : requestedSnapshotId;
            if (snapshotId <= 0) {
                return CompletableFuture.failedFuture(new IllegalStateException("Arena has no snapshot: " + arenaName));
            }
            if (arena.status() == ArenaStatus.SAVING) {
                return CompletableFuture.failedFuture(new IllegalStateException("Arena is currently saving: " + arenaName));
            }
            final Request request = new Request(arena, mode, safeMode, allowDirty, snapshotId, requester, token, future);
            pendingFutures.put(token, future);
            starting.put(key, token);
            waiting.add(request);
            future.whenComplete((result, error) -> {
                pendingFutures.remove(token, future);
                if (future.isCancelled()) {
                    waiting.remove(request);
                    synchronized (arena) {
                        if (token.equals(starting.get(key))) cancel(arena.name());
                    }
                }
            });
            if (shuttingDown) cancel(arena.name());
        }
        stageNext();
        return future;
    }

    private void stageNext() {
        if (shuttingDown || waiting.isEmpty() || !loading.compareAndSet(false, true)) return;
        final Request request = queue.isEmpty() ? waiting.poll() : null;
        if (request == null) loading.set(false);
        else prepare(request);
    }

    private void prepare(final Request request) {
        final Arena arena = request.arena();
        final String key = arena.name().toLowerCase(java.util.Locale.ROOT);
        final UUID token = request.token();
        if (!token.equals(starting.get(key))) {
            loading.set(false);
            return;
        }
        final CompletableFuture<Void> staged = new CompletableFuture<>();
        staged.whenComplete((unused, error) -> {
            if (error != null) {
                starting.remove(key, token);
                request.future().completeExceptionally(error);
            }
            loading.set(false);
        });
        try {
            final var world = org.bukkit.Bukkit.getWorld(arena.worldName());
            if (world == null) throw new IllegalStateException("World not loaded: " + arena.worldName());
            final ExclusionIndex exclusions = arena.exclusionIndex();
            snapshotManager.loadForRestore(arena, world, request.snapshotId(), exclusions).whenComplete((snapshot, error) -> {
                if (error != null) {
                    staged.completeExceptionally(error);
                    return;
                }
                try {
                    if (!token.equals(starting.get(key))) {
                        staged.complete(null);
                        return;
                    }
                    final var origin = new org.bukkit.Location(world, arena.originX(), arena.originY(), arena.originZ());
                    scheduler.runAtLocation(origin, () -> {
                        try {
                            enqueueLoaded(arena, world, snapshot, request.mode(), request.safe(), request.dirty(),
                                    exclusions, key, token, request.future(), request.requester());
                            staged.complete(null);
                        } catch (final Throwable failure) {
                            staged.completeExceptionally(failure);
                        }
                    }, () -> staged.completeExceptionally(new IllegalStateException("Could not schedule restore")));
                } catch (final Throwable failure) {
                    staged.completeExceptionally(failure);
                }
            });
        } catch (final Throwable failure) {
            staged.completeExceptionally(failure);
        }
    }

    private void enqueueLoaded(@NotNull final Arena arena,
                               @NotNull final org.bukkit.World world,
                               @NotNull final Snapshot snapshot,
                               @NotNull final RegenMode mode,
                               final boolean safeMode,
                               final boolean allowDirty,
                               @NotNull final ExclusionIndex exclusions,
                               @NotNull final String key,
                               @NotNull final UUID token,
                               @NotNull final CompletableFuture<RegenTask> future,
                               @Nullable final CommandSender requester) {
        synchronized (arena) {
            if (shuttingDown || !token.equals(starting.get(key)) || arenaManager.getArena(arena.name()) != arena) {
                starting.remove(key, token);
                future.completeExceptionally(new java.util.concurrent.CancellationException("Regen cancelled"));
                return;
            }
            try {
                final long regenStart = System.currentTimeMillis();
                final var perf = configManager.performance();
                plugin.changeTracker().setEnabled(perf.dirtyTracking);
                plugin.changeTracker().setFullThreshold(perf.dirtyFullThreshold);
                final java.util.List<Long> dirty = (allowDirty && perf.dirtyTracking)
                        ? plugin.changeTracker().snapshotForRestore(arena)
                        : null;
                final int parallel = com.dravorax.arenaregendx.scheduler.SchedulerProvider.isFolia()
                        ? perf.parallelChunks : 1;
                final RegenFeedback feedback = new RegenFeedback(plugin, arena, perf.actionBarProgress, requester);
                arena.setStatus(ArenaStatus.REGENERATING);
                playArenaSound(arena, configManager.sounds().regenStart);
                final int speedPercent = RegenSpeed.resolve(
                        arena.regenSpeedPercent(), perf.regenSpeedPercent);
                final RegenTask task = new RegenTask(plugin, scheduler, snapshot, world,
                        arena.originX(), arena.originY(), arena.originZ(),
                        mode, safeMode, exclusions,
                        perf.deltaSkip, dirty, parallel,
                        t -> completeJob(arena, key, token, feedback, regenStart, t), null);
                task.onPlayerEvacuated(feedback::include);
                task.setSkipUnchangedTiles(perf.skipUnchangedTiles);
                if (arena.hasSpawn()) {
                    task.setSpawn(new org.bukkit.Location(world, arena.spawnX(), arena.spawnY(), arena.spawnZ(),
                            arena.spawnYaw(), arena.spawnPitch()));
                }
                final ActiveJob job = new ActiveJob(UUID.randomUUID(), arena.name(), task, future, feedback, token, speedPercent);
                allJobs.put(job.id, job);
                queue.add(job);
                plugin.getSLF4JLogger().info("Queued regen '{}' mode={} speed={}%", arena.name(), mode, speedPercent);
            } catch (final Throwable t) {
                starting.remove(key, token);
                arena.setStatus(ArenaStatus.ERROR);
                future.completeExceptionally(t);
            }
        }
    }

    private void completeJob(@NotNull final Arena arena,
                             @NotNull final String key,
                             @NotNull final UUID token,
                             final RegenFeedback feedback,
                             final long regenStart,
                             @NotNull final RegenTask t) {
        final ActiveJob job = findByTask(t);
        final boolean success;
        synchronized (arena) {
            final boolean ownsArena = starting.remove(key, token) && arenaManager.getArena(arena.name()) == arena;
            success = ownsArena && !t.isCancelled() && !t.isFailed();
            if (ownsArena) {
                if (success) arena.markRegenerated();
                else arena.setStatus(t.isCancelled() ? ArenaStatus.READY
                        : ArenaStatus.ERROR);
                if (plugin.isEnabled()) {
                    try {
                        arenaManager.saveArena(arena);
                    } catch (final RuntimeException error) {
                        plugin.getSLF4JLogger().warn("Could not schedule arena metadata save", error);
                    }
                }
            }
            if (job != null) allJobs.remove(job.id);
        }
        try {
            feedback.finish(success);
            if (success && plugin.isEnabled()) {
                playArenaSound(arena, configManager.sounds().regenComplete);
                final long duration = System.currentTimeMillis() - regenStart;
                final int applied = t.blocksApplied();
                scheduler.runGlobal(() -> org.bukkit.Bukkit.getPluginManager().callEvent(
                        new com.dravorax.arenaregendx.api.events.ArenaRegenCompleteEvent(arena, applied, duration)));
            }
        } catch (final RuntimeException error) {
            plugin.getSLF4JLogger().warn("Could not publish regeneration status for {}", arena.name(), error);
        } finally {
            if (job != null) {
                if (t.isFailed()) {
                    plugin.getSLF4JLogger().warn("Regen failed for {}", arena.name(), t.failure());
                    job.future.completeExceptionally(java.util.Objects.requireNonNull(t.failure()));
                } else if (success) {
                    job.future.complete(t);
                } else {
                    job.future.completeExceptionally(new java.util.concurrent.CancellationException("Regen cancelled"));
                }
            }
        }
    }

    private void playArenaSound(@NotNull final Arena arena, @NotNull final String soundName) {
        final var sounds = configManager.sounds();
        if (!sounds.enabled) return;
        final org.bukkit.Sound sound = com.dravorax.arenaregendx.util.RegistryUtil.soundFromString(soundName);
        if (sound == null) return;
        arenaManager.forEachPlayerInArena(arena, player -> {
            try {
                player.playSound(player.getLocation(), sound, sounds.volume, sounds.pitch);
            } catch (final Throwable t) {
                plugin.getSLF4JLogger().debug("playSound failed for {}", player.getName(), t);
            }
        });
    }

    private @Nullable ActiveJob findByTask(@NotNull final RegenTask task) {
        for (final ActiveJob j : allJobs.values()) {
            if (j.task == task) return j;
        }
        return null;
    }

    /**
     * @return the number of jobs waiting in the queue (excluding the running one).
     */
    public int queueSize() {
        return Math.max(0, activeCount() - (isRegenerating() ? 1 : 0));
    }

    /**
     * @return the number of active jobs (queue + running).
     */
    public int activeCount() {
        return starting.size();
    }

    /**
     * Cancel a running or queued job for an arena.
     */
    public boolean cancel(@NotNull final String arenaName) {
        final Arena arena = arenaManager.getArena(arenaName);
        if (arena == null) return false;
        synchronized (arena) {
            final String key = arena.name().toLowerCase(java.util.Locale.ROOT);
            boolean found = false;
            for (final ActiveJob job : List.copyOf(allJobs.values())) {
                if (!job.arenaName.equalsIgnoreCase(key)) continue;
                if (job.task.isDone()) return found;
                queue.remove(job);
                job.task.cancel();
                found = true;
            }
            if (found) return true;
            final UUID pending = starting.remove(key);
            if (pending != null) {
                final CompletableFuture<RegenTask> future = pendingFutures.get(pending);
                if (future != null) future.completeExceptionally(new java.util.concurrent.CancellationException("Regen cancelled"));
                found = true;
            }
            return found;
        }
    }

    /**
     * @return true if a regeneration is currently running.
     */
    public boolean isRegenerating() {
        final ActiveJob active = current;
        return active != null && !active.task.isDone();
    }

    public boolean isRegenerating(@NotNull final String arenaName) {
        // A cancellation keeps its reservation until the in-flight region work settles.
        return starting.containsKey(arenaName.toLowerCase(java.util.Locale.ROOT));
    }

    /**
     * Cancel all queued jobs and abort the running one (best-effort).
     */
    public void cancelAll() {
        final var names = new java.util.HashSet<>(starting.keySet());
        for (final ActiveJob job : allJobs.values()) names.add(job.arenaName);
        for (final String name : names) cancel(name);
    }

    /**
     * Shutdown: stop the driver and abort in-flight work cleanly.
     */
    public void shutdown() {
        shuttingDown = true;
        if (driver != null) {
            driver.cancel();
            driver = null;
        }
        cancelAll();
        for (final ActiveJob job : allJobs.values()) {
            job.future.completeExceptionally(new java.util.concurrent.CancellationException("Plugin disabled"));
        }
        allJobs.clear();
        starting.clear();
        pendingFutures.clear();
        waiting.clear();
        queue.clear();
        current = null;
        plugin.getSLF4JLogger().info("Regeneration queue shut down.");
    }

    /**
     * Active job record.
     */
    private static final class ActiveJob {
        final UUID id;
        final String arenaName;
        final RegenTask task;
        final CompletableFuture<RegenTask> future;
        final RegenFeedback feedback;
        final UUID token;
        final int speedPercent;
        boolean started;

        ActiveJob(final UUID id, final String arenaName, final RegenTask task,
                  final CompletableFuture<RegenTask> future,
                  final RegenFeedback feedback,
                  final UUID token,
                  final int speedPercent) {
            this.id = id;
            this.arenaName = arenaName;
            this.task = task;
            this.future = future;
            this.feedback = feedback;
            this.token = token;
            this.speedPercent = speedPercent;
        }
    }
}
