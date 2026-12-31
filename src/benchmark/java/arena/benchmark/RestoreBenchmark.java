package arena.benchmark;

import com.dravorax.arenaregendx.ArenaRegenDXPlugin;
import com.dravorax.arenaregendx.api.ArenaRegenAPI;
import com.dravorax.arenaregendx.arena.ExclusionZone;
import com.dravorax.arenaregendx.regen.RegenMode;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Barrel;
import org.bukkit.block.Chest;
import org.bukkit.entity.TextDisplay;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntFunction;

public final class RestoreBenchmark extends JavaPlugin {
    private static final int Y = 80;
    private static final int Z = 1024;
    private static final int WARM_RUNS = 3;
    private static final int COLD_RUNS = 2;
    private static final String DISPLAY_TEXT = "Arena benchmark";
    private final List<Scenario> scenarios = List.of(new Scenario("duel", 1024, 32, 8, 29),
            new Scenario("match", 1408, 64, 20, 127), new Scenario("warzone", 1792, 96, 24, 3),
            new Scenario("million", 2176, 128, 64, 4093), new Scenario("dense", 2560, 128, 64, 1),
            new Scenario("containers", 2944, 32, 8, 1));
    private World world;
    private ArenaRegenAPI api;
    private ArenaRegenDXPlugin target;
    private final String suffix = Long.toString(System.currentTimeMillis());

    @Override public void onEnable() {
        if (Boolean.getBoolean("ardx.stress")) {
            new FoliaStress(this).start();
            return;
        }
        if (!com.dravorax.arenaregendx.scheduler.ServerAccess.PAPER) {
            Bukkit.getScheduler().runTaskLater(this, () -> BukkitChecks.run(this), 40L);
            return;
        }
        Bukkit.getGlobalRegionScheduler().runDelayed(this, task -> {
            world = Bukkit.getWorlds().getFirst();
            api = ArenaRegenAPI.get();
            target = ArenaRegenDXPlugin.getInstance();
            scenario(0);
        }, 80);
    }

    private void scenario(int index) {
        if (index >= scenarios.size()) {
            queueChecks();
            return;
        }
        Scenario s = scenarios.get(index);
        getLogger().info("BENCH_SCENARIO " + s.name + " blocks=" + (s.width * s.width * s.height));
        withChunks(s, chunk -> {
            chunk.addPluginChunkTicket(this);
            forBlocks(s, chunk, (x, y, z, material) -> {
                var block = world.getBlockAt(x, y, z);
                block.setType(material, false);
                if (material == Material.BARREL) {
                    ((Barrel) block.getState()).getInventory().setItem(0, new ItemStack(Material.GOLD_INGOT, 1 + (z & 15)));
                }
            });
            if (chunk.getX() == s.x >> 4 && chunk.getZ() == Z >> 4) {
                chest(s).getBlockInventory().setItem(0, new ItemStack(Material.DIAMOND, 7));
                world.spawn(at(s.x + 2.5, Y + 1, Z + 0.5), TextDisplay.class,
                        display -> display.setText(DISPLAY_TEXT));
            }
        }).thenCompose(ignored -> api.createArena(s.name + "_" + suffix, world, at(s.x, Y, Z),
                at(s.x + s.width - 1, Y + s.height - 1, Z + s.width - 1)))
          .thenCompose(arena -> api.saveSnapshot(arena.name()).thenApply(metadata -> arena))
          .thenAccept(arena -> {
              var protectedBlock = at(s.x + 3, Y, Z);
              api.addExclusion(arena.name(), ExclusionZone.cuboid("spawn", protectedBlock, protectedBlock));
              run(s, arena.name(), 0, () -> scenario(index + 1));
          }).exceptionally(this::failed);
    }

    private void run(Scenario s, String arena, int attempt, Runnable next) {
        boolean cold = attempt > WARM_RUNS && attempt <= WARM_RUNS + COLD_RUNS;
        withChunks(s, chunk -> {
            chunk.addPluginChunkTicket(this);
            forBlocks(s, chunk, (x, y, z, material) -> {
                if (damaged(s, x, y, z) || protectedBlock(s, x, y, z)) {
                    world.getBlockAt(x, y, z).setType(Material.EMERALD_BLOCK, false);
                }
            });
            if (chunk.getX() == s.x >> 4 && chunk.getZ() == Z >> 4) {
                chest(s).getBlockInventory().clear();
                for (var entity : chunk.getEntities()) {
                    if (entity instanceof TextDisplay display) display.setText("Changed");
                }
            }
            if (cold) {
                chunk.removePluginChunkTicket(this);
                world.unloadChunkRequest(chunk.getX(), chunk.getZ());
            }
        }).thenRun(() -> waitForState(s, cold, 100, () -> measure(s, arena, attempt, next)))
          .exceptionally(this::failed);
    }

    private void waitForState(Scenario s, boolean cold, int ticks, Runnable ready) {
        int loaded = countLoaded(s);
        if (!cold || loaded == 0 || ticks <= 0) {
            ready.run();
            return;
        }
        Bukkit.getGlobalRegionScheduler().runDelayed(this, task -> waitForState(s, true, ticks - 5, ready), 5);
    }

    private void measure(Scenario s, String arena, int attempt, Runnable next) {
        int loaded = countLoaded(s);
        boolean cold = attempt > WARM_RUNS && attempt <= WARM_RUNS + COLD_RUNS;
        List<Double> gaps = new ArrayList<>();
        long[] previous = {0};
        var timer = Bukkit.getRegionScheduler().runAtFixedRate(this, at(s.x, Y, Z), task -> {
            long now = System.nanoTime();
            synchronized (gaps) {
                if (previous[0] != 0) gaps.add((now - previous[0]) / 1_000_000.0);
                previous[0] = now;
            }
        }, 1, 1);
        long start = System.nanoTime();
        final int extra = attempt - WARM_RUNS - COLD_RUNS;
        final RegenMode mode = extra > 0 ? RegenMode.values()[extra] : RegenMode.INSTANT;
        if (cold || extra > 0) target.snapshotManager().clearCache();
        api.regen(arena, mode, extra > 0 || s.damageStride == 1).whenComplete((result, error) -> {
            double millis = (System.nanoTime() - start) / 1_000_000.0;
            timer.cancel();
            if (error != null) {
                failed(error);
                return;
            }
            if (result.blocksApplied() + result.blocksSkipped() + result.blocksExcluded() != result.totalBlocks()
                    || result.blocksExcluded() != 1 || !result.isDone()) {
                failed(new AssertionError("Incorrect restore coverage for " + mode));
                return;
            }
            double[] values;
            synchronized (gaps) {
                values = gaps.stream().mapToDouble(Double::doubleValue).sorted().toArray();
            }
            withChunks(s, chunk -> {
                forBlocks(s, chunk, (x, y, z, material) -> {
                    Material expected = protectedBlock(s, x, y, z) ? Material.EMERALD_BLOCK : material;
                    Material actual = world.getBlockAt(x, y, z).getType();
                    if (expected == Material.BARREL && actual == expected) {
                        var item = ((Barrel) world.getBlockAt(x, y, z).getState()).getInventory().getItem(0);
                        if (item == null || item.getType() != Material.GOLD_INGOT || item.getAmount() != 1 + (z & 15))
                            throw new AssertionError("Barrel contents differ");
                    }
                    if (actual != expected) throw new AssertionError("Expected " + expected + " at " + x + "," + y + "," + z + " but saw " + actual);
                });
                if (chunk.getX() == s.x >> 4 && chunk.getZ() == Z >> 4) {
                    ItemStack item = chest(s).getBlockInventory().getItem(0);
                    if (item == null || item.getType() != Material.DIAMOND || item.getAmount() != 7) throw new AssertionError("Chest contents differ");
                    long matches = Arrays.stream(chunk.getEntities()).filter(entity -> entity instanceof TextDisplay display
                            && DISPLAY_TEXT.equals(display.getText())).count();
                    if (matches != 1) throw new AssertionError("Expected one restored display, got " + matches);
                }
            }).thenRun(() -> {
                getLogger().info(String.format(Locale.ROOT,
                        "BENCH_RESULT %s %s %d %.3f %.3f %.3f %d %d %d %d %d %d",
                        s.name, extra > 0 ? mode.name() : attempt == 0 ? "warmup" : cold ? "cold" : "warm", attempt, millis,
                        percentile(values, 0.95), percentile(values, 1), values.length, loaded,
                        (s.width / 16) * (s.width / 16), result.blocksApplied(), result.blocksSkipped(), sectionSkips(result)));
                Bukkit.getGlobalRegionScheduler().runDelayed(this, task -> {
                    final int last = s.damageStride == 1 ? 2 : WARM_RUNS + COLD_RUNS
                            + (s.name.equals("duel") ? RegenMode.values().length - 1 : 0);
                    if (attempt < last) run(s, arena, attempt + 1, next);
                    else next.run();
                }, 12);
            }).exceptionally(this::failed);
        });
    }

    private void queueChecks() {
        final List<String> names = new ArrayList<>();
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        // Offset, non-square, tall selections exercise partial rows, negative coordinates and section boundaries.
        for (int i = 0; i < 12; i++) {
            final String name = "queue_" + i + "_" + suffix;
            final int x = -513 + 32 * i;
            names.add(name);
            chain = chain.thenCompose(ignored -> api.createArena(name, world, at(x, -20, Z - 3), at(x + 17, 217, Z + 13)))
                    .thenCompose(arena -> {
                        if (arena.asyncRegen()) throw new AssertionError("Automatic reset defaulted to layer mode");
                        return api.saveSnapshot(name);
                    }).thenAccept(metadata -> {});
        }
        chain.thenCompose(ignored -> {
            target.snapshotManager().clearCache();
            final var first = api.regen(names.getFirst(), RegenMode.INSTANT, false);
            final var duplicate = api.regen(names.getFirst(), RegenMode.INSTANT, false);
            if (!duplicate.isCompletedExceptionally()) throw new AssertionError("Duplicate was accepted");
            final var cancelled = api.regen(names.getLast(), RegenMode.INSTANT, false);
            if (!target.regenManager().cancel(names.getLast()) || !cancelled.isCancelled()) {
                throw new AssertionError("Queued cancellation failed");
            }
            return first;
        }).thenCompose(ignored -> cancelActive(names.getFirst()))
          .thenCompose(ignored -> queueRound(names, 0)).thenRun(() -> {
            target.snapshotManager().clearCache();
            getLogger().info("QUEUE_CHECKS_PASSED");
            Bukkit.getGlobalRegionScheduler().runDelayed(this, task -> getLogger().info("AUDIT_FIXTURE_DONE"), 40);
        }).exceptionally(this::failed);
    }

    private CompletableFuture<Void> cancelActive(final String name) {
        final var done = new CompletableFuture<Void>();
        final var running = api.regen(name, RegenMode.LAYER_BY_LAYER, false);
        Bukkit.getGlobalRegionScheduler().runAtFixedRate(this, check -> {
            if (!api.isRegenerating() && !running.isDone()) return;
            check.cancel();
            if (!target.regenManager().cancel(name)) {
                done.completeExceptionally(new AssertionError("Active cancellation failed"));
                return;
            }
            running.whenComplete((result, error) -> {
                if (!running.isCancelled() || target.regenManager().isRegenerating(name)) {
                    done.completeExceptionally(new AssertionError("Cancelled job retained reservation"));
                } else {
                    done.complete(null);
                }
            });
        }, 2, 1);
        return done;
    }

    private CompletableFuture<Void> queueRound(List<String> names, int round) {
        if (round == 3) return CompletableFuture.completedFuture(null);
        final List<CompletableFuture<Void>> results = new ArrayList<>();
        for (final String name : names) {
            results.add(api.regen(name, RegenMode.INSTANT, false).thenAccept(task -> {
                if (task.blocksApplied() != 0 || task.blocksSkipped() != 18 * 238 * 17) {
                    throw new AssertionError("Incorrect coverage in " + name);
                }
            }));
        }
        return CompletableFuture.allOf(results.toArray(CompletableFuture[]::new)).thenCompose(ignored -> {
            if (target.regenManager().activeCount() != 0 || api.queueSize() != 0) throw new AssertionError("Queue did not drain");
            return queueRound(names, round + 1);
        });
    }

    private CompletableFuture<Void> withChunks(Scenario s, java.util.function.Consumer<org.bukkit.Chunk> work) {
        int side = s.width / 16;
        IntFunction<CompletableFuture<Void>> launch = i -> {
            final int cx = (s.x >> 4) + i % side;
            final int cz = (Z >> 4) + i / side;
            return world.getChunkAtAsync(cx, cz, true).thenCompose(chunk -> {
                CompletableFuture<Void> done = new CompletableFuture<>();
                Bukkit.getRegionScheduler().run(this, world, cx, cz, task -> {
                    try { work.accept(world.getChunkAt(cx, cz)); done.complete(null); }
                    catch (Throwable error) { done.completeExceptionally(error); }
                });
                return done;
            });
        };
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        final int batch = s.damageStride == 1 ? 1 : 8;
        for (int from = 0; from < side * side; from += batch) {
            final int start = from;
            final int end = Math.min(side * side, start + batch);
            chain = chain.thenCompose(ignored -> {
                List<CompletableFuture<Void>> jobs = new ArrayList<>();
                for (int i = start; i < end; i++) jobs.add(launch.apply(i));
                return CompletableFuture.allOf(jobs.toArray(CompletableFuture[]::new));
            });
        }
        return chain;
    }

    private int countLoaded(Scenario s) {
        int count = 0;
        for (int x = s.x >> 4; x < (s.x + s.width) >> 4; x++) {
            for (int z = Z >> 4; z < (Z + s.width) >> 4; z++) {
                if (world.isChunkLoaded(x, z)) count++;
            }
        }
        return count;
    }

    private void forBlocks(Scenario s, org.bukkit.Chunk chunk, BlockWork work) {
        for (int y = Y; y < Y + s.height; y++) {
            for (int z = chunk.getZ() << 4; z < (chunk.getZ() << 4) + 16; z++) {
                for (int x = chunk.getX() << 4; x < (chunk.getX() << 4) + 16; x++) {
                    work.apply(x, y, z, expected(s, x, y, z));
                }
            }
        }
    }

    private Material expected(Scenario s, int x, int y, int z) {
        if (x == s.x + 1 && y == Y && z == Z) return Material.CHEST;
        if (s.name.equals("containers") && (x & 15) == 6 && y == Y) return Material.BARREL;
        if (y == Y) return Material.STONE;
        if (y < Y + 5 && (x == s.x || z == Z || x == s.x + s.width - 1 || z == Z + s.width - 1
                || (x & 15) < 3 && (z & 15) < 3)) return Material.OAK_PLANKS;
        return Material.AIR;
    }

    private boolean damaged(Scenario s, int x, int y, int z) {
        if (x == s.x + 1 && y == Y && z == Z) return false;
        return Math.floorMod((x - s.x) * 73 + (y - Y) * 101 + (z - Z) * 149, s.damageStride) == 0;
    }

    private boolean protectedBlock(Scenario s, int x, int y, int z) { return x == s.x + 3 && y == Y && z == Z; }
    private Chest chest(Scenario s) { return (Chest) world.getBlockAt(s.x + 1, Y, Z).getState(); }
    private Location at(double x, double y, double z) { return new Location(world, x, y, z); }
    private static double percentile(double[] values, double p) {
        return values.length == 0 ? 0 : values[Math.max(0, (int) Math.ceil(values.length * p) - 1)];
    }

    private static int sectionSkips(Object task) {
        try { return (int) task.getClass().getMethod("blocksSkippedBySection").invoke(task); }
        catch (NoSuchMethodException baseline) { return 0; }
        catch (ReflectiveOperationException error) { throw new IllegalStateException(error); }
    }

    private Void failed(Throwable error) {
        getLogger().log(java.util.logging.Level.SEVERE, "BENCH_FAILED", error);
        getLogger().info("AUDIT_FIXTURE_DONE");
        return null;
    }

    private record Scenario(String name, int x, int width, int height, int damageStride) {}
    @FunctionalInterface private interface BlockWork { void apply(int x, int y, int z, Material material); }
}
