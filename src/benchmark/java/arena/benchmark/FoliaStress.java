package arena.benchmark;

import com.dravorax.arenaregendx.ArenaRegenDXPlugin;
import com.dravorax.arenaregendx.api.ArenaRegenAPI;
import com.dravorax.arenaregendx.regen.RegenMode;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;

/** Destructive integration fixture for an isolated flat Folia world. */
final class FoliaStress {
    private static final int COUNT = Integer.getInteger("ardx.arenas", 4);
    private static final int SIDE = Integer.getInteger("ardx.side", 128);
    private static final int WIDTH = SIDE / 16, BASE = 64, Z = 1024;
    private static final int VOLUME = SIDE * SIDE * 64;
    private static final int ROUNDS = Integer.getInteger("ardx.rounds", 12);
    private static final boolean WALK = Boolean.getBoolean("ardx.walk");
    private final java.util.Set<java.util.UUID> walkers = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Plugin plugin;
    private World world;
    private ArenaRegenAPI api;
    private final List<Probe> probes = new ArrayList<>();
    private final AtomicInteger peak = new AtomicInteger();
    private volatile boolean measuring;
    private volatile boolean failed;
    private long start;
    private int waits;

    FoliaStress(Plugin plugin) { this.plugin = plugin; }

    private int x(int i) { return 1024 + Integer.getInteger("ardx.spacing", 4096) * i; }
    private String name(int i) { return "load" + i; }
    private Location at(int i) { return new Location(world, x(i) + SIDE / 2 + 0.5, 127, Z + SIDE / 2 + 0.5); }
    private ArenaRegenDXPlugin target() { return ArenaRegenDXPlugin.getInstance(); }

    void start() {
        int spacing = Integer.getInteger("ardx.spacing", 4096);
        if (COUNT < 2 || COUNT > 16 || SIDE < 64 || SIDE > 512 || SIDE % 16 != 0
                || spacing < SIDE || spacing > 100000 || spacing % 16 != 0 || ROUNDS < 2)
            throw new IllegalArgumentException("Bad stress fixture dimensions");
        plugin.getLogger().info("STRESS_LAYOUT " + COUNT + " " + SIDE + " " + spacing + " " + WALK);
        later(30, () -> {
            world = Bukkit.getWorlds().getFirst();
            api = ArenaRegenAPI.get();
            all(i -> chunks(i, 0, 63, Material.STONE, true, false)).thenCompose(v -> {
                CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
                for (int j = 0; j < COUNT; j++) {
                    final int i = j;
                    chain = chain.thenCompose(ignore -> api.createArena(name(i), world,
                            new Location(world, x(i), BASE, Z), new Location(world, x(i)+SIDE-1, BASE+63, Z+SIDE-1)))
                            .thenCompose(a -> api.saveSnapshot(a.name())).thenAccept(meta -> {});
                }
                return chain;
            }).thenRun(() -> later(2, this::connect)).exceptionally(this::fail);
        });
    }

    private CompletableFuture<Void> all(IntFunction<CompletableFuture<Void>> run) {
        var futures = new ArrayList<CompletableFuture<Void>>();
        for (int i = 0; i < COUNT; i++) futures.add(run.apply(i));
        return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new));
    }

    // Setup, damage and verification are deliberately outside all timing windows.
    private CompletableFuture<Void> chunks(int i, int index, int height, Material material, boolean initial, boolean verify) {
        if (index == WIDTH * WIDTH || (height == 0 && !verify)) return CompletableFuture.completedFuture(null);
        int cx = (x(i) >> 4) + index % WIDTH, cz = (Z >> 4) + index / WIDTH;
        var done = new CompletableFuture<Void>();
        world.getChunkAtAsync(cx, cz, true).whenComplete((chunk, error) -> {
            if (error != null) { done.completeExceptionally(error); return; }
            Bukkit.getRegionScheduler().run(plugin, world, cx, cz, t -> {
                try {
                    if (initial) chunk.addPluginChunkTicket(plugin);
                    for (int y = verify ? BASE : BASE + 63 - height; y < BASE + (verify ? 64 : 63); y++) {
                        for (int z = 0; z < 16; z++) for (int dx = 0; dx < 16; dx++) {
                            var block = chunk.getBlock(dx, y, z);
                            if (verify) {
                                if (block.getType() != (y == BASE + 63 ? Material.AIR : material)) throw new AssertionError("Wrong block at " + block.getLocation());
                            } else block.setType(material, false);
                        }
                    }
                    done.complete(null);
                } catch (Throwable e) { done.completeExceptionally(e); }
            });
        });
        return done.thenCompose(v -> chunks(i, index+1, height, material, initial, verify));
    }

    private void connect() {
        if (Bukkit.getOnlinePlayers().size() != 2 * COUNT) {
            if (++waits > 100) throw new AssertionError("Expected two clients per arena");
            later(20, this::connect);
            return;
        }
        var moves = new ArrayList<CompletableFuture<Void>>();
        for (var player : Bukkit.getOnlinePlayers()) {
            int id = Integer.parseInt(player.getName().substring(5));
            int i = id % COUNT;
            var move = new CompletableFuture<Void>();
            moves.add(move);
            player.getScheduler().run(plugin, t -> {
                player.setGameMode(WALK ? GameMode.SURVIVAL : GameMode.SPECTATOR);
                Location destination = at(i);
                if (WALK) {
                    destination.add(0, 0, id < COUNT ? -4 : 4);
                    player.getScheduler().runAtFixedRate(plugin, task -> {
                        var loc = player.getLocation();
                        if (measuring && loc.getY() == 127 && Math.abs(loc.getX() - destination.getX()) > 8)
                            walkers.add(player.getUniqueId());
                    }, null, 10, 10);
                }
                player.teleportAsync(destination).whenComplete((ok, error) -> {
                    if (error != null || !Boolean.TRUE.equals(ok)) move.completeExceptionally(new AssertionError("Teleport", error));
                    else move.complete(null);
                });
            }, () -> move.completeExceptionally(new AssertionError("Client lost")));
        }
        CompletableFuture.allOf(moves.toArray(CompletableFuture[]::new)).thenRun(() -> later(60, this::monitor))
                .exceptionally(this::fail);
    }

    private void monitor() {
        for (int i = 0; i < COUNT; i++) {
            int index = i;
            Bukkit.getRegionScheduler().run(plugin, at(i), t -> {
                int owned = 0;
                for (int j = 0; j < COUNT; j++) if (Bukkit.isOwnedByCurrentRegion(at(j))) owned++;
                plugin.getLogger().info("STRESS_OWNERSHIP " + index + " " + owned);
            });
            Probe probe = new Probe();
            probes.add(probe);
            Bukkit.getRegionScheduler().runAtFixedRate(plugin, at(i), t -> probe.tick(), 1, 1);
        }
        Probe global = new Probe();
        probes.add(global);
        Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, t -> {
            if (failed) { t.cancel(); return; }
            if (Bukkit.getOnlinePlayers().size() != 2 * COUNT) { fail(new AssertionError("Player count changed")); return; }
            global.tick();
            if (measuring) {
                var manager = target().regenManager();
                peak.accumulateAndGet(manager.activeCount() - manager.queueSize(), Math::max);
            }
        }, 1, 1);
        later(20, () -> {
            begin();
            later(160, () -> { end(-1, 0); round(0); });
        });
    }

    private void round(int n) {
        int height = n % 6 == 1 ? 63 : n % 3 == 2 ? 0 : 4;
        all(i -> chunks(i, 0, height, Material.ANDESITE, false, false)).thenRun(() -> later(20, () -> {
            begin();
            all(i -> api.regen(name(i), RegenMode.INSTANT, true).thenAccept(task -> {
                int expected = height * SIDE * SIDE;
                if (task.blocksApplied() != expected || task.blocksSkipped() != VOLUME - expected)
                    throw new AssertionError("Bad coverage " + i + ": " + task.blocksApplied() + "/" + task.blocksSkipped());
                plugin.getLogger().info("STRESS_JOB " + n + " " + i + " " + (System.nanoTime()-start)/1000000);
            })).thenRun(() -> {
                end(n, height);
                if (api.queueSize() != 0 || target().regenManager().activeCount() != 0)
                    throw new AssertionError("Queue retained jobs");
                all(i -> chunks(i, 0, height, Material.STONE, false, true))
                        .thenRun(() -> later(8, () -> next(n))).exceptionally(this::fail);
            }).exceptionally(this::fail);
        })).exceptionally(this::fail);
    }

    private void next(int n) {
        if (n == 0 || n == ROUNDS/2 || n == ROUNDS) {
            target().snapshotManager().clearCache();
            later(20, () -> {
                plugin.getLogger().info("STRESS_HEAP " + n);
                checkpoint(n);
            });
        } else round(n+1);
    }

    private void checkpoint(int n) {
        if (!java.nio.file.Files.exists(java.nio.file.Path.of("resume-" + n))) {
            later(10, () -> checkpoint(n));
        } else if (n == ROUNDS) {
            if (Boolean.getBoolean("ardx.checkCancel")) later(10, this::cancelChecks);
            else plugin.getLogger().info("STRESS_PASSED");
        } else later(60, () -> round(n+1));
    }

    private void cancelChecks() {
        var jobs = new ArrayList<CompletableFuture<?>>();
        for (int i = 0; i < COUNT; i++) jobs.add(api.regen(name(i), RegenMode.INSTANT, true));
        if (!api.regen(name(0), RegenMode.INSTANT, true).isCompletedExceptionally())
            throw new AssertionError("Duplicate reset accepted");
        if (!target().regenManager().cancel(name(COUNT - 1)) || !jobs.getLast().isCancelled())
            throw new AssertionError("Pending cancellation failed");
        later(5, () -> {
            target().regenManager().cancelAll();
            CompletableFuture.allOf(jobs.toArray(CompletableFuture[]::new)).whenComplete((unused, error) ->
                    later(3, () -> {
                        var manager = target().regenManager();
                        if (manager.activeCount() != 0 || manager.queueSize() != 0 || manager.isRegenerating())
                            throw new AssertionError("Cancellation did not drain");
                        api.regen(name(0), RegenMode.INSTANT, true).thenAccept(task -> {
                            if (task.blocksApplied() != 0 || task.blocksSkipped() != VOLUME)
                                throw new AssertionError("Resubmit after cancellation");
                            plugin.getLogger().info("STRESS_CANCEL_PASSED");
                            plugin.getLogger().info("STRESS_PASSED");
                        }).exceptionally(this::fail);
                    }));
        });
    }

    private void begin() {
        for (var p : probes) p.reset();
        peak.set(0);
        start = System.nanoTime();
        measuring = true;
    }

    private void end(int n, int height) {
        long elapsed = (System.nanoTime() - start) / 1000000;
        measuring = false;
        if (WALK) {
            plugin.getLogger().info("STRESS_WALKERS " + n + " " + walkers.size());
            if (n >= 0 && walkers.size() != 2 * COUNT) throw new AssertionError("Missing movement");
        }
        plugin.getLogger().info("STRESS_ROUND " + n + " " + height + " " + elapsed + " " + peak.get());
        for (int i = 0; i < probes.size(); i++) probes.get(i).report(n, i);
    }

    private final class Probe {
        private final List<Long> ticks = new ArrayList<>();
        synchronized void tick() { if (measuring) ticks.add(System.nanoTime()); }
        synchronized void reset() { ticks.clear(); }
        synchronized void report(int round, int region) {
            if (ticks.size() < 2) throw new AssertionError("Missing ticks on " + region);
            double[] gaps = new double[ticks.size()-1];
            double worst = 20;
            for (int i = 1; i < ticks.size(); i++) {
                gaps[i-1] = (ticks.get(i)-ticks.get(i-1))/1e6;
                if (i >= 20) worst = Math.min(worst, 20e9/(ticks.get(i)-ticks.get(i-20)));
            }
            double tps = Math.min(20, gaps.length * 1e9 / (ticks.getLast()-ticks.getFirst()));
            Arrays.sort(gaps);
            plugin.getLogger().info(String.format(Locale.ROOT, "STRESS_TICKS %d %d %d %.3f %.3f %.3f %.3f",
                    round, region, gaps.length, tps, gaps.length < 20 ? -1 : worst,
                    gaps[(int)Math.ceil(.95*gaps.length)-1], gaps[gaps.length-1]));
        }
    }

    private void later(long delay, Runnable action) {
        Bukkit.getGlobalRegionScheduler().runDelayed(plugin, t -> {
            try { if (!failed) action.run(); } catch (Throwable e) { fail(e); }
        }, delay);
    }

    private Void fail(Throwable error) {
        failed = true;
        plugin.getLogger().log(java.util.logging.Level.SEVERE, "STRESS_FAILED", error);
        return null;
    }
}
