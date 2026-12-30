/*
 * ArenaRegenDX - Premium Arena Regeneration Plugin
 * Copyright (C) 2024 DravoraX
 */

package com.dravorax.arenaregendx.scheduler;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.TimeUnit;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Folia implementation of {@link SchedulerAdapter}.
 *
 * <p>Folia replaces Bukkit's single main thread with multiple region threads.
 * Consequently {@code BukkitScheduler} is unavailable, and we must route work
 * through Folia's four distinct schedulers:</p>
 * <ul>
 *   <li>{@code RegionScheduler} (via {@code Bukkit.getRegionScheduler()}) for
 *       block-state mutations at a location/chunk.</li>
 *   <li>{@code EntityScheduler} (via {@code Entity#getScheduler()}) for
 *       entity-related work.</li>
 *   <li>{@code AsyncScheduler} (via {@code Bukkit.getAsyncScheduler()}) for
 *       off-thread IO/compression.</li>
 *   <li>{@code GlobalRegionScheduler} (via {@code Bukkit.getGlobalRegionScheduler()})
 *       for global non-location-bound work.</li>
 * </ul>
 *
 * Use the public scheduler interfaces. Folia returns package-private task
 * implementations, so reflective calls on their concrete classes can fail.
 */
public final class FoliaSchedulerAdapter implements SchedulerAdapter {
    private final Plugin plugin;
    private final Set<ScheduledTask> owned = new CopyOnWriteArraySet<>();

    public FoliaSchedulerAdapter(@NotNull final Plugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public @NotNull TaskHandle runAsync(@NotNull final Runnable task) {
        return track(Bukkit.getAsyncScheduler().runNow(plugin, safe(task)));
    }

    @Override
    public @NotNull TaskHandle runAsyncDelayed(@NotNull final Runnable task, final long delayTicks) {
        return track(Bukkit.getAsyncScheduler().runDelayed(plugin, safe(task),
                SchedulerAdapter.ticksToMillis(Math.max(1, delayTicks)), TimeUnit.MILLISECONDS));
    }

    @Override
    public @NotNull TaskHandle runAsyncRepeating(@NotNull final Runnable task, final long delayTicks, final long periodTicks) {
        return track(Bukkit.getAsyncScheduler().runAtFixedRate(plugin, safe(task),
                SchedulerAdapter.ticksToMillis(Math.max(1, delayTicks)),
                SchedulerAdapter.ticksToMillis(Math.max(1, periodTicks)), TimeUnit.MILLISECONDS));
    }

    @Override
    public @NotNull TaskHandle runAtLocation(@NotNull final Location location, @NotNull final Runnable task) {
        return runAtLocation(location, task, null);
    }

    @Override
    public @NotNull TaskHandle runAtLocation(@NotNull final Location location, @NotNull final Runnable task,
                                             @Nullable final Runnable onScheduleFailure) {
        try {
            return track(Bukkit.getRegionScheduler().run(plugin, location, safe(task)));
        } catch (final RuntimeException rejected) {
            if (!plugin.isEnabled()) throw rejected;
            return runGlobalDelayed(() -> {
                try {
                    Bukkit.getRegionScheduler().run(plugin, location, safe(task));
                } catch (final RuntimeException retryFailed) {
                    if (onScheduleFailure != null) onScheduleFailure.run();
                    else throw retryFailed;
                }
            }, 1L);
        }
    }

    @Override
    public @NotNull TaskHandle runAtEntity(@NotNull final Entity entity, @NotNull final Runnable task) {
        return track(entity.getScheduler().run(plugin, safe(task), null));
    }

    @Override
    public @NotNull TaskHandle runGlobal(@NotNull final Runnable task) {
        return track(Bukkit.getGlobalRegionScheduler().run(plugin, safe(task)));
    }

    @Override
    public @NotNull TaskHandle runGlobalDelayed(@NotNull final Runnable task, final long delayTicks) {
        return track(Bukkit.getGlobalRegionScheduler().runDelayed(plugin, safe(task), Math.max(1, delayTicks)));
    }

    @Override
    public @NotNull TaskHandle runGlobalRepeating(@NotNull final Runnable task, final long delayTicks, final long periodTicks) {
        return track(Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, safe(task),
                Math.max(1, delayTicks), Math.max(1, periodTicks)));
    }

    @Override
    public boolean isChunkLoaded(@NotNull final World world, final int x, final int z) {
        return world.isChunkLoaded(x >> 4, z >> 4);
    }

    @Override
    public void ensureChunkLoaded(@NotNull final World world, final int chunkX, final int chunkZ,
                                  @NotNull final Runnable callback) {
        final Location location = new Location(world, (chunkX << 4) + 8, 64, (chunkZ << 4) + 8);
        world.getChunkAtAsync(chunkX, chunkZ, true).whenComplete((chunk, error) -> {
            if (error != null) com.dravorax.arenaregendx.ArenaRegenDXPlugin.LOG.warn("Chunk load failed at {}", location, error);
            runAtLocation(location, callback);
        });
    }

    @Override
    public void cancelOwnedTasks() {
        for (final ScheduledTask task : owned) task.cancel();
        owned.clear();
    }

    @Override
    public @NotNull String implementationName() {
        return "Folia";
    }

    private TaskHandle track(@Nullable final ScheduledTask task) {
        if (task != null && task.isRepeatingTask()) owned.add(task);
        return new TaskHandle() {
            @Override public void cancel() {
                if (task == null) return;
                task.cancel();
                owned.remove(task);
            }
            @Override public @Nullable Object raw() { return task; }
        };
    }

    private Consumer<ScheduledTask> safe(final Runnable work) {
        return ignored -> {
            try {
                work.run();
            } catch (final Throwable error) {
                com.dravorax.arenaregendx.ArenaRegenDXPlugin.LOG.error("Unhandled exception in scheduled task", error);
            }
        };
    }
}
