/*
 * ArenaRegenDX - Premium Arena Regeneration Plugin
 * Copyright (C) 2024 DravoraX
 */

package com.dravorax.arenaregendx.listeners;

import com.dravorax.arenaregendx.ArenaRegenDXPlugin;
import com.dravorax.arenaregendx.arena.Arena;
import com.dravorax.arenaregendx.arena.ArenaManager;
import com.dravorax.arenaregendx.config.Settings;
import com.dravorax.arenaregendx.regen.RegenManager;
import com.dravorax.arenaregendx.regen.RegenMode;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Triggers auto-regeneration when configured world events damage an arena.
 * Switches live in {@code config.yml} under {@code auto-regen}.
 */
public final class BlockInteractListener implements Listener {

    private final ArenaRegenDXPlugin plugin;
    private final ArenaManager arenaManager;
    private final RegenManager regenManager;
    private final Map<String, Long> lastTrigger = new ConcurrentHashMap<>();

    public BlockInteractListener(@NotNull final ArenaRegenDXPlugin plugin,
                                 @NotNull final ArenaManager arenaManager,
                                 @NotNull final RegenManager regenManager) {
        this.plugin = plugin;
        this.arenaManager = arenaManager;
        this.regenManager = regenManager;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityExplode(@NotNull final EntityExplodeEvent event) {
        if (!plugin.configManager().general().autoRegenOnExplosion) {
            return;
        }
        handleDamage(event.blockList(), null);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockExplode(@NotNull final BlockExplodeEvent event) {
        if (!plugin.configManager().general().autoRegenOnExplosion) {
            return;
        }
        handleDamage(event.blockList(), event.getBlock().getLocation());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBurn(@NotNull final BlockBurnEvent event) {
        if (!plugin.configManager().general().autoRegenOnFire) {
            return;
        }
        handleDamage(List.of(event.getBlock()), event.getBlock().getLocation());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonExtend(@NotNull final BlockPistonExtendEvent event) {
        if (!plugin.configManager().general().autoRegenOnPiston) {
            return;
        }
        handlePiston(event.getBlock(), event.getBlocks(), event.getDirection(), false);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonRetract(@NotNull final BlockPistonRetractEvent event) {
        if (!plugin.configManager().general().autoRegenOnPiston) {
            return;
        }
        handlePiston(event.getBlock(), event.getBlocks(), event.getDirection(), true);
    }

    private void handlePiston(final Block piston, final List<Block> moved,
                              final org.bukkit.block.BlockFace facing, final boolean retract) {
        final Set<Arena> affected = new HashSet<>();
        collect(affected, piston.getLocation());
        collect(affected, piston.getRelative(facing).getLocation());
        final var direction = retract ? facing.getOppositeFace() : facing;
        for (final Block block : moved) {
            collect(affected, block.getLocation());
            collect(affected, block.getRelative(direction).getLocation());
        }
        affected.forEach(this::triggerAutoRegen);
    }

    private void handleDamage(@NotNull final List<Block> blocks, @Nullable final Location damagedSource) {
        final Set<Arena> affected = new HashSet<>();
        for (final Block block : blocks) collect(affected, block.getLocation());
        if (damagedSource != null) collect(affected, damagedSource);
        affected.forEach(this::triggerAutoRegen);
    }

    private void collect(final Set<Arena> affected, final Location loc) {
        if (loc.getWorld() == null) return;
        final int x = loc.getBlockX(), y = loc.getBlockY(), z = loc.getBlockZ();
        for (final Arena arena : arenaManager.findContainingAll(loc.getWorld().getName(), x, y, z)) {
            if (!arena.isExcluded(x, y, z)) affected.add(arena);
        }
    }

    private void triggerAutoRegen(@NotNull final Arena arena) {
        if (!plugin.configManager().performance().autoMatchRegen || arena.latestSnapshotId() <= 0
                || regenManager.isRegenerating(arena.name())) {
            return;
        }
        final long now = System.currentTimeMillis();
        final int cooldownSec = Math.max(0, plugin.configManager().performance().regenCountdownSeconds);
        final var triggered = new java.util.concurrent.atomic.AtomicBoolean();
        lastTrigger.compute(arena.name(), (name, last) -> {
            if (last != null && now - last < cooldownSec * 1000L) return last;
            triggered.set(true);
            return now;
        });
        if (!triggered.get()) return;
        plugin.getSLF4JLogger().info("Auto-regenerating arena '{}' after arena damage.", arena.name());
        final RegenMode mode = arena.asyncRegen() ? RegenMode.LAYER_BY_LAYER : RegenMode.INSTANT;
        final Settings.GeneralSettings general = plugin.configManager().general();
        regenManager.regen(arena.name(), mode, general.safeModeDefault, false)
                .whenComplete((task, err) -> {
                    if (err != null) {
                        plugin.getSLF4JLogger().warn("Auto-regen failed for '{}'", arena.name(), err);
                    }
                });
    }

    /** Drop cooldown state when an arena is deleted/renamed. */
    public void clearTrigger(@NotNull final String arenaName) {
        lastTrigger.remove(arenaName);
    }
}
