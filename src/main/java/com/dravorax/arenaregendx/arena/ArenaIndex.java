package com.dravorax.arenaregendx.arena;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Coarse world grid for frequent event lookups. Bound the index cost of long, thin arenas. */
final class ArenaIndex {
    private static final int SHIFT = 7;
    private static final int MAX_CELLS = 256;
    private record Cell(String world, int x, int z) {}

    private final Map<Cell, List<Arena>> cells = new ConcurrentHashMap<>();
    private final Map<String, List<Arena>> large = new ConcurrentHashMap<>();

    void update(final Arena arena, final boolean add) {
        final int x0 = arena.originX() >> SHIFT, z0 = arena.originZ() >> SHIFT;
        final int x1 = (arena.originX() + arena.sizeX() - 1) >> SHIFT;
        final int z1 = (arena.originZ() + arena.sizeZ() - 1) >> SHIFT;
        if ((long) (x1 - x0 + 1) * (z1 - z0 + 1) > MAX_CELLS) {
            large.compute(arena.worldName(), (key, old) -> changed(old, arena, add));
            return;
        }
        for (int z = z0; z <= z1; z++) {
            for (int x = x0; x <= x1; x++) {
                cells.compute(new Cell(arena.worldName(), x, z), (key, old) -> changed(old, arena, add));
            }
        }
    }

    private static List<Arena> changed(final List<Arena> old, final Arena arena, final boolean add) {
        final List<Arena> next = old == null ? new ArrayList<>() : new ArrayList<>(old);
        if (add) next.add(arena);
        else next.remove(arena);
        return next.isEmpty() ? null : List.copyOf(next);
    }

    List<Arena> find(final String world, final int x, final int y, final int z) {
        final var local = cells.get(new Cell(world, x >> SHIFT, z >> SHIFT));
        final var wide = large.get(world);
        if (local == null && wide == null) return List.of();
        final var matches = new ArrayList<Arena>(1);
        if (local != null) for (final Arena arena : local) if (arena.contains(x, y, z)) matches.add(arena);
        if (wide != null) for (final Arena arena : wide) if (arena.contains(x, y, z)) matches.add(arena);
        return matches;
    }
}
