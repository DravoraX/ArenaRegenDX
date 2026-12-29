package com.dravorax.arenaregendx.arena;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Random;

public final class ArenaIndexTest {
    private ArenaIndexTest() {}

    public static void main(String[] args) {
        final var index = new ArenaIndex();
        final var arenas = new ArrayList<Arena>();
        final var rng = new Random(4189);
        for (int i = 0; i < 300; i++) {
            final var arena = new Arena("test" + i, "world" + (i % 2),
                    rng.nextInt(-1000, 1000), -10, rng.nextInt(-1000, 1000),
                    i % 50 == 0 ? 50_000 : rng.nextInt(1, 400), 45, rng.nextInt(1, 400),
                    0, 0, 0, 0, ArenaStatus.READY, 0, false, false, 0, 0, 0, 0, 0);
            arenas.add(arena);
            index.update(arena, true);
        }
        for (int i = 0; i < 10_000; i++) {
            final int x = rng.nextInt(-1200, 1200), y = rng.nextInt(-20, 60), z = rng.nextInt(-1200, 1200);
            final String world = "world" + (i % 2);
            if (i % 35 == 0) index.update(arenas.removeFirst(), false);
            final var expected = new HashSet<Arena>();
            for (final Arena arena : arenas) {
                if (world.equals(arena.worldName()) && arena.contains(x, y, z)) expected.add(arena);
            }
            final var actual = index.find(world, x, y, z);
            if (actual.size() != expected.size() || !expected.containsAll(actual)) throw new AssertionError("Index mismatch");
        }
        final var tracker = new ChangeTracker();
        final var arena = arenas.getLast();
        tracker.bind((world, x, y, z) -> java.util.List.of(arena));
        tracker.setFullThreshold(0.05);
        tracker.mark("world", -1, -64, -30000000);
        final long packed = tracker.snapshotForRestore(arena).getFirst();
        if (ChangeTracker.unpackX(packed) != -1 || ChangeTracker.unpackY(packed) != -64
                || ChangeTracker.unpackZ(packed) != -30000000) throw new AssertionError("Broken coordinate round-trip");
        for (int i = 0; i < 70_000; i++) tracker.mark("world", i, 0, 0);
        tracker.setFullThreshold(1.0);
        if (tracker.snapshotForRestore(arena) != null) throw new AssertionError("Incomplete tracking reused");
        tracker.setEnabled(false);
        if (tracker.dirtyCount(arena.name()) != 0) throw new AssertionError("Tracking retained after disable");
        System.out.println("Arena lookup, removal and tracking checks passed.");
    }
}
