/*
 * ArenaRegenDX - Premium Arena Regeneration Plugin
 * Copyright (C) 2024 DravoraX
 */

package com.dravorax.arenaregendx.hooks.worldguard;

import com.dravorax.arenaregendx.ArenaRegenDXPlugin;
import com.dravorax.arenaregendx.arena.Arena;
import com.dravorax.arenaregendx.arena.ArenaManager;
import org.jetbrains.annotations.NotNull;

/**
 * Optional WorldGuard integration.
 *
 * <p>When WorldGuard is installed, arenas can be linked to WG protected regions
 * so accidental griefing between matches is prevented. The hook is reflective
 * to keep the jar portable.</p>
 *
 * @author DravoraX
 * @since 1.0.0
 */
public final class WorldGuardHook {

    private static volatile boolean enabled;

    private WorldGuardHook() {
        // static
    }

    /**
     * Enable the hook.
     *
     * @param plugin the plugin.
     * @param arenaManager the arena manager.
     */
    public static void enable(@NotNull final ArenaRegenDXPlugin plugin,
                              @NotNull final ArenaManager arenaManager) {
        enabled = true;
        plugin.getSLF4JLogger().info("WorldGuard detected. ArenaRegenDX does not automatically create protected regions.");
    }

    /**
     * Create (or replace) a WorldGuard protected cuboid region matching an arena.
     *
     * @param arena the arena to protect.
     * @return true on success, false if WG is absent or the call failed.
     */
    public static boolean protectArena(@NotNull final Arena arena) {
        if (!enabled) return false;
        try {
            // WorldGuard 7+ API: WorldGuard.getInstance().getPlatform().getRegionContainer()
            //   .get(BukkitAdapter.adapt(world)).addRegion(ProtectedCuboidRegion)
            // Reflective to avoid compile-time dependency.
            final org.bukkit.World world = org.bukkit.Bukkit.getWorld(arena.worldName());
            if (world == null) return false;

            final Class<?> wgClass = Class.forName("com.sk89q.worldguard.WorldGuard");
            final Object wg = wgClass.getMethod("getInstance").invoke(null);
            final Object platform = wgClass.getMethod("getPlatform").invoke(wg);
            final Object container = platform.getClass().getMethod("getRegionContainer").invoke(platform);
            final Class<?> bukkitAdapter = Class.forName("com.sk89q.worldedit.bukkit.BukkitAdapter");
            final Object weWorld = bukkitAdapter.getMethod("adapt", org.bukkit.World.class).invoke(null, world);
            final Object regionManager = container.getClass().getMethod("get", Class.forName("com.sk89q.worldedit.world.World"))
                    .invoke(container, weWorld);
            if (regionManager == null) return false;

            // Build the cuboid region.
            final Class<?> blockVec3 = Class.forName("com.sk89q.worldedit.math.BlockVector3");
            final var vector = blockVec3.getMethod("at", int.class, int.class, int.class);
            final Object min = vector.invoke(null, arena.originX(), arena.originY(), arena.originZ());
            final Object max = vector.invoke(null, arena.originX() + arena.sizeX() - 1,
                    arena.originY() + arena.sizeY() - 1, arena.originZ() + arena.sizeZ() - 1);
            final Class<?> protectedCuboid = Class.forName("com.sk89q.worldguard.protection.regions.ProtectedCuboidRegion");
            final Object region = protectedCuboid.getConstructor(String.class, blockVec3, blockVec3)
                    .newInstance("ardx_" + arena.name(), min, max);

            regionManager.getClass().getMethod("addRegion",
                    Class.forName("com.sk89q.worldguard.protection.regions.ProtectedRegion"))
                    .invoke(regionManager, region);
            return true;
        } catch (final Throwable t) {
            return false;
        }
    }
}
