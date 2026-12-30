# ArenaRegenDX 2.3.0 test results

## Minecraft 26.3

Timings cover the API request through completion. Each cell below shows the median in milliseconds for three runs with loaded chunks after warmup. The dense rebuild used two measured runs with safe mode enabled. One protected position remained changed in every test.

| Scenario | Positions | Applied | Skipped | Folia 2.2.0 | Folia 2.3.0 | Paper 2.3.0 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Duel | 8,192 | 284 | 7,907 | 145 | 199 | 98 |
| Match | 81,920 | 646 | 81,273 | 251 | 150 | 53 |
| Warzone | 221,184 | 73,728 | 147,455 | 795 | 597 | 445 |
| Million | 1,048,576 | 259 | 1,048,316 | 1,249 | 398 | 299 |
| Dense | 1,048,576 | 1,048,575 | 0 | — | 5,162 | 3,740 |

The 128 × 64 × 128 sparse case included 204,800 positions skipped in uniform sections. The remaining checks compare current block states against the snapshot, including edits made without tracked events. With all 64 chunks unloaded and the snapshot cache cleared, the same Folia restore took 3.00 and 6.00 seconds. The small duel took an extra tick at the median on Folia. The largest improvement was on the sparse million-block arena.

The dense Folia runs applied 1,048,575 positions each in **5.33 and 4.99 seconds**. They included a chest refill. The longest measured gap between callbacks in the sampled region was 52.88 ms during these two runs. Callback spacing includes the normal 50 ms tick interval and does not measure plugin CPU time. The [raw results](benchmarks-26.3.csv) include cold starts, warmups, outliers and the three other restore modes. Zero gap samples means the restore finished before two callbacks could be observed.

Tests ran on Windows, Java 25, four processors exposed to the JVM and a 1,200 MiB heap limit, with Folia 26.3 build 31 and Paper 26.3 build 278. Each disposable flat server ran the production plugin and the benchmark with no players. Folia ran while other build tasks used the host. The final CraftBukkit wand feedback fix came after the Folia timing run and left the restore engine unchanged. Paper ran separately with no other test servers. The CSV also includes an earlier Paper run marked `Paper-shared` during which other servers were starting. Its warzone median rose to 3.13 seconds. That run logged a watchdog dump in Spark after the test suite completed, during post-test heap inspection. The 6 ms batch target cannot bound chunk loading, individual world operations, other plugins or garbage collection. No production load or long-duration soak was simulated.

## Correctness and retention

- Each full run checked every position, exclusions, chest contents and a text display. The queue test exercised duplicates, cancellation, and three rounds of 12 tall, offset arenas. The 36 unchanged restores each reported 72,828 skipped and zero applied.
- After clearing the snapshot cache and waiting 40 ticks, two live heap histograms per server showed no retained `Snapshot`, `RegenTask` or `RegenFeedback` instances. This is a check on the tested workloads only.
- Bukkit fallback tests used a 16,384-position area, cleared the snapshot cache, changed a stone block, emptied the chest and removed the item display. They verified both named items after restoring, with two applied and 16,382 skipped. These checks passed on Spigot 1.21.11, 26.1.2, 26.2 and 26.3 and on CraftBukkit 26.3.
- Connected local protocol clients checked wand selection, the tall wall preview with and without a selection, and the counts for unchanged and single-edit restores on Paper, Spigot and Folia 1.21.11 and on Folia and CraftBukkit 26.3. These checks verified the particle coordinates over the network. They did not render the game. The tests sampled builds in the target range.

### Repeating the wall test

Use only a fresh disposable 26.3 server bound to `127.0.0.1` on port `28649`. Install only the regular plugin JAR. The test expects a flat world named `world`, a local offline test player named `ArenaTester` with operator permissions and an empty inventory, and this entry in `plugins/ArenaRegenDX/arenas.yml` before startup. Keep this offline test environment isolated.

```yaml
arenas:
  tower:
    world: world
    origin: { x: 1, y: -64, z: -128 }
    size: { x: 160, y: 384, z: 256 }
    status: EMPTY
```

Run `python src/benchmark/client/preview263.py` once after the server is ready. It modifies blocks, creates `pit`, exercises both wand clicks and two resets, then prints `PREVIEW_AND_DELTA_PASSED` on success. The client uses protocol 777 and the standard library. See the [server test instructions](README.md#measuring-restores) for the separate restore benchmark.

---

# Historical results for ArenaRegenDX 2.2.0

## Restore time

Median elapsed milliseconds across three warm runs after one warmup, measured from the API request through completion. All chunks were loaded. The applied column counts writes, including the chest refill. One protected block was deliberately left changed in every arena.

| Arena | Positions | Applied | Paper 2.1.0 (ms) | Paper 2.2.0 (ms) | Folia 2.2.0 (ms) |
| --- | ---: | ---: | ---: | ---: | ---: |
| Duel | 8,192 | 284 | 98 | 99 | 147 |
| Match | 81,920 | 646 | 349 | 101 | 250 |
| Warzone | 221,184 | 73,728 | 848 | 592 | 845 |
| Million | 1,048,576 | 259 | — | 798 | 1,249 |

The warzone is the most write-intensive trial. Roughly a third of its blocks were damaged. The million-block arena measures checking mostly unchanged terrain. It includes 204,800 positions skipped by matching whole sections. These results do not measure rewriting a million blocks.

Chunk availability matters. In the two Paper 2.2.0 trials starting with all 64 chunks unloaded and the snapshot cache cleared, the million-block arena took 5.75 and 5.90 seconds. Where match turnaround is important, measure both loaded and unloaded conditions on your server.

[Raw timings](benchmarks.csv) include warmups, every timed restore and the ordered modes. The region probe measures intervals between scheduled callbacks at the first chunk. At 20 TPS, a typical interval is 50 ms. These gaps include all server work. They cannot isolate plugin CPU time or represent every Folia region. A zero with zero samples means the restore finished before two callbacks ran.

## Setup

- Windows, Java 21, four processors exposed to the JVM, 384 MiB initial and 1,200 MiB maximum heap.
- Separate local flat worlds with no players, Paper 1.21.11 build 132 and Folia 1.21.11 build 14. Only ArenaRegenDX and its benchmark plugin were installed. The production JAR was compiled against the Paper 1.21.8 API.
- Each build used its shipped settings. Both used a 6 ms batch target. The check limit increased from 20,000 to 65,536, so the comparison includes tuning changes. The baseline used commit `0400a27` and its original three scenarios. The baseline cold runs kept the snapshot cache and cannot be compared directly with the new cold runs.
- A single local benchmark cannot predict production latency, behavior with active players or the cost of other plugins. All timings include scheduler delays. The 6 ms target does not guarantee a maximum tick time.

## Correctness and memory

The fixture checks every block, an excluded block, a chest with seven diamonds and a text display after each timed restore. The duel also exercises animated, layer and chunk order with safe mode enabled. The queue test creates 12 tall, off-grid arenas, checks duplicate rejection, cancels queued and active work, then drains three rounds of concurrent requests. The final run on each server completed all 27 measured trials and the queue checks.

During development, two post-GC histograms on Folia still showed 16 snapshots and 16 scan callbacks after 16 captures and an explicit cache clear. Calling the public scheduled-task cancellation API fixed the issue. For the release runs the fixture cleared the cache, waited 40 ticks and logged completion. Two live heap histograms per server (`jcmd <pid> GC.class_histogram`) then showed zero instances of `Snapshot`, `RegenTask`, `RegenFeedback` and scan timer callbacks. This checks retention after these workloads. It does not rule out leaks during longer sessions or in untested integrations.

`gradlew.bat check` also runs format and corruption checks, million-position alternating block runs, section boundaries, dirty-state overflow and 10,000 spatial lookups against a linear reference. See the [benchmark instructions](README.md#measuring-restores) to repeat the server tests.
