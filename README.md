# ArenaRegenDX

Arena snapshot and restore for **Folia, Paper, Spigot and CraftBukkit**, targeting Minecraft **1.21.11 through 26.3**. See the [2.5.0 large-arena tests](stress-2.5/README.md), the [2.4.0 Folia stress test](STRESS.md) and [2.3.0 platform tests](BENCHMARKS.md).

**Author:** DravoraX  
**Version:** 2.5.0

**License:** Licensed exclusively to DravoraX. All rights reserved.

---

## What it does

Capture a cuboid (a duel pit, a whole warzone, a practice map), then restore it after a match with a configurable time budget.

Exclusion zones preserve areas such as a spawn island. Select and create the arena, then select the spawn and run `/ardx exclude add warzone spawn`. A solid lilac outline marks the arena. Dashed coral outlines mark protected areas.

## Quick start

```text
/ardx wand                         get the selection wand
left-click / right-click           pos 1 (mint) and pos 2 (sky blue)
                                   a solid lilac outline shows the selection
/ardx create warzone               snapshot the selection
/ardx wand                         select the spawn in the middle
/ardx exclude add warzone spawn    that volume will never restore
/ardx exclude show warzone         solid lilac = arena, dashed coral = protected
... fight ...
/ardx regen warzone                restore the warzone, leave spawn
```

Sphere around you: `/ardx exclude sphere warzone spawn 16`  
Vertical column: `/ardx exclude cylinder warzone spawn 12`

## Folia concurrency

On Folia, independent instant resets can run together. The default `folia-concurrent-arenas: 4` in `performance.yml` caps concurrent jobs. Set it to 1 to force serial resets. `/ardx status` and the performance menu show running and queued counts. See the [large-arena tests](stress-2.5/README.md) for measured TPS, completion times and heap retention.

- New requests enter in FIFO order. A job at the front can hold up later ones. The driver stages one additional snapshot.
- Concurrent restores require different worlds or at least a 512-block gap on X or Z. Origins already sharing the same Folia region at admission stay serial. Folia can merge and split regions, so each chunk still runs on its owner.
- Jobs with spawn transfers, dirty-only restores, ordered effects and nearby arenas run alone. Paper, Spigot and CraftBukkit run one reset at a time.
- Each active job has a check limit. Concurrent jobs dispatched together share an adaptive time allowance per worker. Chunk loads and individual world calls may overshoot. The estimated total size of snapshots admitted for parallel work is capped at 128 MiB or one eighth of the heap, whichever is smaller. A single larger restore can still run alone.

## Upgrading to 2.5.0

Replace the old plugin JAR while the server is stopped. Keep the snapshots and configuration. Use the Java version required by your server. The 26.3 tests used Java 25.

- Automatic and damage-triggered resets now default to the time-budgeted `INSTANT` mode. This also applies to arenas with the old `async-regen` flag. To keep the layer effect, select it in the arena editor or set `auto-regen-mode: LAYER_BY_LAYER` in the arena entry while the server is stopped.
- `delta-skip: true` in `performance.yml` skips matching blocks by default. Existing explicit overrides are preserved. Check `/ardx status` and the applied, skipped and excluded counts after `/ardx regen`. By default chests and other tiles still refresh their contents even when the block state matches.
- `/ardx preview <arena>` lasts 45 seconds. Approach a wall in the arena world. The overlay follows your height on tall walls, even during wand selection. Check `enabled` and `view-distance-blocks` in `particles.yml` if no border is visible. The default distance is 80 blocks.
- Spigot and CraftBukkit use synchronous chunk loading and Bukkit block operations. Preload arenas for better performance. On plain CraftBukkit, wand coordinates appear in chat and hotbar progress is unavailable. Capture snapshots on the server that will restore them. Paper-specific NBT and item payloads may require Paper or Folia.

## Restore engine

- Pre-parsed BlockData palette (no string parse per block)
- NMS `Level.setBlock` when Paper CraftBukkit is present (Bukkit fallback otherwise)
- Dirty-voxel tracking for diagnostics. Built-in restores check the full arena and skip unchanged block data.
- Resumable block and time budgets for chunk, layer and animated restores
- Folia runs chunk work on the owning region and follows moving players through their entity schedulers
- Queued requests reserve their arena without loading every snapshot
- A spatial index narrows damage and tracking events to nearby arenas in the same world
- Tile entities use snapshot NBT by default, with a Bukkit fallback for supported tile types
- Display entities (item / block / text) plus armor stands, frames, paintings
- Physics off
- `/ardx cancel` during a restore, action-bar progress and one completion message per player
- Exact chunk-section skips when a uniform snapshot section still matches the live world

Reset countdowns and a segmented progress bar appear above the hotbar on supported servers. Players in the arena and the operator who requested a successful restore receive one readiness message. Set `action-bar-progress: false` in `performance.yml` to hide progress.

## Performance settings

New installations use a limit of 65,536 checks per batch and a 6 ms time target in `performance.yml`. Existing files keep their configured limits. To try the higher throughput setting on an older installation, change `max-block-budget` and run `/ardx reload`. A matching native row or uniform section takes one check. On Folia, workers can continue through adjacent loaded chunks owned by the same region within the budget. With the default four workers, one batch can cover up to 96 loaded chunks when time permits. A changed native row can finish up to 16 ordinary writes between time checks. Tile work still checks the deadline after each write. The speed multiplier raises the check limit, while the time target stays capped. Both limits shrink when recent ticks slow down.

Start with `INSTANT` for throughput. It still yields between batches. Choose `LAYER_BY_LAYER` or `ANIMATED` when visual order matters. Capture also yields during tall chunks. On a busy server, lower `max-tick-millis` and measure again with representative players and damage. The time target applies to batches, not the entire server tick. Individual world operations, chunk loading, entity work and garbage collection can take longer. Keep an arena out of play until completion. Cancellation stops further batches and does not roll back completed writes.

The snapshot cache uses an estimated byte limit of 128 MiB or one eighth of the JVM heap, whichever is smaller, and keeps at most 48 entries. Active captures, restores and compression buffers use additional memory.

## Commands

Main command: `/ardx` (aliases: `arenaregendx`, `arenaregen`, `sregen`, `sar`)

| Command | Purpose |
|---------|---------|
| `/ardx wand` | Selection wand (dust overlay) |
| `/ardx create <name> [autoResetSeconds] [mode]` | Create arena + snapshot |
| `/ardx exclude add <arena> <zone>` | Cuboid exclusion from wand |
| `/ardx exclude sphere <arena> <zone> [r]` | Sphere at your feet |
| `/ardx exclude cylinder <arena> <zone> <r>` | Full-height cylinder |
| `/ardx exclude show <arena>` | Dust preview |
| `/ardx regen <name> [mode] [snapshotId]` | Restore the latest or a specific snapshot, preserving exclusions |
| `/ardx cancel [name]` | Abort a running restore |
| `/ardx setspawn <arena>` | Teleport players here on regen |
| `/ardx preview <arena>` | Show bounds |
| `/ardx gui` | Menus |
| `/ardx status` | TPS, budget, queue |

## Permissions

`arenaregendx.*` (op). Individual nodes: `create`, `delete`, `save`, `load`, `regen`, `gui`, `wand`, `reload`, `debug`, `bypass`, `admin`.

WorldEdit selections are available as a fallback when `prefer-worldedit-selection` is enabled in `config.yml`.

## Snapshot compatibility

New captures record the world UUID and arena origin. Existing version 1 snapshots can still be restored after validation. A snapshot with unrecognized block states, missing tile data or incompatible bounds is rejected before regeneration starts. If an older snapshot never captured its chest contents or other tile data, recover from a known-good world backup before taking a replacement snapshot.

## PlaceholderAPI

`%ardx_arenas%` `%ardx_active%` `%ardx_queue%` `%ardx_tps%` `%ardx_budget%` `%ardx_memory%`

## Build

```bash
gradlew.bat jar
```

Output: `build/libs/ArenaRegenDX-2.5.0.jar`

Requires JDK 21. Run `gradlew.bat check` to verify snapshot versions, compression modes, malformed data handling, section boundaries, arena lookups, dirty tracking and TPS-based throttling.

### Measuring restores

Run `gradlew.bat benchmarkJar` to build the optional benchmark fixture. Install it beside the main plugin **only on a disposable server with a fresh flat world**. It changes blocks, creates arenas and runs automatically. Stop the server after `AUDIT_FIXTURE_DONE`. On Spigot or CraftBukkit, verify `BUKKIT_CHECKS_PASSED` for the smaller block and metadata test. On Paper or Folia, verify that the log contains 30 `BENCH_RESULT` lines and `QUEUE_CHECKS_PASSED`, with no `BENCH_FAILED`.

The fixture checks every block in five generated arenas, including sparse and dense 1,048,576-block arenas, plus chest contents, a display and an exclusion. It also exercises all four restore modes and queues three rounds of 12 more arenas. See [test results and limitations](BENCHMARKS.md) for the test setup and log fields.
