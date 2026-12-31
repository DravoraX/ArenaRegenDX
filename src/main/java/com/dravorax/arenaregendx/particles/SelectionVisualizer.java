/*
 * ArenaRegenDX - High-performance arena regeneration
 * Copyright (C) 2026 DravoraX. All rights reserved.
 * Licensed exclusively to DravoraX.
 */

package com.dravorax.arenaregendx.particles;

import com.dravorax.arenaregendx.ArenaRegenDXPlugin;
import com.dravorax.arenaregendx.arena.Arena;
import com.dravorax.arenaregendx.arena.ExclusionZone;
import com.dravorax.arenaregendx.arena.Selection;
import com.dravorax.arenaregendx.config.ConfigManager;
import com.dravorax.arenaregendx.config.Settings;
import com.dravorax.arenaregendx.scheduler.SchedulerAdapter;
import com.dravorax.arenaregendx.scheduler.TaskHandle;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;

import java.util.HashSet;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Private wand and arena outlines. The solid arena and dashed exclusions have separate packet budgets. */
public final class SelectionVisualizer {
    private static final Particle.DustOptions FIRST = dust(114, 241, 193, 1.32f);
    private static final Particle.DustOptions SECOND = dust(121, 227, 255, 1.32f);
    private static final Particle.DustOptions ARENA = dust(189, 169, 255, 1.08f);
    private static final Particle.DustOptions HIGHLIGHT = dust(234, 243, 255, 1.16f);
    private static final Particle.DustOptions PROTECTED = dust(255, 131, 153, 1.18f);
    private static final Particle.DustOptions GLINT = dust(143, 213, 255, 1.12f);
    private static final int BASE_LIMIT = 288;
    private static final int PROTECTED_LIMIT = 288;
    private static final long PREVIEW_MILLIS = 45_000L;

    private final ArenaRegenDXPlugin plugin;
    private final SchedulerAdapter scheduler;
    private final ConfigManager configManager;
    private final Map<UUID, Selection> active = new ConcurrentHashMap<>();
    private final Map<UUID, Preview> previews = new ConcurrentHashMap<>();
    private volatile TaskHandle refreshTask;
    private int animationFrame;

    public SelectionVisualizer(@NotNull final ArenaRegenDXPlugin plugin,
                               @NotNull final SchedulerAdapter scheduler,
                               @NotNull final ConfigManager configManager) {
        this.plugin = plugin;
        this.scheduler = scheduler;
        this.configManager = configManager;
    }

    public synchronized void start() {
        if (refreshTask != null || !configManager.particles().enabled) return;
        final long period = Math.max(4L, configManager.particles().refreshIntervalTicks);
        refreshTask = scheduler.runGlobalRepeating(this::refreshAll, period, period);
    }

    public synchronized void restart() {
        stopRefresh();
        if (!configManager.particles().enabled) previews.clear();
        start();
    }

    public void showSelection(@NotNull final Player player, @NotNull final Selection selection) {
        active.put(player.getUniqueId(), selection);
        if (refreshTask == null) start();
    }

    public void clearSelections() { active.clear(); }

    public void hideSelection(@NotNull final Player player) {
        active.remove(player.getUniqueId());
    }

    public void showArenaPreview(@NotNull final Player player, @NotNull final Arena arena) {
        if (!configManager.particles().enabled) return;
        previews.put(player.getUniqueId(), new Preview(arena, System.currentTimeMillis() + PREVIEW_MILLIS));
        if (refreshTask == null) start();
    }

    public void hidePreview(@NotNull final Player player) {
        previews.remove(player.getUniqueId());
    }

    private void refreshAll() {
        if (active.isEmpty() && previews.isEmpty()) return;
        final Settings.ParticleSettings settings = configManager.particles();
        if (!settings.enabled) return;
        final int frame = settings.animatedBorders ? animationFrame++ & 31 : -1;
        final long now = System.currentTimeMillis();
        final var viewers = new HashSet<>(active.keySet());
        viewers.addAll(previews.keySet());
        for (final UUID uuid : viewers) {
            final Player player = plugin.getServer().getPlayer(uuid);
            if (player == null) {
                active.remove(uuid);
                previews.remove(uuid);
                continue;
            }
            scheduler.runAtEntity(player, () -> draw(player, uuid, settings, frame, now));
        }
    }

    private void draw(final Player player, final UUID uuid, final Settings.ParticleSettings settings,
                      final int frame, final long now) {
        final View view = new View(player, player.getEyeLocation(), settings.viewDistanceBlocks, settings.borderDensity, frame);
        final Selection selection = active.containsKey(uuid) ? plugin.selectionManager().getSelection(player) : null;
        if (selection != null) {
            final Budget base = new Budget(BASE_LIMIT);
            corner(view, selection.pos1, FIRST, false, base);
            corner(view, selection.pos2, SECOND, true, base);
            if (selection.isComplete()) {
                final Location min = selection.min(), max = selection.max();
                if (min != null && max != null && player.getWorld().equals(min.getWorld())) {
                    box(view, min.getBlockX(), min.getBlockY(), min.getBlockZ(),
                            max.getBlockX() + 1, max.getBlockY() + 1, max.getBlockZ() + 1, false, base);
                }
            }
        }
        preview(view, uuid, now);
    }

    private void preview(final View view, final UUID uuid, final long now) {
        final Preview preview = previews.get(uuid);
        if (preview == null) return;
        if (now >= preview.until() || plugin.arenaManager().getArena(preview.arena().name()) != preview.arena()) {
            previews.remove(uuid, preview);
            return;
        }
        final Arena arena = preview.arena();
        if (!view.player.getWorld().getName().equals(arena.worldName())) return;
        box(view, arena.originX(), arena.originY(), arena.originZ(),
                arena.originX() + arena.sizeX(), arena.originY() + arena.sizeY(), arena.originZ() + arena.sizeZ(),
                false, new Budget(BASE_LIMIT));
        final Budget protectedBudget = new Budget(PROTECTED_LIMIT);
        for (final ExclusionZone zone : arena.exclusions()) {
            if (protectedBudget.empty()) break;
            switch (zone.shape()) {
                case CUBOID -> box(view, zone.minX(), zone.minY(), zone.minZ(),
                        (double) zone.maxX() + 1, (double) zone.maxY() + 1, (double) zone.maxZ() + 1, true, protectedBudget);
                case CYLINDER -> cylinder(view, zone, protectedBudget);
                case SPHERE -> {
                    for (int axis = 0; axis < 3; axis++) {
                        ring(view, zone.cx(), zone.cy(), zone.cz(), zone.radius(), axis, protectedBudget);
                    }
                }
            }
        }
    }

    private static void corner(final View view, final Location corner, final Particle.DustOptions color,
                               final boolean twoStripes, final Budget budget) {
        if (corner == null || !view.player.getWorld().equals(corner.getWorld())) return;
        final double x = corner.getBlockX() + 0.5, y = corner.getBlockY(), z = corner.getBlockZ() + 0.5;
        for (int i = 0; i <= 7; i++) view.point(color, x, y + 0.2 + i * 0.22, z, budget);
        cross(view, color, x, y + 1.35, z, budget);
        if (twoStripes) cross(view, color, x, y + 1.67, z, budget);
    }

    private static void cross(final View view, final Particle.DustOptions color,
                              final double x, final double y, final double z, final Budget budget) {
        view.point(color, x - 0.28, y, z, budget);
        view.point(color, x + 0.28, y, z, budget);
        view.point(color, x, y, z - 0.28, budget);
        view.point(color, x, y, z + 0.28, budget);
    }

    private static void box(final View view, final double x0, final double y0, final double z0,
                            final double x1, final double y1, final double z1, final boolean dashed,
                            final Budget budget) {
        final double step = Math.max(0.44, Math.min(1.6, 12.0 / Math.max(6, view.density)));
        // A viewer beside a tall wall can be far from every edge. Draw the actual
        // perimeter at their height as well as the top, bottom and vertical edges.
        final double waist = view.eye.getY() - 0.8;
        final double[] levels = waist > y0 + 1 && waist < y1 - 1
                ? new double[]{waist, y0, y1} : new double[]{y0, y1};
        final var edges = new ArrayList<Edge>(16);
        for (final double y : levels) {
            view.clip(edges, x0, y, z0, x1, y, z0);
            view.clip(edges, x0, y, z1, x1, y, z1);
            view.clip(edges, x0, y, z0, x0, y, z1);
            view.clip(edges, x1, y, z0, x1, y, z1);
        }
        for (final double x : new double[]{x0, x1}) {
            for (final double z : new double[]{z0, z1}) {
                view.clip(edges, x, y0, z, x, y1, z);
            }
        }
        drawEdges(view, edges, step, dashed, budget);
    }

    private static void drawEdges(final View view, final ArrayList<Edge> edges, final double step,
                                  final boolean dashed, final Budget budget) {
        if (edges.isEmpty() || budget.empty()) return;
        double total = 0;
        for (final Edge edge : edges) total += edge.length;
        // Spread points over all visible edges instead of exhausting the budget on the first one.
        final double spacing = Math.max(step, total / Math.max(1, budget.left - edges.size() * 2));
        for (final Edge edge : edges) {
            final int steps = Math.max(1, (int) Math.ceil(edge.length / spacing));
            for (int i = 0; i <= steps && !budget.empty(); i++) {
                if (dashed && i % 7 >= 4) continue;
                // Animate within the existing packet budget, with an ice-blue trail.
                final int phase = (view.frame - i) & 31;
                final Particle.DustOptions color = dashed ? PROTECTED : view.frame < 0 ? ARENA
                        : phase < 2 ? HIGHLIGHT : phase < 6 ? GLINT : ARENA;
                final double t = edge.length * i / steps;
                view.point(color, edge.x + edge.dx * t, edge.y + edge.dy * t, edge.z + edge.dz * t, budget);
            }
        }
    }

    private record Edge(double x, double y, double z, double dx, double dy, double dz, double length) {}

    private static void cylinder(final View view, final ExclusionZone zone, final Budget budget) {
        final double bottom = zone.minY(), top = (double) zone.maxY() + 1;
        final var edges = new ArrayList<Edge>(4);
        final double waist = view.eye.getY() - 0.8;
        if (waist > bottom + 1 && waist < top - 1) ring(view, zone.cx(), waist, zone.cz(), zone.radius(), 0, budget);
        ring(view, zone.cx(), bottom, zone.cz(), zone.radius(), 0, budget);
        ring(view, zone.cx(), top, zone.cz(), zone.radius(), 0, budget);
        for (int i = 0; i < 4; i++) {
            final double angle = i * Math.PI / 2;
            final double x = zone.cx() + Math.cos(angle) * zone.radius();
            final double z = zone.cz() + Math.sin(angle) * zone.radius();
            view.clip(edges, x, bottom, z, x, top, z);
        }
        drawEdges(view, edges, 0.75, true, budget);
    }

    private static void ring(final View view, final double x, final double y, final double z,
                             final double radius, final int axis, final Budget budget) {
        final int dots = Math.max(16, Math.min(112, (int) Math.ceil(radius * Math.PI * 2 / 0.65)));
        for (int i = 0; i < dots && !budget.empty(); i++) {
            if (i % 7 >= 4) continue;
            final double angle = i * Math.PI * 2 / dots;
            final double u = Math.cos(angle) * radius;
            final double v = Math.sin(angle) * radius;
            view.point(PROTECTED, x + (axis == 2 ? 0 : u), y + (axis == 0 ? 0 : v),
                    z + (axis == 2 ? u : axis == 0 ? v : 0), budget);
        }
    }

    public synchronized void shutdown() {
        stopRefresh();
        active.clear();
        previews.clear();
    }

    private void stopRefresh() {
        if (refreshTask != null) {
            refreshTask.cancel();
            refreshTask = null;
        }
    }

    private static Particle.DustOptions dust(final int red, final int green, final int blue, final float size) {
        return new Particle.DustOptions(Color.fromRGB(red, green, blue), size);
    }

    private record Preview(Arena arena, long until) {}

    private static final class Budget {
        private int left;
        Budget(final int limit) { left = limit; }
        boolean empty() { return left == 0; }
    }

    private record View(Player player, Location eye, double distance, int density, int frame) {
        void clip(final ArrayList<Edge> edges, final double x, final double y, final double z,
                  final double toX, final double toY, final double toZ) {
            final double dx = toX - x, dy = toY - y, dz = toZ - z;
            final double length = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (length == 0) return;
            final double ux = dx / length, uy = dy / length, uz = dz / length;
            final double ex = eye.getX() - x, ey = eye.getY() - y, ez = eye.getZ() - z;
            final double along = ex * ux + ey * uy + ez * uz;
            final double reachSquared = distance * distance - (ex * ex + ey * ey + ez * ez - along * along);
            if (reachSquared <= 0) return;
            final double reach = Math.sqrt(reachSquared);
            final double first = Math.max(0, along - reach);
            final double last = Math.min(length, along + reach);
            if (first < last) edges.add(new Edge(x + ux * first, y + uy * first, z + uz * first,
                    ux, uy, uz, last - first));
        }

        void point(final Particle.DustOptions color, final double x, final double y, final double z, final Budget budget) {
            if (budget.empty()) return;
            final double dx = x - eye.getX(), dy = y - eye.getY(), dz = z - eye.getZ();
            if (dx * dx + dy * dy + dz * dz > distance * distance) return;
            budget.left--;
            player.spawnParticle(Particle.DUST, x, y, z, 1, 0, 0, 0, 0, color, true);
        }
    }
}
