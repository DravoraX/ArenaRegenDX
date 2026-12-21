/*
 * ArenaRegenDX - Premium Arena Regeneration Plugin
 * Copyright (C) 2024 DravoraX
 */

package com.dravorax.arenaregendx.regen;

import com.dravorax.arenaregendx.ArenaRegenDXPlugin;
import com.dravorax.arenaregendx.arena.Arena;
import com.dravorax.arenaregendx.arena.ArenaManager;
import com.dravorax.arenaregendx.scheduler.SchedulerAdapter;
import com.dravorax.arenaregendx.util.ColorUtil;
import net.kyori.adventure.text.Component;
import org.jetbrains.annotations.NotNull;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;

/**
 * Manages per-arena auto-reset countdown timers.
 *
 * <p>Each arena with {@code autoResetInterval > 0} gets a countdown. At key
 * thresholds (10 min, 5 min, 1 min, 30 sec, 5-1 sec) a broadcast message is
 * sent to all players in the arena. At zero, regeneration is triggered.</p>
 *
 * <p>The countdown is driven by a single 1-second repeating task. Each tick
 * decrements the remaining time for every arena that has an active timer.</p>
 *
 * @author DravoraX
 * @since 1.0.0
 */
public final class AutoResetManager {

    private final ArenaRegenDXPlugin plugin;
    private final ArenaManager arenaManager;
    private final RegenManager regenManager;
    private final SchedulerAdapter scheduler;

    private final ConcurrentMap<String, Countdown> countdowns = new ConcurrentHashMap<>();

    private record Countdown(Arena arena, long deadline, long announced, boolean resetting) {
        long secondsRemaining() {
            if (resetting) return 0;
            final long nanos = Math.max(0, deadline - System.nanoTime());
            return TimeUnit.NANOSECONDS.toSeconds(nanos + 999_999_999L);
        }
    }

    /** The repeating driver task. */
    private com.dravorax.arenaregendx.scheduler.TaskHandle driver;

    /** Broadcast thresholds (in seconds), descending. */
    private static final long[] BROADCAST_THRESHOLDS = {
            600,  // 10 min
            300,  // 5 min
            60,   // 1 min
            30,   // 30 sec
            5, 4, 3, 2, 1
    };

    public AutoResetManager(@NotNull final ArenaRegenDXPlugin plugin,
                            @NotNull final ArenaManager arenaManager,
                            @NotNull final RegenManager regenManager,
                            @NotNull final SchedulerAdapter scheduler) {
        this.plugin = plugin;
        this.arenaManager = arenaManager;
        this.regenManager = regenManager;
        this.scheduler = scheduler;
    }

    /**
     * Start the countdown driver (1-second repeating task on the global region).
     */
    public void start() {
        if (driver != null) return;
        // Global region — broadcasts touch players and must not run on async.
        driver = scheduler.runGlobalRepeating(this::tick, 20L, 20L);
        plugin.getSLF4JLogger().info("Auto-reset timer driver started.");
    }

    /**
     * Per-second tick: decrement all countdowns, broadcast at thresholds, trigger regen at zero.
     */
    private void tick() {
        if (countdowns.isEmpty()) return;
        for (final var entry : countdowns.entrySet()) {
            final String arenaName = entry.getKey();
            final Countdown timer = entry.getValue();
            if (timer.resetting()) continue;
            final long remaining = timer.secondsRemaining();
            if (remaining == timer.announced() && remaining > 0) continue;
            final Countdown updated = new Countdown(timer.arena(), timer.deadline(), remaining, remaining == 0);
            if (!countdowns.replace(arenaName, timer, updated)) continue;
            if (remaining == 0) {
                triggerAutoRegen(updated);
                continue;
            }
            for (final long threshold : BROADCAST_THRESHOLDS) {
                if (remaining <= threshold && timer.announced() > threshold) {
                    broadcastCountdown(arenaName, remaining);
                    break;
                }
            }
        }
    }

    /**
     * Start or restart the countdown for an arena.
     *
     * @param arena the arena.
     */
    public void startCountdown(@NotNull final Arena arena) {
        if (arena.autoResetInterval() > 0 && arena.latestSnapshotId() > 0
                && arenaManager.getArena(arena.name()) == arena) {
            countdowns.put(arena.name(), newCountdown(arena));
            plugin.getSLF4JLogger().info("Auto-reset timer started for '{}' ({} sec).",
                    arena.name(), arena.autoResetInterval());
        }
    }

    private static Countdown newCountdown(final Arena arena) {
        final long seconds = arena.autoResetInterval();
        return new Countdown(arena, System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds), seconds + 1, false);
    }

    /**
     * Stop the countdown for an arena.
     *
     * @param arenaName the arena name.
     */
    public void stopCountdown(@NotNull final String arenaName) {
        countdowns.remove(arenaName);
    }

    /**
     * Get remaining seconds until auto-reset.
     *
     * @param arenaName the arena name.
     * @return remaining seconds, or -1 if no active countdown.
     */
    public long getRemaining(@NotNull final String arenaName) {
        final Countdown timer = countdowns.get(arenaName);
        return timer == null ? -1L : timer.secondsRemaining();
    }

    /**
     * Broadcast a countdown message to all players in the arena.
     */
    private void broadcastCountdown(@NotNull final String arenaName, final long seconds) {
        final Arena arena = arenaManager.getArena(arenaName);
        if (arena == null) return;
        final String timeStr = formatTime(seconds);
        if (plugin.configManager().performance().actionBarProgress) {
            final Component msg = ColorUtil.mini("<gold>" + arenaName + " <dark_gray> · <white>Reset in " + timeStr);
            arenaManager.forEachPlayerInArena(arena, player -> player.sendActionBar(msg));
        }
        plugin.getSLF4JLogger().info("[AutoReset] {} will reset in {}.", arenaName, timeStr);
    }

    /**
     * Trigger auto-regeneration and reset the countdown.
     */
    private void triggerAutoRegen(@NotNull final Countdown timer) {
        final Arena arena = timer.arena();
        final String arenaName = arena.name();
        if (arenaManager.getArena(arenaName) != arena || arena.latestSnapshotId() <= 0
                || arena.autoResetInterval() <= 0) {
            countdowns.remove(arenaName, timer);
            return;
        }
        plugin.getSLF4JLogger().info("[AutoReset] Triggering regeneration for '{}'.", arenaName);
        // Trigger regen (will teleport players to spawn first).
        final RegenMode mode = arena.asyncRegen()
                ? RegenMode.LAYER_BY_LAYER
                : RegenMode.INSTANT;
        regenManager.regen(arenaName, mode, true)
                .whenComplete((task, err) -> {
                    if (err != null) {
                        plugin.getSLF4JLogger().warn("[AutoReset] Regen failed for '{}': {}",
                                arenaName, err.getMessage());
                    }
                    if (arena.autoResetInterval() > 0 && arenaManager.getArena(arenaName) == arena) {
                        countdowns.replace(arenaName, timer, newCountdown(arena));
                    }
                });
    }

    /**
     * Format seconds as a human-readable time string.
     */
    private @NotNull String formatTime(final long seconds) {
        if (seconds >= 60) {
            final long mins = seconds / 60;
            final long secs = seconds % 60;
            if (secs == 0) {
                return mins + " minute" + (mins > 1 ? "s" : "");
            }
            return mins + "m " + secs + "s";
        }
        return seconds + " second" + (seconds > 1 ? "s" : "");
    }

    /**
     * Shutdown: cancel the driver.
     */
    public void shutdown() {
        if (driver != null) {
            driver.cancel();
            driver = null;
        }
        countdowns.clear();
    }

    /**
     * Initialize countdowns for all arenas that have auto-reset enabled.
     * Called after arenas are loaded from disk.
     */
    public void initializeAll() {
        for (final Arena arena : arenaManager.all()) {
            if (arena.autoResetInterval() > 0 && arena.latestSnapshotId() > 0) {
                startCountdown(arena);
            }
        }
    }
}
