/*
 * ArenaRegenDX - High-performance arena regeneration
 * Copyright (C) 2026 DravoraX. All rights reserved.
 * Licensed exclusively to DravoraX.
 */

package com.dravorax.arenaregendx.snapshot;

import org.bukkit.Bukkit;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.TileState;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Map;

/**
 * In-memory snapshot of a cuboid. Block types live in a palette so restore
 * never re-parses {@code BlockData} strings per voxel.
 *
 * @author DravoraX
 */
public final class Snapshot {

    private final int sizeX;
    private final int sizeY;
    private final int sizeZ;
    private final long createdAt;
    private final @Nullable Origin origin;

    private final String[] uniqueBlockData;
    private final int[] blockDataIds;
    private final @NotNull Map<Integer, byte[]> tileEntities;
    private final @NotNull EntityPayload[] entities;

    /** Resolved Bukkit palette. Built lazily, then reused for the whole restore. */
    private volatile BlockData[] palette;
    /** True when the matching palette entry is air (skip-air fast path). */
    private volatile boolean[] airFlags;
    private volatile @Nullable UniformSections uniformSections;

    public Snapshot(final int sizeX, final int sizeY, final int sizeZ,
                    final long createdAt,
                    @NotNull final String[] uniqueBlockData,
                    @NotNull final int[] blockDataIds,
                    @NotNull final Map<Integer, byte[]> tileEntities,
                    @NotNull final EntityPayload[] entities) {
        this(sizeX, sizeY, sizeZ, createdAt, uniqueBlockData, blockDataIds, tileEntities, entities, null);
    }

    Snapshot(final int sizeX, final int sizeY, final int sizeZ, final long createdAt,
             @NotNull final String[] uniqueBlockData, @NotNull final int[] blockDataIds,
             @NotNull final Map<Integer, byte[]> tileEntities, @NotNull final EntityPayload[] entities,
             @Nullable final Origin origin) {
        this.sizeX = sizeX;
        this.sizeY = sizeY;
        this.sizeZ = sizeZ;
        this.createdAt = createdAt;
        this.origin = origin;
        this.uniqueBlockData = uniqueBlockData;
        this.blockDataIds = blockDataIds;
        this.tileEntities = tileEntities;
        this.entities = entities;
    }

    public int sizeX() { return sizeX; }
    public int sizeY() { return sizeY; }
    public int sizeZ() { return sizeZ; }
    public long createdAt() { return createdAt; }
    @Nullable Origin origin() { return origin; }
    public @NotNull String[] uniqueBlockData() { return uniqueBlockData; }
    public @NotNull int[] blockDataIds() { return blockDataIds; }
    public @NotNull Map<Integer, byte[]> tileEntities() { return tileEntities; }
    public @NotNull EntityPayload[] entities() { return entities; }

    public int blockCount() {
        return sizeX * sizeY * sizeZ;
    }

    public record EntityPayload(@NotNull String type, double x, double y, double z,
                                float yaw, float pitch, byte @NotNull [] payload) {
    }

    record Origin(@NotNull java.util.UUID worldId, int x, int y, int z) {}

    public int flatIndex(final int rx, final int ry, final int rz) {
        return rx + sizeX * (rz + sizeZ * ry);
    }

    public int flatIndex(final int absoluteX, final int absoluteY, final int absoluteZ,
                         final int originX, final int originY, final int originZ) {
        final int rx = absoluteX - originX;
        final int ry = absoluteY - originY;
        final int rz = absoluteZ - originZ;
        if (rx < 0 || ry < 0 || rz < 0 || rx >= sizeX || ry >= sizeY || rz >= sizeZ) {
            return -1;
        }
        return flatIndex(rx, ry, rz);
    }

    public @Nullable String blockDataString(final int flatIndex) {
        if (flatIndex < 0 || flatIndex >= blockDataIds.length) {
            return null;
        }
        final int id = blockDataIds[flatIndex];
        if (id < 0 || id >= uniqueBlockData.length) {
            return null;
        }
        return uniqueBlockData[id];
    }

    /**
     * Parse palette strings once. Safe to call from any thread; subsequent
     * calls are no-ops.
     */
    public void resolvePalette() {
        if (palette != null) {
            return;
        }
        synchronized (this) {
            if (palette != null) {
                return;
            }
            final BlockData[] pal = new BlockData[uniqueBlockData.length];
            final boolean[] air = new boolean[uniqueBlockData.length];
            for (int i = 0; i < uniqueBlockData.length; i++) {
                try {
                    pal[i] = Bukkit.createBlockData(uniqueBlockData[i]);
                    air[i] = pal[i].getMaterial().isAir();
                } catch (final IllegalArgumentException e) {
                    throw new IllegalArgumentException("Unsupported snapshot block state at palette index "
                            + i + ": " + uniqueBlockData[i], e);
                }
            }
            this.airFlags = air;
            this.palette = pal;
        }
    }

    public @NotNull BlockData[] palette() {
        resolvePalette();
        return palette;
    }

    public boolean @NotNull [] airFlags() {
        resolvePalette();
        return airFlags;
    }

    public @Nullable UniformSections uniformSections(final int x, final int y, final int z) {
        final UniformSections prepared = uniformSections;
        return prepared != null && prepared.appliesTo(x, y, z) ? prepared : null;
    }

    void prepareUniformSections(final int x, final int y, final int z) {
        if (uniformSections(x, y, z) == null) uniformSections = UniformSections.prepare(this, x, y, z);
    }

    public void validateForRestore(final int originX, final int originY, final int originZ,
                                   final com.dravorax.arenaregendx.arena.ExclusionIndex exclusions) {
        final BlockData[] states = palette();
        final boolean[] needsTile = new boolean[states.length];
        for (int i = 0; i < states.length; i++) {
            needsTile[i] = states[i].createBlockState() instanceof TileState;
        }
        for (int i = 0; i < blockDataIds.length; i++) {
            final int id = blockDataIds[i];
            if (id < 0 || id >= states.length) {
                throw new IllegalArgumentException("Invalid palette index " + id + " at voxel " + i);
            }
            if (needsTile[id] && !tileEntities.containsKey(i)) {
                final int x = originX + i % sizeX;
                final int y = originY + i / sizeX / sizeZ;
                final int z = originZ + i / sizeX % sizeZ;
                if (!exclusions.contains(x, y, z)) {
                    throw new IllegalArgumentException("Snapshot is missing tile data at " + x + "," + y + "," + z
                            + ". Capture a new snapshot from a known-good arena.");
                }
            }
        }
        for (final EntityPayload entity : entities) {
            if (!(entity.x() >= originX && entity.x() < (long) originX + sizeX
                    && entity.y() >= originY && entity.y() < (long) originY + sizeY
                    && entity.z() >= originZ && entity.z() < (long) originZ + sizeZ)) {
                throw new IllegalArgumentException("Snapshot has a decorative entity outside the arena bounds");
            }
        }
    }

    public @Nullable BlockData blockData(final int flatIndex) {
        if (flatIndex < 0 || flatIndex >= blockDataIds.length) {
            return null;
        }
        final BlockData[] pal = palette();
        final int id = blockDataIds[flatIndex];
        if (id < 0 || id >= pal.length) {
            return null;
        }
        return pal[id];
    }
}
