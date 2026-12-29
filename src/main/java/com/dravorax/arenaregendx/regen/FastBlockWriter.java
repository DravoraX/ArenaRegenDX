/*
 * ArenaRegenDX - High-performance arena regeneration
 * Copyright (C) 2026 DravoraX. All rights reserved.
 * Licensed exclusively to DravoraX.
 */

package com.dravorax.arenaregendx.regen;

import com.dravorax.arenaregendx.nms.NmsAccess;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.jetbrains.annotations.NotNull;

/**
 * Places blocks with physics off. Prefers NMS {@code Level.setBlock} (no neighbour
 * updates, no drops).
 *
 * @author DravoraX
 */
public final class FastBlockWriter {

    private static volatile boolean nmsAllowed = true;

    private FastBlockWriter() {
    }

    public static void setNmsAllowed(final boolean allowed) {
        nmsAllowed = allowed;
    }

    public static boolean nmsEnabled() {
        return nmsAllowed && NmsAccess.available();
    }

    public static boolean set(@NotNull final Block block, @NotNull final BlockData data) {
        return set(block.getWorld(), block.getX(), block.getY(), block.getZ(), block, data);
    }

    public static boolean set(@NotNull final World world, final int x, final int y, final int z,
                              @NotNull final Block block, @NotNull final BlockData data) {
        if (nmsEnabled()) {
            final Object state = NmsAccess.nmsState(data);
            if (state != null && NmsAccess.setBlock(world, x, y, z, state)) return true;
        }
        return setBukkit(block, data);
    }

    static boolean setBukkit(final Block block, final BlockData data) {
        try {
            block.setBlockData(data, false);
            return true;
        } catch (final Throwable t) {
            return false;
        }
    }
}
