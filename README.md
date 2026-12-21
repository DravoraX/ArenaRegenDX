# ArenaRegenDX

High-performance arena snapshot and restore for **Paper 1.21.8+** and **Folia 1.21.8+**.

**Author:** DravoraX  
**Version:** 2.1.0  
**License:** Licensed exclusively to DravoraX. All rights reserved.

---

## What it does

Capture a cuboid (a duel pit, a whole warzone, a practice map), then restore it after a match without tanking TPS.

Exclusion zones preserve areas such as a spawn island. Select and create the arena, then select the spawn and run `/ardx exclude add warzone spawn`. A solid gold outline marks the arena. Dashed coral outlines mark protected areas.

## Quick start

```text
/ardx wand                         get the selection wand
left-click / right-click           pos 1 (lime) and pos 2 (aqua)
                                   a solid gold outline shows the selection
/ardx create warzone               snapshot the selection
/ardx wand                         select the spawn in the middle
/ardx exclude add warzone spawn    that volume will never restore
/ardx exclude show warzone         solid gold = arena, dashed coral = protected
... fight ...
/ardx regen warzone                restore the warzone, leave spawn
```

Sphere around you: `/ardx exclude sphere warzone spawn 16`  
Vertical column: `/ardx exclude cylinder warzone spawn 12`

## Restore engine

- Pre-parsed BlockData palette (no string parse per block)
- NMS `Level.setBlock` when Paper CraftBukkit is present (Bukkit fallback otherwise)
- Dirty-voxel tracking for diagnostics. Built-in restores check the full arena and skip unchanged block data.
- Resumable block and time budgets for chunk, layer and animated restores
- Folia: multiple chunks per tick, each on its region thread
- Tile entities use snapshot NBT by default, with a Bukkit fallback for supported tile types
- Display entities (item / block / text) plus armor stands, frames, paintings
- Physics off
- `/ardx cancel` during a restore, action-bar progress and one completion message per player
- Exact chunk-section skips when a uniform snapshot section still matches the live world

Reset countdowns and progress appear above the hotbar. Players in the arena and the operator who requested a successful restore receive one readiness message. Set `action-bar-progress: false` in `performance.yml` to hide progress.

## Commands

Main command: `/ardx` (aliases: `arenaregendx`, `arenaregen`, `sregen`, `sar`)

| Command | Purpose |
|---------|---------|
| `/ardx wand` | Selection wand (dust overlay) |
| `/ardx create <name>` | Create arena + snapshot |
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

Output: `build/libs/ArenaRegenDX-2.1.0.jar`

Requires JDK 21. Run `gradlew.bat check` to verify both snapshot format versions and the three storage compression modes.

### Measuring restores

Run `gradlew.bat benchmarkJar` to build the optional benchmark fixture. Install it beside the main plugin on a disposable Paper or Folia server with a flat world. The fixture creates three generated arenas, runs warm and cold chunk trials, and checks blocks, a chest, a decoration and an exclusion after every restore. Use the `BENCH_RESULT` lines for elapsed times and region tick gaps. Stop the server when the fixture reports completion.
