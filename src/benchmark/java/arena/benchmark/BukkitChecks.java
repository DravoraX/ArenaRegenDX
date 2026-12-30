package arena.benchmark;

import com.dravorax.arenaregendx.ArenaRegenDXPlugin;
import com.dravorax.arenaregendx.api.ArenaRegenAPI;
import com.dravorax.arenaregendx.regen.RegenMode;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Chest;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

/** Disposable world only. Exercises native Bukkit fallback APIs on Spigot and CraftBukkit. */
final class BukkitChecks {
    private BukkitChecks() {}

    static void run(Plugin plugin) {
        var world = Bukkit.getWorlds().getFirst();
        var api = ArenaRegenAPI.get();
        var name = "bukkit_" + System.currentTimeMillis();
        var min = new Location(world, -16, 80, -16);
        var max = new Location(world, 15, 95, 15);
        var chest = min.getBlock();
        var stone = max.getBlock();
        chest.setType(Material.CHEST, false);
        stone.setType(Material.STONE, false);
        var prize = new ItemStack(Material.DIAMOND, 7);
        var meta = prize.getItemMeta();
        meta.setDisplayName("Saved prize");
        prize.setItemMeta(meta);
        ((Chest) chest.getState()).getBlockInventory().setItem(0, prize);
        var at = min.clone().add(1.5, 1, 0.5);
        var display = world.spawn(at, ItemDisplay.class);
        display.setItemStack(prize);
        var main = (java.util.concurrent.Executor) work -> Bukkit.getScheduler().runTask(plugin, work);
        api.createArena(name, world, min, max)
                .thenCompose(arena -> api.saveSnapshot(name))
                .thenComposeAsync(saved -> {
                    ArenaRegenDXPlugin.getInstance().snapshotManager().clearCache();
                    ((Chest) chest.getState()).getBlockInventory().clear();
                    stone.setType(Material.GLASS, false);
                    display.remove();
                    return api.regen(name, RegenMode.INSTANT, true);
                }, main).thenAcceptAsync(task -> {
                    if (task.blocksApplied() != 2 || task.blocksSkipped() != 16382 || stone.getType() != Material.STONE) {
                        throw new AssertionError("Applied " + task.blocksApplied() + ", skipped "
                                + task.blocksSkipped() + ", last block " + stone.getType());
                    }
                    var stored = ((Chest) chest.getState()).getBlockInventory().getItem(0);
                    if (!prize.equals(stored)) throw new AssertionError("Wrong container item: " + stored);
                    var items = java.util.Arrays.stream(at.getChunk().getEntities())
                            .filter(ItemDisplay.class::isInstance).map(ItemDisplay.class::cast)
                            .map(ItemDisplay::getItemStack).toList();
                    if (!items.equals(java.util.List.of(prize))) throw new AssertionError("Wrong displayed items: " + items);
                    plugin.getLogger().info("BUKKIT_CHECKS_PASSED");
                }, main).whenComplete((unused, error) -> {
                    if (error != null) plugin.getLogger().log(java.util.logging.Level.SEVERE, "Bukkit checks failed", error);
                    plugin.getLogger().info("AUDIT_FIXTURE_DONE");
                });
    }
}
