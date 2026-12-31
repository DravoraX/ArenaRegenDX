/*
 * ArenaRegenDX - High-performance arena regeneration
 * Copyright (C) 2026 DravoraX. All rights reserved.
 * Licensed exclusively to DravoraX.
 */

package com.dravorax.arenaregendx.listeners;

import com.dravorax.arenaregendx.ArenaRegenDXPlugin;
import com.dravorax.arenaregendx.arena.ArenaSelectionManager;
import com.dravorax.arenaregendx.config.ConfigManager;
import com.dravorax.arenaregendx.config.Settings;
import com.dravorax.arenaregendx.util.ColorUtil;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Sound;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.jetbrains.annotations.NotNull;

/**
 * Golden-axe wand. Identified by persistent data, not display name.
 *
 * @author DravoraX
 */
public final class SelectionWandListener implements Listener {

    private static final String WAND_DISPLAY_NAME =
            "<gradient:#79E3FF:#BDA9FF>" + ColorUtil.smallCaps("selection wand") + "</gradient>";

    public static final String WAND_KEY_NAME = "selection_wand";

    private final ArenaRegenDXPlugin plugin;
    private final ArenaSelectionManager selectionManager;
    private final ConfigManager configManager;
    private final NamespacedKey wandKey;

    public SelectionWandListener(@NotNull final ArenaRegenDXPlugin plugin,
                                 @NotNull final ArenaSelectionManager selectionManager,
                                 @NotNull final ConfigManager configManager) {
        this.plugin = plugin;
        this.selectionManager = selectionManager;
        this.configManager = configManager;
        this.wandKey = new NamespacedKey(plugin, WAND_KEY_NAME);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = false)
    public void onInteract(@NotNull final PlayerInteractEvent event) {
        final Player player = event.getPlayer();
        final ItemStack item = player.getInventory().getItemInMainHand();
        if (!isWand(item)) {
            return;
        }
        if (!configManager.general().wandEnabled) {
            return;
        }
        final Action action = event.getAction();
        if (action != Action.LEFT_CLICK_BLOCK && action != Action.RIGHT_CLICK_BLOCK
                && action != Action.LEFT_CLICK_AIR && action != Action.RIGHT_CLICK_AIR) {
            return;
        }
        Block clicked = event.getClickedBlock();
        if (clicked == null) {
            clicked = player.getTargetBlockExact(8);
        }
        if (clicked == null) {
            return;
        }
        event.setCancelled(true);

        final Settings.SoundSettings sounds = configManager.sounds();
        final boolean pos1 = action == Action.LEFT_CLICK_BLOCK || action == Action.LEFT_CLICK_AIR;
        if (pos1) {
            selectionManager.setPos1(player, clicked.getLocation());
            ColorUtil.selectionMessage(player, ColorUtil.mini("<mint>◆ " + ColorUtil.smallCaps("corner 1") + " <dim>· <white>"
                    + clicked.getX() + ", " + clicked.getY() + ", " + clicked.getZ()));
            playSound(player, sounds.selectPos1);
        } else {
            selectionManager.setPos2(player, clicked.getLocation());
            ColorUtil.selectionMessage(player, ColorUtil.mini("<ice>◆ " + ColorUtil.smallCaps("corner 2") + " <dim>· <white>"
                    + clicked.getX() + ", " + clicked.getY() + ", " + clicked.getZ()));
            playSound(player, sounds.selectPos2);
        }
        final var sel = selectionManager.getSelection(player);
        if (sel != null && sel.isComplete() && sel.min() != null && sel.max() != null) {
            final int dx = sel.max().getBlockX() - sel.min().getBlockX() + 1;
            final int dy = sel.max().getBlockY() - sel.min().getBlockY() + 1;
            final int dz = sel.max().getBlockZ() - sel.min().getBlockZ() + 1;
            player.sendMessage(ColorUtil.mini("<iris>◇ " + ColorUtil.smallCaps("selection") + "  <white>"
                    + dx + " × " + dy + " × " + dz + "  <dim>·  <ice>"
                    + String.format(java.util.Locale.ROOT, "%,d", (long) dx * dy * dz) + " <muted>blocks"));
        }
    }

    private boolean isWand(@NotNull final ItemStack item) {
        if (item.getType() != Material.GOLDEN_AXE) {
            return false;
        }
        final ItemMeta meta = item.getItemMeta();
        if (meta == null) {
            return false;
        }
        final Byte mark = meta.getPersistentDataContainer().get(wandKey, PersistentDataType.BYTE);
        if (mark != null && mark == (byte) 1) {
            return true;
        }
        if (!meta.hasDisplayName() || meta.getDisplayName().isEmpty()) {
            return false;
        }
        final String plain = ColorUtil.plain(meta.getDisplayName());
        return plain.contains("ArenaRegenDX") && plain.toLowerCase().contains("wand");
    }

    private void playSound(@NotNull final Player player, @NotNull final String soundName) {
        final Settings.SoundSettings sounds = configManager.sounds();
        if (!sounds.enabled) return;
        final Sound s = com.dravorax.arenaregendx.util.RegistryUtil.soundFromString(soundName);
        if (s != null) {
            player.playSound(player.getLocation(), s, sounds.volume, sounds.pitch);
        }
    }

    public static @NotNull String wandDisplayName() {
        return WAND_DISPLAY_NAME;
    }

    public static @NotNull ItemStack createWand(@NotNull final ArenaRegenDXPlugin plugin) {
        final ItemStack wand = new ItemStack(Material.GOLDEN_AXE);
        final ItemMeta meta = wand.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(ColorUtil.mini(WAND_DISPLAY_NAME));
            meta.setLore(java.util.List.of(
                    ColorUtil.mini("<mint>◆ " + ColorUtil.smallCaps("left click") + "  <white>First corner"),
                    ColorUtil.mini("<ice>◆ " + ColorUtil.smallCaps("right click") + "  <white>Second corner"),
                    ColorUtil.mini("<muted>Lilac marks the selection boundary."),
                    ColorUtil.mini("<dim>ArenaRegenDX <muted>· <yellow>DravoraX")
            ));
            meta.setUnbreakable(true);
            meta.addItemFlags(org.bukkit.inventory.ItemFlag.HIDE_ATTRIBUTES,
                    org.bukkit.inventory.ItemFlag.HIDE_UNBREAKABLE);
            meta.getPersistentDataContainer().set(
                    new NamespacedKey(plugin, WAND_KEY_NAME), PersistentDataType.BYTE, (byte) 1);
            wand.setItemMeta(meta);
        }
        return wand;
    }

}
