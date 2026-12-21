package com.dravorax.arenaregendx.regen;

import com.dravorax.arenaregendx.ArenaRegenDXPlugin;
import com.dravorax.arenaregendx.arena.Arena;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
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
        final Component status = Component.text(arena.name(), NamedTextColor.GOLD)
                .append(Component.text("  ·  ", NamedTextColor.DARK_GRAY))
                .append(Component.text(task.progressLabel(), NamedTextColor.WHITE));
        for (final Player player : plugin.getServer().getOnlinePlayers()) {
            player.getScheduler().run(plugin, ignored -> {
                if (finished) return;
                final var at = player.getLocation();
                final boolean inside = arena.worldName().equals(player.getWorld().getName())
                        && arena.contains(at.getBlockX(), at.getBlockY(), at.getBlockZ());
                if (inside) include(player);
                if (inside || player.equals(requester)) player.sendActionBar(status);
            }, null);
        }
    }

    void finish(final boolean success) {
        finished = true;
        if (!success || !plugin.isEnabled()) return;
        final Component message = Component.text(arena.name(), NamedTextColor.GOLD)
                .append(Component.text(" is ready.", NamedTextColor.GREEN));
        plugin.scheduler().runGlobal(() -> {
            if (requester != null && !(requester instanceof Player)) requester.sendMessage(message);
            for (final Player player : plugin.getServer().getOnlinePlayers()) {
                player.getScheduler().run(plugin, ignored -> {
                    final var at = player.getLocation();
                    final boolean inside = arena.worldName().equals(player.getWorld().getName())
                            && arena.contains(at.getBlockX(), at.getBlockY(), at.getBlockZ());
                    if (inside || affected.contains(player.getUniqueId()) || player.equals(requester)) {
                        player.sendMessage(message);
                    }
                }, null);
            }
        });
    }
}
