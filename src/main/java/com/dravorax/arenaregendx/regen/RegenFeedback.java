package com.dravorax.arenaregendx.regen;

import com.dravorax.arenaregendx.ArenaRegenDXPlugin;
import com.dravorax.arenaregendx.arena.Arena;
import com.dravorax.arenaregendx.util.ColorUtil;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** Sends transient progress and one completion message per recipient of a restore. */
final class RegenFeedback {
    private static final long PROGRESS_INTERVAL = TimeUnit.MILLISECONDS.toNanos(400);

    private final ArenaRegenDXPlugin plugin;
    private final Arena arena;
    private final boolean actionBarEnabled;
    private final @Nullable CommandSender requester;
    private final Set<UUID> affected = ConcurrentHashMap.newKeySet();
    private volatile boolean finished;
    private long lastUpdate;
    private boolean sentUpdate;

    RegenFeedback(final ArenaRegenDXPlugin plugin, final Arena arena, final boolean actionBarEnabled,
                  @Nullable final CommandSender requester) {
        this.plugin = plugin;
        this.arena = arena;
        this.actionBarEnabled = actionBarEnabled;
        this.requester = requester;
    }

    void include(final Player player) {
        affected.add(player.getUniqueId());
    }

    void update(final RegenTask task) {
        if (finished || !actionBarEnabled || task.isDone()) return;
        final long now = System.nanoTime();
        if (sentUpdate && now - lastUpdate < PROGRESS_INTERVAL) return;
        sentUpdate = true;
        lastUpdate = now;
        final int percent = Math.round(100 * task.progress());
        final int filled = percent / 10;
        final String status = ColorUtil.mini("<iris>" + arena.name() + "  <dim>·  <white>"
                + ColorUtil.smallCaps(task.progressLabel()) + "  <ice>" + "┃".repeat(filled)
                + "<dim>" + "┃".repeat(10 - filled) + "  <white>" + percent + "%");
        for (final Player player : plugin.getServer().getOnlinePlayers()) {
            plugin.scheduler().runAtEntity(player, () -> {
                if (finished) return;
                final var at = player.getLocation();
                final boolean inside = arena.worldName().equals(player.getWorld().getName())
                        && arena.contains(at.getBlockX(), at.getBlockY(), at.getBlockZ());
                if (inside) include(player);
                if (inside || player.equals(requester)) ColorUtil.actionBar(player, status);
            });
        }
    }

    void finish(final boolean success, final RegenTask task, final long millis) {
        finished = true;
        if (!success || !plugin.isEnabled()) return;
        final String message = ColorUtil.mini("<mint>✓ " + ColorUtil.smallCaps("ready") + "  <dim>·  <iris>" + arena.name());
        final String details = message + ColorUtil.mini("  <dim>·  <muted>" + task.blocksApplied() + " applied, "
                + task.blocksSkipped() + " skipped, " + task.blocksExcluded() + " excluded  <dim>·  <ice>" + millis + " ms");
        plugin.scheduler().runGlobal(() -> {
            if (requester != null && !(requester instanceof Player)) requester.sendMessage(details);
            for (final Player player : plugin.getServer().getOnlinePlayers()) {
                plugin.scheduler().runAtEntity(player, () -> {
                    final var at = player.getLocation();
                    final boolean inside = arena.worldName().equals(player.getWorld().getName())
                            && arena.contains(at.getBlockX(), at.getBlockY(), at.getBlockZ());
                    if (inside || affected.contains(player.getUniqueId()) || player.equals(requester)) {
                        player.sendMessage(player.equals(requester) ? details : message);
                    }
                });
            }
        });
    }
}
