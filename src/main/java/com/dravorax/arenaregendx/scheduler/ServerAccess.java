package com.dravorax.arenaregendx.scheduler;

import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.Plugin;

import java.util.concurrent.CompletableFuture;

/** Keep Paper-only method references out of Bukkit execution paths. */
public final class ServerAccess {
    private ServerAccess() {}

    public static final boolean PAPER = hasAsyncChunks();

    private static boolean hasAsyncChunks() {
        try {
            World.class.getMethod("getChunkAtAsync", int.class, int.class, boolean.class);
            return true;
        } catch (NoSuchMethodException ignored) {
            return false;
        }
    }

    public static boolean owns(final World world, final int x, final int z) {
        return SchedulerProvider.isFolia() ? Bukkit.isOwnedByCurrentRegion(world, x, z) : Bukkit.isPrimaryThread();
    }

    public static boolean owns(final Location at) {
        return owns(at.getWorld(), at.getBlockX() >> 4, at.getBlockZ() >> 4);
    }

    public static boolean owns(final Entity entity) {
        return SchedulerProvider.isFolia() ? Bukkit.isOwnedByCurrentRegion(entity) : Bukkit.isPrimaryThread();
    }

    public static CompletableFuture<Chunk> load(final World world, final int x, final int z) {
        if (PAPER) return world.getChunkAtAsync(x, z, true);
        // Called by the synchronous queue driver. Bukkit has no asynchronous chunk API.
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("Chunk loads require the server thread");
        return CompletableFuture.completedFuture(world.getChunkAt(x, z));
    }

    public static CompletableFuture<Boolean> teleport(final Entity entity, final Location destination) {
        return PAPER ? entity.teleportAsync(destination) : CompletableFuture.completedFuture(entity.teleport(destination));
    }

    public static void onEntity(final Plugin plugin, final Entity entity, final Runnable work, final Runnable retired) {
        if (PAPER) {
            if (entity.getScheduler().run(plugin, ignored -> work.run(), retired) == null) retired.run();
        } else if (entity.isValid()) {
            work.run();
        } else {
            retired.run();
        }
    }
}
