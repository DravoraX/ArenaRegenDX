package arena.benchmark;

import com.dravorax.arenaregendx.ArenaRegenDXPlugin;
import com.dravorax.arenaregendx.api.ArenaRegenAPI;
import com.dravorax.arenaregendx.arena.ExclusionZone;
import com.dravorax.arenaregendx.regen.RegenMode;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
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
            new Scenario("match", 1408, 64, 20, 127), new Scenario("warzone", 1792, 96, 24, 3));
    private World world;
    private ArenaRegenAPI api;
    private ArenaRegenDXPlugin target;
    private final String suffix = Long.toString(System.currentTimeMillis());

    @Override public void onEnable() {
        Bukkit.getGlobalRegionScheduler().runDelayed(this, task -> {
            world = Bukkit.getWorlds().getFirst();
            api = ArenaRegenAPI.get();
            target = ArenaRegenDXPlugin.getInstance();
            scenario(0);
        }, 80);
    }

    private void scenario(int index) {
        if (index >= scenarios.size()) {
            getLogger().info("AUDIT_FIXTURE_DONE");
            return;
        }
        Scenario s = scenarios.get(index);
        getLogger().info("BENCH_SCENARIO " + s.name + " blocks=" + (s.width * s.width * s.height));
        withChunks(s, chunk -> {
            chunk.addPluginChunkTicket(this);
            forBlocks(s, chunk, (x, y, z, material) -> world.getBlockAt(x, y, z).setType(material, false));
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
        boolean cold = attempt > WARM_RUNS;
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
        boolean cold = attempt > WARM_RUNS;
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
        api.regen(arena, RegenMode.INSTANT, false).whenComplete((result, error) -> {
            double millis = (System.nanoTime() - start) / 1_000_000.0;
            timer.cancel();
            if (error != null) {
                failed(error);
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
                        s.name, attempt == 0 ? "warmup" : cold ? "cold" : "warm", attempt, millis,
                        percentile(values, 0.95), percentile(values, 1), values.length, loaded,
                        (s.width / 16) * (s.width / 16), result.blocksApplied(), result.blocksSkipped(), sectionSkips(result)));
                Bukkit.getGlobalRegionScheduler().runDelayed(this, task -> {
                    if (attempt < WARM_RUNS + COLD_RUNS) run(s, arena, attempt + 1, next);
                    else next.run();
                }, 12);
            }).exceptionally(this::failed);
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
        for (int from = 0; from < side * side; from += 8) {
            final int start = from;
            final int end = Math.min(side * side, start + 8);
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
