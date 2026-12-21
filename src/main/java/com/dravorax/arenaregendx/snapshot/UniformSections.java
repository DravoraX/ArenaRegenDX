package com.dravorax.arenaregendx.snapshot;

import org.jetbrains.annotations.Nullable;

import java.util.Arrays;

/** Palette IDs for uniform intersections between an arena and native chunk sections. */
public final class UniformSections {
    private static final int MAX_SECTIONS = 65_536;
    private final int x, y, z;
    private final int columns, levels;
    private final int[] uniform;

    private UniformSections(final int x, final int y, final int z, final int columns, final int levels,
                            final int[] uniform) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.columns = columns;
        this.levels = levels;
        this.uniform = uniform;
    }

    static @Nullable UniformSections prepare(final Snapshot snapshot, final int x, final int y, final int z) {
        final int maxX = x + snapshot.sizeX() - 1;
        final int maxY = y + snapshot.sizeY() - 1;
        final int maxZ = z + snapshot.sizeZ() - 1;
        final int columns = (maxX >> 4) - (x >> 4) + 1;
        final int rows = (maxZ >> 4) - (z >> 4) + 1;
        final int levels = (maxY >> 4) - (y >> 4) + 1;
        final long count = (long) columns * rows * levels;
        if (count <= 0 || count > MAX_SECTIONS) return null;
        final int[] sectionIds = new int[(int) count];
        Arrays.fill(sectionIds, -1);
        final var layout = new UniformSections(x, y, z, columns, levels, sectionIds);
        final int[] blocks = snapshot.blockDataIds();
        for (int cz = z >> 4; cz <= (maxZ >> 4); cz++) {
            final int fromZ = Math.max(z, cz << 4), toZ = Math.min(maxZ, (cz << 4) + 15);
            for (int cx = x >> 4; cx <= (maxX >> 4); cx++) {
                final int fromX = Math.max(x, cx << 4), toX = Math.min(maxX, (cx << 4) + 15);
                for (int sy = y >> 4; sy <= (maxY >> 4); sy++) {
                    final int fromY = Math.max(y, sy << 4), toY = Math.min(maxY, (sy << 4) + 15);
                    final int expected = blocks[snapshot.flatIndex(fromX - x, fromY - y, fromZ - z)];
                    boolean matches = true;
                    check: for (int by = fromY; by <= toY; by++) {
                        for (int bz = fromZ; bz <= toZ; bz++) {
                            final int first = snapshot.flatIndex(fromX - x, by - y, bz - z);
                            for (int i = first; i < first + toX - fromX + 1; i++) {
                                if (blocks[i] != expected) {
                                    matches = false;
                                    break check;
                                }
                            }
                        }
                    }
                    if (matches) sectionIds[layout.index(cx, sy, cz)] = expected;
                }
            }
        }
        for (final int flat : snapshot.tileEntities().keySet()) {
            final int bx = x + flat % snapshot.sizeX();
            final int by = y + flat / snapshot.sizeX() / snapshot.sizeZ();
            final int bz = z + flat / snapshot.sizeX() % snapshot.sizeZ();
            sectionIds[layout.index(bx >> 4, by >> 4, bz >> 4)] = -1;
        }
        return layout;
    }

    boolean appliesTo(final int originX, final int originY, final int originZ) {
        return x == originX && y == originY && z == originZ;
    }

    public int paletteId(final int chunkX, final int blockY, final int chunkZ) {
        return uniform[index(chunkX, blockY >> 4, chunkZ)];
    }

    private int index(final int chunkX, final int sectionY, final int chunkZ) {
        return (((chunkZ - (z >> 4)) * columns) + chunkX - (x >> 4)) * levels + sectionY - (y >> 4);
    }
}
