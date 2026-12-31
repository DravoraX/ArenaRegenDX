/*
 * ArenaRegenDX - High-performance arena regeneration
 * Copyright (C) 2026 DravoraX. All rights reserved.
 * Licensed exclusively to DravoraX.
 */

package com.dravorax.arenaregendx.commands;

import com.dravorax.arenaregendx.ArenaRegenDXPlugin;
import com.dravorax.arenaregendx.arena.Arena;
import com.dravorax.arenaregendx.arena.ArenaManager;
import com.dravorax.arenaregendx.arena.ArenaSelectionManager;
import com.dravorax.arenaregendx.arena.ArenaStatus;
import com.dravorax.arenaregendx.arena.ExclusionZone;
import com.dravorax.arenaregendx.arena.Selection;
import com.dravorax.arenaregendx.config.ConfigManager;
import com.dravorax.arenaregendx.gui.GuiManager;
import com.dravorax.arenaregendx.listeners.SelectionWandListener;
import com.dravorax.arenaregendx.regen.AutoResetManager;
import com.dravorax.arenaregendx.regen.RegenManager;
import com.dravorax.arenaregendx.regen.RegenMode;
import com.dravorax.arenaregendx.regen.RegenSpeed;
import com.dravorax.arenaregendx.snapshot.SnapshotManager;
import com.dravorax.arenaregendx.util.ColorUtil;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Root command {@code /ardx}.
 *
 * @author DravoraX
 */
public final class ArdxCommand implements TabExecutor {

    private final ArenaRegenDXPlugin plugin;
    private final ArenaManager arenaManager;
    private final SnapshotManager snapshotManager;
    private final RegenManager regenManager;
    private final AutoResetManager autoResetManager;
    private final ArenaSelectionManager selectionManager;
    private final GuiManager guiManager;
    private final ConfigManager configManager;
    /** sender uuid/name → arena pending confirm-delete (expires in 20s). */
    private final Map<String, PendingDelete> pendingDeletes = new ConcurrentHashMap<>();

    private record PendingDelete(@NotNull Arena arena, long expiresAt) {}

    public ArdxCommand(@NotNull final ArenaRegenDXPlugin plugin,
                       @NotNull final ArenaManager arenaManager,
                       @NotNull final SnapshotManager snapshotManager,
                       @NotNull final RegenManager regenManager,
                       @NotNull final AutoResetManager autoResetManager,
                       @NotNull final ArenaSelectionManager selectionManager,
                       @NotNull final GuiManager guiManager,
                       @NotNull final ConfigManager configManager) {
        this.plugin = plugin;
        this.arenaManager = arenaManager;
        this.snapshotManager = snapshotManager;
        this.regenManager = regenManager;
        this.autoResetManager = autoResetManager;
        this.selectionManager = selectionManager;
        this.guiManager = guiManager;
        this.configManager = configManager;
    }

    @Override
    public boolean onCommand(@NotNull final CommandSender sender, @NotNull final Command command,
                             @NotNull final String label, @NotNull final String @NotNull [] args) {
        if (args.length == 0) {
            sendHelp(sender, label);
            return true;
        }
        final String sub = args[0].toLowerCase(Locale.ROOT);
        return switch (sub) {
            case "cancel" -> handleCancel(sender, args);
            case "create" -> handleCreate(sender, args);
            case "delete" -> handleDelete(sender, args);
            case "rename" -> handleRename(sender, args);
            case "save" -> handleSave(sender, args);
            case "load" -> handleLoad(sender, args);
            case "regen" -> handleRegen(sender, args);
            case "speed" -> handleSpeed(sender, args);
            case "setspawn" -> handleSetSpawn(sender, args);
            case "exclude" -> handleExclude(sender, args, label);
            case "preview" -> handlePreview(sender, args);
            case "wand" -> handleWand(sender);
            case "gui" -> handleGui(sender);
            case "reload" -> handleReload(sender);
            case "status" -> handleStatus(sender);
            case "debug" -> handleDebug(sender);
            case "help" -> { sendHelp(sender, label); yield true; }
            default -> {
                msg(sender, "<coral>Unknown subcommand: <ice>" + sub + "<coral>. Try <iris>/" + label + " help");
                yield true;
            }
        };
    }

    private boolean handleCreate(@NotNull final CommandSender sender, @NotNull final String[] args) {
        if (!checkPerm(sender, "arenaregendx.create")) return true;
        if (!(sender instanceof Player player)) {
            msg(sender, "<coral>This command can only be run by a player.");
            return true;
        }
        if (args.length < 2) {
            msg(sender, "<coral>Usage: <iris>/ardx create <name> [autoResetSeconds] [instant|layer_by_layer]");
            return true;
        }
        final String name = ColorUtil.sanitizeName(args[1]);
        final Selection wand = selectionManager.getSelection(player);
        Selection sel = (wand != null && wand.isComplete()) ? wand : null;
        if (sel == null && configManager.general().preferWorldEditSelection) {
            sel = com.dravorax.arenaregendx.hooks.worldedit.WorldEditHook.getSelection(player);
        }
        if (sel == null || !sel.isComplete()) {
            msg(sender, "<coral>Select a region first with <iris>/ardx wand<coral> (or WorldEdit).");
            return true;
        }
        final Location min = sel.min(), max = sel.max();
        if (min == null || max == null || min.getWorld() == null || !min.getWorld().equals(max.getWorld())) {
            msg(sender, "<coral>Both corners must be in the same world.");
            return true;
        }
        int autoReset = 0;
        if (args.length >= 3) {
            try {
                autoReset = Math.max(0, Integer.parseInt(args[2]));
            } catch (final NumberFormatException e) {
                msg(sender, "<coral>Invalid auto-reset time: <ice>" + args[2]);
                return true;
            }
        }
        final boolean asyncRegen;
        switch (args.length >= 4 ? args[3].toLowerCase(Locale.ROOT) : "instant") {
            case "layer_by_layer", "on", "true", "1" -> asyncRegen = true;
            case "instant", "off", "false", "0" -> asyncRegen = false;
            default -> {
                msg(sender, "<coral>Use instant or layer_by_layer for automatic resets.");
                return true;
            }
        }
        final World world = min.getWorld();
        final int finalAutoReset = autoReset;
        try {
            final Arena arena = arenaManager.createArena(name, world, min, max, finalAutoReset, asyncRegen);
            msg(sender, "<dim>» <iris>Arena <ice>" + arena.name()
                    + " <dim>(<ice>" + arena.sizeX() + "x" + arena.sizeY() + "x" + arena.sizeZ()
                    + "<dim>) <mint>created.");
            plugin.selectionVisualizer().showArenaPreview(player, arena);
            selectionManager.clear(player);
            playSound(player, "BLOCK_NOTE_BLOCK_PLING");
            msg(sender, "<dim>» <iris>Capturing snapshot...");
            arenaManager.captureSnapshot(arena).thenAccept(meta -> {
                msg(sender, "<dim>» <mint>Snapshot saved <dim>(<ice>#"
                        + meta.snapshotId() + "<dim>, <ice>" + meta.blockCount() + " blocks<dim>).");
                msg(sender, "<dim>» Protect spawn with <iris>/ardx exclude add " + name + " spawn");
            }).exceptionally(t -> {
                msg(sender, "<coral>Auto-save failed: <ice>" + t.getMessage());
                ArenaRegenDXPlugin.LOG.error("Auto-save failed for {}", name, t);
                return null;
            });
        } catch (final IllegalArgumentException e) {
            msg(sender, "<coral>" + e.getMessage());
        }
        return true;
    }

    private boolean handleExclude(@NotNull final CommandSender sender, @NotNull final String[] args,
                                  @NotNull final String label) {
        if (!checkPerm(sender, "arenaregendx.create")) return true;
        if (args.length < 2) {
            msg(sender, "<iris>Exclusion zones <dim>— blocks inside these volumes never regen.");
            msg(sender, "  <iris>/" + label + " exclude add <arena> <zone> <dim>← cuboid from wand");
            msg(sender, "  <iris>/" + label + " exclude sphere <arena> <zone> [radius]");
            msg(sender, "  <iris>/" + label + " exclude cylinder <arena> <zone> <radius>");
            msg(sender, "  <iris>/" + label + " exclude remove <arena> <zone>");
            msg(sender, "  <iris>/" + label + " exclude list <arena>");
            msg(sender, "  <iris>/" + label + " exclude show <arena>");
            return true;
        }
        final String action = args[1].toLowerCase(Locale.ROOT);
        try {
            return switch (action) {
            case "add" -> excludeAddCuboid(sender, args);
            case "sphere" -> excludeSphere(sender, args);
            case "cylinder" -> excludeCylinder(sender, args);
            case "remove" -> excludeRemove(sender, args);
            case "list" -> excludeList(sender, args);
            case "show" -> excludeShow(sender, args);
            case "hide" -> {
                if (sender instanceof Player p) plugin.selectionVisualizer().hidePreview(p);
                msg(sender, "<dim>» Preview hidden.");
                yield true;
            }
            default -> {
                msg(sender, "<coral>Unknown exclude action. Use add, sphere, cylinder, remove, list, show.");
                yield true;
            }
            };
        } catch (final IllegalArgumentException | IllegalStateException error) {
            msg(sender, "<coral>" + error.getMessage());
            return true;
        }
    }

    private boolean excludeAddCuboid(@NotNull final CommandSender sender, @NotNull final String[] args) {
        if (!(sender instanceof Player player)) {
            msg(sender, "<coral>Players only.");
            return true;
        }
        if (args.length < 4) {
            msg(sender, "<coral>Usage: <iris>/ardx exclude add <arena> <zone>");
            msg(sender, "<muted>Select the protected spawn with the wand, then run this.");
            return true;
        }
        final Arena arena = requireArena(sender, args[2]);
        if (arena == null) return true;
        final Selection wand = selectionManager.getSelection(player);
        Selection sel = (wand != null && wand.isComplete()) ? wand : null;
        if (sel == null && configManager.general().preferWorldEditSelection) {
            sel = com.dravorax.arenaregendx.hooks.worldedit.WorldEditHook.getSelection(player);
        }
        if (sel == null || !sel.isComplete()) {
            msg(sender, "<coral>Wand-select the spawn (or any volume you do <white>not<coral> want restored).");
            return true;
        }
        final Location min = sel.min();
        final Location max = sel.max();
        if (min == null || max == null || min.getWorld() == null
                || !min.getWorld().getName().equals(arena.worldName())) {
            msg(sender, "<coral>Exclusion must be in the arena world (<ice>" + arena.worldName() + "<coral>).");
            return true;
        }
        final String zoneName = ColorUtil.sanitizeName(args[3]);
        final ExclusionZone zone = ExclusionZone.cuboid(zoneName, min, max);
        arenaManager.addExclusion(arena, zone);
        plugin.selectionVisualizer().showArenaPreview(player, arena);
        selectionManager.clear(player);
        msg(sender, "<dim>» <mint>Exclusion <ice>" + zone + " <mint>added to <ice>" + arena.name());
        msg(sender, "<muted>Warzone around it will regen. This volume will not.");
        return true;
    }

    private boolean excludeSphere(@NotNull final CommandSender sender, @NotNull final String[] args) {
        if (!(sender instanceof Player player)) {
            msg(sender, "<coral>Players only.");
            return true;
        }
        if (args.length < 4) {
            msg(sender, "<coral>Usage: <iris>/ardx exclude sphere <arena> <zone> [radius]");
            return true;
        }
        final Arena arena = requireArena(sender, args[2]);
        if (arena == null) return true;
        double radius = 8.0;
        if (args.length >= 5) {
            try {
                radius = Double.parseDouble(args[4]);
            } catch (final NumberFormatException e) {
                msg(sender, "<coral>Invalid radius.");
                return true;
            }
        }
        final String zoneName = ColorUtil.sanitizeName(args[3]);
        final ExclusionZone zone = ExclusionZone.sphere(zoneName, player.getLocation(), radius);
        arenaManager.addExclusion(arena, zone);
        plugin.selectionVisualizer().showArenaPreview(player, arena);
        msg(sender, "<dim>» <mint>Sphere exclusion <ice>" + zone + " <mint>added.");
        return true;
    }

    private boolean excludeCylinder(@NotNull final CommandSender sender, @NotNull final String[] args) {
        if (!(sender instanceof Player player)) {
            msg(sender, "<coral>Players only.");
            return true;
        }
        if (args.length < 5) {
            msg(sender, "<coral>Usage: <iris>/ardx exclude cylinder <arena> <zone> <radius>");
            return true;
        }
        final Arena arena = requireArena(sender, args[2]);
        if (arena == null) return true;
        final double radius;
        try {
            radius = Double.parseDouble(args[4]);
        } catch (final NumberFormatException e) {
            msg(sender, "<coral>Invalid radius.");
            return true;
        }
        final String zoneName = ColorUtil.sanitizeName(args[3]);
        final ExclusionZone zone = ExclusionZone.cylinder(zoneName, player.getLocation(), radius,
                arena.originY(), arena.originY() + arena.sizeY() - 1);
        arenaManager.addExclusion(arena, zone);
        plugin.selectionVisualizer().showArenaPreview(player, arena);
        msg(sender, "<dim>» <mint>Cylinder exclusion <ice>" + zone + " <mint>added.");
        return true;
    }

    private boolean excludeRemove(@NotNull final CommandSender sender, @NotNull final String[] args) {
        if (args.length < 4) {
            msg(sender, "<coral>Usage: <iris>/ardx exclude remove <arena> <zone>");
            return true;
        }
        final Arena arena = requireArena(sender, args[2]);
        if (arena == null) return true;
        if (arenaManager.removeExclusion(arena, args[3])) {
            msg(sender, "<dim>» <mint>Removed exclusion <ice>" + args[3]);
            if (sender instanceof Player p) plugin.selectionVisualizer().showArenaPreview(p, arena);
        } else {
            msg(sender, "<coral>No exclusion named <ice>" + args[3]);
        }
        return true;
    }

    private boolean excludeList(@NotNull final CommandSender sender, @NotNull final String[] args) {
        if (args.length < 3) {
            msg(sender, "<coral>Usage: <iris>/ardx exclude list <arena>");
            return true;
        }
        final Arena arena = requireArena(sender, args[2]);
        if (arena == null) return true;
        if (arena.exclusions().isEmpty()) {
            msg(sender, "<dim>» <ice>" + arena.name() + " <muted>has no exclusions. Whole cuboid will regen.");
            return true;
        }
        msg(sender, "<dim>» <iris>Exclusions for <ice>" + arena.name());
        for (final ExclusionZone z : arena.exclusions()) {
            msg(sender, "  <coral>■ <ice>" + z);
        }
        return true;
    }

    private boolean excludeShow(@NotNull final CommandSender sender, @NotNull final String[] args) {
        if (!(sender instanceof Player player)) {
            msg(sender, "<coral>Players only.");
            return true;
        }
        if (args.length < 3) {
            msg(sender, "<coral>Usage: <iris>/ardx exclude show <arena>");
            return true;
        }
        final Arena arena = requireArena(sender, args[2]);
        if (arena == null) return true;
        return showPreview(player, arena);
    }

    private boolean handlePreview(@NotNull final CommandSender sender, @NotNull final String[] args) {
        if (!checkPerm(sender, "arenaregendx.wand")) return true;
        if (!(sender instanceof Player player)) {
            msg(sender, "<coral>Players only.");
            return true;
        }
        if (args.length < 2) {
            msg(sender, "<coral>Usage: <iris>/ardx preview <arena>");
            return true;
        }
        final Arena arena = requireArena(sender, args[1]);
        if (arena == null) return true;
        return showPreview(player, arena);
    }

    private boolean showPreview(final Player player, final Arena arena) {
        if (!configManager.particles().enabled) {
            msg(player, "<coral>Region dust is disabled. Enable it in /ardx gui or particles.yml.");
            return true;
        }
        if (!player.getWorld().getName().equals(arena.worldName())) {
            msg(player, "<coral>Travel to " + arena.worldName() + " to preview this arena.");
            return true;
        }
        plugin.selectionVisualizer().showArenaPreview(player, arena);
        msg(player, "<iris>◇ " + ColorUtil.smallCaps("preview") + "  <white>" + arena.name()
                + "  <dim>·  <ice>45s  <dim>·  <muted>within " + (int) configManager.particles().viewDistanceBlocks
                + " blocks of a wall");
        msg(player, "<iris>━━ Arena boundary    <coral>┅┅ Protected area");
        return true;
    }

    private boolean handleSetSpawn(@NotNull final CommandSender sender, @NotNull final String[] args) {
        if (!checkPerm(sender, "arenaregendx.admin")) return true;
        if (!(sender instanceof Player player)) {
            msg(sender, "<coral>Players only.");
            return true;
        }
        if (args.length < 2) {
            msg(sender, "<coral>Usage: <iris>/ardx setspawn <arena>");
            return true;
        }
        final Arena arena = requireArena(sender, args[1]);
        if (arena == null) return true;
        final Location loc = player.getLocation();
        if (loc.getWorld() == null || !loc.getWorld().getName().equals(arena.worldName())) {
            msg(sender, "<coral>You must be in the arena world (<ice>" + arena.worldName() + "<coral>).");
            return true;
        }
        arena.setSpawn(loc.getX(), loc.getY(), loc.getZ(), loc.getYaw(), loc.getPitch());
        arenaManager.saveArena(arena);
        msg(sender, "<dim>» <mint>Spawn set for <ice>" + arena.name()
                + " <muted>at <ice>" + String.format("%.1f, %.1f, %.1f", loc.getX(), loc.getY(), loc.getZ()));
        playSound(player, "BLOCK_NOTE_BLOCK_BELL");
        return true;
    }

    private boolean handleDelete(@NotNull final CommandSender sender, @NotNull final String[] args) {
        if (!checkPerm(sender, "arenaregendx.delete")) return true;
        if (args.length < 2) {
            msg(sender, "<coral>Usage: <iris>/ardx delete <name> confirm");
            return true;
        }
        final String name = ColorUtil.sanitizeName(args[1]);
        final Arena arena = arenaManager.getArena(name);
        if (arena == null) {
            msg(sender, "<coral>Arena not found: <ice>" + name);
            return true;
        }
        final boolean confirmed = args.length >= 3 && args[2].equalsIgnoreCase("confirm");
        final String key = sender instanceof Player p ? p.getUniqueId().toString() : "console";
        if (!confirmed) {
            pendingDeletes.entrySet().removeIf(e -> e.getValue().expiresAt() < System.currentTimeMillis());
            pendingDeletes.put(key, new PendingDelete(arena, System.currentTimeMillis() + 20_000L));
            msg(sender, "<coral>This permanently deletes <ice>" + name + " <coral>and all snapshots.");
            msg(sender, "<muted>Type <iris>/ardx delete " + name + " confirm <muted>within 20s to proceed.");
            return true;
        }
        final PendingDelete pending = pendingDeletes.remove(key);
        if (pending == null || pending.arena != arena || pending.expiresAt < System.currentTimeMillis()) {
            msg(sender, "<coral>Confirmation expired. Run <iris>/ardx delete " + name + " <coral>again first.");
            return true;
        }
        plugin.scheduler().runAsync(() -> {
            try {
                if (arenaManager.deleteArena(arena)) msg(sender, "<iris>Arena <ice>" + name + " <coral>deleted.");
                else msg(sender, "<coral>Arena not found: <ice>" + name);
            } catch (final RuntimeException error) {
                msg(sender, "<coral>Delete failed: <ice>" + error.getMessage());
            }
        });
        return true;
    }

    private boolean handleCancel(@NotNull final CommandSender sender, @NotNull final String[] args) {
        if (!checkPerm(sender, "arenaregendx.cancel")) return true;
        if (args.length < 2) {
            regenManager.cancelAll();
            msg(sender, "<dim>» <iris>Cancelled all restore jobs.");
            return true;
        }
        final String name = ColorUtil.sanitizeName(args[1]);
        if (regenManager.cancel(name)) {
            msg(sender, "<dim>» <iris>Cancelled restore of <ice>" + name);
        } else {
            msg(sender, "<coral>No running restore for <ice>" + name);
        }
        return true;
    }

    private boolean handleRename(@NotNull final CommandSender sender, @NotNull final String[] args) {
        if (!checkPerm(sender, "arenaregendx.admin")) return true;
        if (args.length < 3) {
            msg(sender, "<coral>Usage: <iris>/ardx rename <old> <new>");
            return true;
        }
        plugin.scheduler().runAsync(() -> {
            try {
                arenaManager.renameArena(ColorUtil.sanitizeName(args[1]), ColorUtil.sanitizeName(args[2]));
                msg(sender, "<mint>Renamed <ice>" + args[1] + " <mint>to <ice>" + args[2]);
            } catch (final RuntimeException error) {
                msg(sender, "<coral>Rename failed: <ice>" + error.getMessage());
            }
        });
        return true;
    }

    private boolean handleSave(@NotNull final CommandSender sender, @NotNull final String[] args) {
        if (!checkPerm(sender, "arenaregendx.save")) return true;
        if (args.length < 2) {
            msg(sender, "<coral>Usage: <iris>/ardx save <name>");
            return true;
        }
        final Arena arena = requireArena(sender, args[1]);
        if (arena == null) return true;
        msg(sender, "<dim>» <iris>Saving <ice>" + arena.name() + "<iris>...");
        final long start = System.currentTimeMillis();
        arenaManager.captureSnapshot(arena).thenAccept(meta -> {
            msg(sender, "<dim>» <mint>Saved <dim>(<ice>#" + meta.snapshotId()
                    + "<dim>, <ice>" + meta.blockCount() + " blocks<dim>, <ice>"
                    + humanSize(meta.fileSize()) + "<dim>, <ice>"
                    + (System.currentTimeMillis() - start) + "ms<dim>).");
        }).exceptionally(t -> {
            msg(sender, "<coral>Save failed: <ice>" + t.getMessage());
            ArenaRegenDXPlugin.LOG.error("Snapshot save failed for {}", arena.name(), t);
            return null;
        });
        return true;
    }

    private boolean handleLoad(@NotNull final CommandSender sender, @NotNull final String[] args) {
        if (!checkPerm(sender, "arenaregendx.load")) return true;
        if (args.length < 2) {
            msg(sender, "<coral>Usage: <iris>/ardx load <name> [snapshotId]");
            return true;
        }
        final Arena arena = requireArena(sender, args[1]);
        if (arena == null) return true;
        final long snapshotId;
        if (args.length >= 3) {
            try {
                snapshotId = Long.parseLong(args[2]);
            } catch (final NumberFormatException e) {
                msg(sender, "<coral>Invalid snapshot id.");
                return true;
            }
        } else {
            snapshotId = arena.latestSnapshotId();
        }
        if (snapshotId <= 0) {
            msg(sender, "<coral>No snapshot. Run <iris>/ardx save " + arena.name());
            return true;
        }
        msg(sender, "<dim>» Loading snapshot <ice>#" + snapshotId + "<dim>...");
        snapshotManager.loadSnapshot(arena.name(), snapshotId).thenAccept(s -> {
            s.resolvePalette();
            msg(sender, "<dim>» <mint>Loaded <ice>" + s.blockCount()
                    + " <mint>blocks. Restore this version with <iris>/ardx regen " + arena.name() + " INSTANT " + snapshotId);
        }).exceptionally(t -> {
            msg(sender, "<coral>Load failed: <ice>" + t.getMessage());
            return null;
        });
        return true;
    }

    private boolean handleRegen(@NotNull final CommandSender sender, @NotNull final String[] args) {
        if (!checkPerm(sender, "arenaregendx.regen")) return true;
        if (args.length < 2) {
            msg(sender, "<coral>Usage: <iris>/ardx regen <name> [mode] [snapshotId]");
            return true;
        }
        final String name = ColorUtil.sanitizeName(args[1]);
        final RegenMode mode;
        if (args.length >= 3) {
            try {
                mode = RegenMode.valueOf(args[2].toUpperCase(Locale.ROOT));
            } catch (final IllegalArgumentException e) {
                msg(sender, "<coral>Unknown mode. Use INSTANT, CHUNK_BY_CHUNK, LAYER_BY_LAYER, ANIMATED.");
                return true;
            }
        } else {
            mode = RegenMode.INSTANT;
        }
        final boolean safe = configManager.general().safeModeDefault && !sender.hasPermission("arenaregendx.bypass");
        final long selectedId;
        try {
            selectedId = args.length >= 4 ? Long.parseLong(args[3]) : 0L;
            if (args.length >= 4 && selectedId <= 0) throw new NumberFormatException();
        } catch (final NumberFormatException e) {
            msg(sender, "<coral>Snapshot ID must be a positive integer.");
            return true;
        }
        regenManager.regenSnapshot(name, mode, safe, selectedId, sender).exceptionally(t -> {
            msg(sender, "<coral>Regen failed: <ice>" + t.getMessage());
            return null;
        });
        return true;
    }

    private boolean handleSpeed(@NotNull final CommandSender sender, @NotNull final String[] args) {
        if (!checkPerm(sender, "arenaregendx.admin")) return true;
        if (args.length < 2) {
            msg(sender, "<coral>Usage: <iris>/ardx speed global <slow|normal|fast|max|%>");
            msg(sender, "<coral>   or: <iris>/ardx speed <arena> <slow|normal|fast|max|inherit|%>");
            return true;
        }
        try {
            if (args[1].equalsIgnoreCase("global")) {
                if (args.length < 3) {
                    msg(sender, "<dim>» <iris>Global speed: <ice>"
                            + RegenSpeed.label(configManager.performance().regenSpeedPercent));
                    return true;
                }
                final int pct = RegenSpeed.parsePresetOrPercent(args[2]);
                if (pct < 0) {
                    msg(sender, "<coral>Global speed cannot be inherit. Use a percent or slow/normal/fast/max.");
                    return true;
                }
                configManager.setRegenSpeedPercent(pct);
                msg(sender, "<dim>» <mint>Global regen speed set to <ice>"
                        + RegenSpeed.label(configManager.performance().regenSpeedPercent));
                return true;
            }
            final Arena arena = requireArena(sender, args[1]);
            if (arena == null) return true;
            if (args.length < 3) {
                final int effective = RegenSpeed.resolve(
                        arena.regenSpeedPercent(), configManager.performance().regenSpeedPercent);
                msg(sender, "<dim>» <iris>" + arena.name() + " <ice>speed: <white>"
                        + RegenSpeed.label(arena.regenSpeedPercent())
                        + " <dim>(effective <iris>" + effective + "%<dim>)");
                return true;
            }
            final int pct = RegenSpeed.parsePresetOrPercent(args[2]);
            arena.setRegenSpeedPercent(pct);
            arenaManager.saveArena(arena);
            final int effective = RegenSpeed.resolve(
                    arena.regenSpeedPercent(), configManager.performance().regenSpeedPercent);
            msg(sender, "<dim>» <mint>" + arena.name() + " speed → <ice>"
                    + RegenSpeed.label(arena.regenSpeedPercent())
                    + " <dim>(effective <iris>" + effective + "%<dim>)");
        } catch (final IllegalArgumentException e) {
            msg(sender, "<coral>" + e.getMessage());
        }
        return true;
    }

    private boolean handleWand(@NotNull final CommandSender sender) {
        if (!checkPerm(sender, "arenaregendx.wand")) return true;
        if (!(sender instanceof Player player)) {
            msg(sender, "<coral>Players only.");
            return true;
        }
        final ItemStack wand = SelectionWandListener.createWand(plugin);
        player.getInventory().addItem(wand);
        msg(sender, "<dim>» <iris>Selection wand given.");
        msg(sender, "<muted>Left click = pos 1 (mint). Right click = pos 2 (sky blue).");
        msg(sender, "<muted>The solid lilac outline marks your selection.");
        playSound(player, "ITEM_ARMOR_EQUIP_GOLD");
        return true;
    }

    private boolean handleGui(@NotNull final CommandSender sender) {
        if (!checkPerm(sender, "arenaregendx.gui")) return true;
        if (!(sender instanceof Player player)) {
            msg(sender, "<coral>Players only.");
            return true;
        }
        guiManager.openMain(player);
        return true;
    }

    private boolean handleReload(@NotNull final CommandSender sender) {
        if (!checkPerm(sender, "arenaregendx.reload")) return true;
        configManager.reload();
        plugin.applyRuntimeSettings();
        final var p = configManager.performance();
        plugin.tpsMonitor().configure(p.maxBlockBudget, p.tpsFull, p.tpsThrottle, p.tpsCrawl, p.maxTickMillis);
        msg(sender, "<dim>» <mint>Configuration reloaded.");
        return true;
    }

    private boolean handleStatus(@NotNull final CommandSender sender) {
        if (!checkPerm(sender, "arenaregendx.admin")) return true;
        final var tps = plugin.tpsMonitor();
        final var mem = Runtime.getRuntime();
        final long used = (mem.totalMemory() - mem.freeMemory()) / (1024 * 1024);
        final long max = mem.maxMemory() / (1024 * 1024);
        final var perf = configManager.performance();
        msg(sender, "<gradient:#79E3FF:#BDA9FF>" + ColorUtil.smallCaps("arena regen dx")
                + "</gradient>  <dim>·  <white>" + ColorUtil.smallCaps("live status"));
        msg(sender, "<ice>" + ColorUtil.smallCaps("tick rate") + "  <white>" + String.format("%.2f", tps.currentTPS())
                + " TPS  <dim>·  <muted>5m " + String.format("%.2f", tps.tps5m())
                + "  <dim>·  <muted>15m " + String.format("%.2f", tps.tps15m()));
        msg(sender, "<ice>" + ColorUtil.smallCaps("restores") + "  <white>" + regenManager.runningCount()
                + "/" + regenManager.concurrencyLimit() + " running  <dim>·  <white>" + regenManager.queueSize()
                + " queued  <dim>·  <muted>" + arenaManager.count() + " arenas");
        msg(sender, "<ice>" + ColorUtil.smallCaps("budget") + "  <white>"
                + Math.round(tps.adaptiveBlockBudget() * (perf.regenSpeedPercent / 100.0))
                + " checks  <dim>·  <white>" + String.format("%.2f", tps.adaptiveNanosBudget() / 1_000_000.0)
                + " ms  <dim>·  <muted>" + RegenSpeed.label(perf.regenSpeedPercent));
        msg(sender, "<ice>" + ColorUtil.smallCaps("skip matching") + "  <white>blocks "
                + (perf.deltaSkip ? "<mint>on" : "<coral>off") + "  <dim>·  <white>tiles "
                + (perf.deltaSkip && perf.skipUnchangedTiles ? "<mint>on" : "<muted>off"));
        msg(sender, "<ice>" + ColorUtil.smallCaps("memory") + "  <white>" + used + " / " + max
                + " MiB  <dim>·  <muted>" + com.dravorax.arenaregendx.nms.NmsAccess.status());
        return true;
    }

    private boolean handleDebug(@NotNull final CommandSender sender) {
        if (!checkPerm(sender, "arenaregendx.debug")) return true;
        msg(sender, "<dim>» <iris>Debug");
        msg(sender, "<dim>• Scheduler: <iris>" + plugin.scheduler().implementationName());
        msg(sender, "<dim>• Folia: <iris>" + com.dravorax.arenaregendx.scheduler.SchedulerProvider.isFolia());
        msg(sender, "<dim>• Java: <iris>" + System.getProperty("java.version"));
        msg(sender, "<dim>• Server: <iris>" + Bukkit.getVersion());
        msg(sender, "<dim>• Writer: <iris>" + com.dravorax.arenaregendx.nms.NmsAccess.status());
        msg(sender, "<dim>• NMS tiles: <iris>" + com.dravorax.arenaregendx.nms.NmsAccess.nbtAvailable());
        for (final Arena a : arenaManager.all()) {
            msg(sender, "<dim>  - <ice>" + a.name() + " <dim>"
                    + a.sizeX() + "x" + a.sizeY() + "x" + a.sizeZ()
                    + " snap=<iris>" + a.latestSnapshotId()
                    + " <dim>excl=<iris>" + a.exclusions().size()
                    + " <dim>dirty=<iris>" + plugin.changeTracker().dirtyCount(a.name())
                    + " <dim>status=<iris>" + a.status());
        }
        return true;
    }

    @Override
    public @Nullable List<String> onTabComplete(@NotNull final CommandSender sender, @NotNull final Command command,
                                                @NotNull final String label, @NotNull final String @NotNull [] args) {
        if (args.length == 1) {
            return filter(args[0], List.of(
                    "create", "delete", "rename", "save", "load", "regen", "speed", "cancel", "setspawn",
                    "exclude", "preview", "wand", "gui", "reload", "status", "debug", "help"));
        }
        if (args.length == 2) {
            final String sub = args[0].toLowerCase(Locale.ROOT);
            if (List.of("delete", "regen", "cancel", "setspawn", "rename", "save", "load", "preview", "speed").contains(sub)) {
                if (sub.equals("speed")) {
                    final List<String> names = new java.util.ArrayList<>(arenaNames(args[1]));
                    names.addAll(filter(args[1], List.of("global")));
                    return names;
                }
                return arenaNames(args[1]);
            }
            if (sub.equals("exclude")) {
                return filter(args[1], List.of("add", "sphere", "cylinder", "remove", "list", "show", "hide"));
            }
        }
        if (args.length == 3) {
            if (args[0].equalsIgnoreCase("delete")) {
                return filter(args[2], List.of("confirm"));
            }
            if (args[0].equalsIgnoreCase("regen")) {
                return filter(args[2], Arrays.stream(RegenMode.values()).map(Enum::name).toList());
            }
            if (args[0].equalsIgnoreCase("speed")) {
                return filter(args[2], List.of("slow", "normal", "fast", "max", "inherit", "40", "100", "200", "350"));
            }
            if (args[0].equalsIgnoreCase("create")) {
                return List.of("0", "60", "300", "600");
            }
            if (args[0].equalsIgnoreCase("exclude") && !args[1].equalsIgnoreCase("hide")) {
                return arenaNames(args[2]);
            }
        }
        if (args.length == 4 && args[0].equalsIgnoreCase("exclude")
                && (args[1].equalsIgnoreCase("remove") || args[1].equalsIgnoreCase("add")
                || args[1].equalsIgnoreCase("sphere") || args[1].equalsIgnoreCase("cylinder"))) {
            final Arena arena = arenaManager.getArena(ColorUtil.sanitizeName(args[2]));
            if (arena != null && args[1].equalsIgnoreCase("remove")) {
                return filter(args[3], arena.exclusions().stream().map(ExclusionZone::name).toList());
            }
            return List.of("spawn", "lobby", "safe");
        }
        if (args.length == 4 && args[0].equalsIgnoreCase("create")) {
            return filter(args[3], List.of("instant", "layer_by_layer"));
        }
        if (args.length == 5 && args[0].equalsIgnoreCase("exclude")
                && (args[1].equalsIgnoreCase("sphere") || args[1].equalsIgnoreCase("cylinder"))) {
            return List.of("8", "12", "16", "24", "32");
        }
        return List.of();
    }

    private void sendHelp(@NotNull final CommandSender sender, @NotNull final String label) {
        msg(sender, "");
        msg(sender, "<iris>" + ColorUtil.smallCaps("arena regen dx") + "  <muted>v" + com.dravorax.arenaregendx.util.RegistryUtil.getPluginVersion(plugin) + "  <dim>by <ice>DravoraX");
        msg(sender, "<dim>────────────────────────────────────");
        msg(sender, "<iris>/" + label + " wand <muted>selection wand (dust outline)");
        msg(sender, "<iris>/" + label + " create <name> <muted>arena from selection + snapshot");
        msg(sender, "<iris>/" + label + " exclude add <arena> <zone> <muted>protect spawn / any volume");
        msg(sender, "<iris>/" + label + " exclude sphere <arena> <zone> [r] <muted>sphere at your feet");
        msg(sender, "<iris>/" + label + " exclude show <arena> <muted>lilac = arena, coral = protected");
        msg(sender, "<iris>/" + label + " save <name> <muted>recapture snapshot");
        msg(sender, "<iris>/" + label + " regen <name> [mode] <muted>restore (skips exclusions)");
        msg(sender, "<iris>/" + label + " speed global|arena <value> <muted>slow/normal/fast/max/%");
        msg(sender, "<iris>/" + label + " cancel [name] <muted>abort a running restore");
        msg(sender, "<iris>/" + label + " setspawn <arena> <muted>teleport players here on regen");
        msg(sender, "<iris>/" + label + " preview <arena> <muted>show bounds in dust");
        msg(sender, "<iris>/" + label + " gui <muted>menus");
        msg(sender, "<dim>────────────────────────────────────");
        msg(sender, "<muted>Warzone tip: select the whole map, create the arena, then");
        msg(sender, "<muted>wand-select the middle spawn and <white>exclude add <muted>it.");
        msg(sender, "");
    }

    private @Nullable Arena requireArena(@NotNull final CommandSender sender, @NotNull final String raw) {
        final Arena arena = arenaManager.getArena(ColorUtil.sanitizeName(raw));
        if (arena == null) {
            msg(sender, "<coral>Arena not found: <ice>" + raw);
        }
        return arena;
    }

    private boolean checkPerm(@NotNull final CommandSender sender, @NotNull final String perm) {
        if (sender.hasPermission(perm)
                || sender.hasPermission("arenaregendx.admin")
                || sender.hasPermission("arenaregendx.*")
                || sender.hasPermission("ardx.*")
                || sender.hasPermission("sregen.admin")
                || sender.hasPermission("sregen.*")) {
            return true;
        }
        msg(sender, "<coral>Missing permission: <ice>" + perm);
        return false;
    }

    private void msg(@NotNull final CommandSender sender, @NotNull final String miniMessage) {
        final var component = ColorUtil.mini(miniMessage);
        if (sender instanceof Player player) {
            plugin.scheduler().runAtEntity(player, () -> player.sendMessage(component));
        } else {
            sender.sendMessage(component);
        }
    }

    private void playSound(@NotNull final Player player, @NotNull final String soundName) {
        final var sounds = configManager.sounds();
        if (!sounds.enabled) return;
        final org.bukkit.Sound s = com.dravorax.arenaregendx.util.RegistryUtil.soundFromString(soundName);
        if (s != null) {
            plugin.scheduler().runAtEntity(player, () ->
                    player.playSound(player.getLocation(), s, sounds.volume, sounds.pitch));
        }
    }

    private static @NotNull String humanSize(final long bytes) {
        if (bytes < 1024) return bytes + "B";
        if (bytes < 1024 * 1024) return String.format("%.1fKB", bytes / 1024.0);
        return String.format("%.1fMB", bytes / (1024.0 * 1024));
    }

    private @NotNull List<String> arenaNames(@NotNull final String prefix) {
        final String p = prefix.toLowerCase(Locale.ROOT);
        return arenaManager.all().stream()
                .map(Arena::name)
                .filter(n -> n.toLowerCase(Locale.ROOT).startsWith(p))
                .collect(Collectors.toList());
    }

    private static @NotNull List<String> filter(@NotNull final String prefix, @NotNull final List<String> options) {
        final String p = prefix.toLowerCase(Locale.ROOT);
        final List<String> out = new ArrayList<>();
        for (final String o : options) {
            if (o.toLowerCase(Locale.ROOT).startsWith(p)) out.add(o);
        }
        return out;
    }

}
