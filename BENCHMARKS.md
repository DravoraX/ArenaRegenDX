# ArenaRegenDX 2.2.0 test results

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
