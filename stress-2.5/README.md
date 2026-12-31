# Large arena resets on Folia 26.3

The benchmark issued all requests at once, with two walking survival clients per arena. The default scheduler admitted up to four jobs at a time. Batch times include queuing and snapshot loading and end when the last request completes. Compare the two eight-arena runs directly. The 16-arena run tests a longer queue with smaller arenas.

[Per-arena and global tick data](ticks.csv) · [Heap samples](heap.csv) · [Benchmark code](../src/benchmark/java/arena/benchmark/FoliaStress.java)

## Eight arenas with 16 walking clients

Each arena covered 192 × 64 × 192 blocks. The test used the same JVM settings, server build, 1,152 loaded arena chunks, clients and arena locations for both releases.

| Workload | Writes | 2.4.0 | 2.5.0 | Time saved |
| --- | ---: | ---: | ---: | ---: |
| Dense | 18,579,456 | 22.802 s | 12.767 s | 44.0% |
| Partial | 1,179,648 | 5.3545 s | 1.9665 s | 63.3% |
| Unchanged | 0 | 3.105 s | 1.167 s | 62.4% |

Each run included one partial warmup, one dense batch, one unchanged batch and two partial batches. Partial results use the mean of the two times. Each batch checked all 18,874,368 positions after the timer stopped. The fixture also required exact applied and skipped counts, including zero writes on unchanged resets. These are local measurements with few repeats. Host load and JVM warmup affect the timings. An earlier development build took 14.675 seconds in the dense case. The comparison uses the release JAR after a change allowing rows containing block entities to resume within the same tick.

## Sixteen arenas with 32 walking clients

Each arena covered 128 × 64 × 128 blocks. The top layer stayed air, leaving room for players to walk. Each batch targeted all 16 arenas. The peak counts active jobs sampled once per global tick. Positions were checked after every batch, including warmup.

| Batch | Workload | Writes | Peak jobs | First done | All done | Mean TPS | Low TPS | Max gap |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | Dense | 16,515,072 | 4 | 5.414 s | 27.777 s | 20.000 | 19.659 | 66.14 ms |
| 2 | Unchanged | 0 | 2 | 0.214 s | 1.678 s | 19.996 | 19.907 | 53.62 ms |
| 3 | Partial | 1,048,576 | 4 | 0.366 s | 3.527 s | 19.999 | 19.816 | 55.32 ms |
| 4 | Partial | 1,048,576 | 4 | 0.319 s | 2.226 s | 19.998 | 19.776 | 55.22 ms |
| 5 | Unchanged | 0 | 1 | 0.167 s | 1.675 s | 19.994 | 19.969 | 51.78 ms |
| 6 | Partial | 1,048,576 | 4 | 0.419 s | 2.528 s | 19.999 | 19.808 | 62.77 ms |

Client count was checked every global tick. Clients sent movement packets about 20 times a second. The server checked that each player moved at least eight blocks along the path. These were simulated local Minecraft clients. Combat, redstone farms, explosions, production plugins and WAN latency were outside this workload.

## How to interpret TPS

A once-per-tick probe ran at each arena center and on the global scheduler. The reported mean is the arithmetic mean of arena probes for the batch, capped at 20 TPS. The low is the slowest rolling 20-interval rate across arena probes. The gap is the longest time between two callbacks in one arena. A normal interval is 50 ms. Gaps include network processing, GC and scheduler jitter. They do not directly measure plugin CPU time. The CSV includes global timings and p95 intervals separately. The comparison excludes warmups. Each idle period lasted eight seconds.

| Run | Idle mean | Idle low | Idle max gap | Reset mean | Reset low | Reset max gap |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 2.4.0, 8 arenas | 19.998 | 19.895 | 55.14 ms | 20.000 | 19.778 | 60.58 ms |
| 2.5.0, 8 arenas | 20.000 | 19.798 | 59.77 ms | 19.996 | 19.882 | 54.30 ms |
| 2.5.0, 16 arenas | 20.000 | 19.264 | 89.93 ms | 19.998 | 19.659 | 66.14 ms |

## Retention and correctness

The fixture cleared the plugin snapshot cache and waited 20 ticks before pausing for a live JVM class histogram at each checkpoint. Each sample counts live objects from the entire server. Plugin shallow bytes exclude referenced arrays and collections. The retained-object column counts instances of Snapshot, RegenTask, WorkerQuota, Request, ActiveJob and RegenFeedback.

| Run | Resets | Live heap (MiB) | Change (MiB) | Retained objects |
| --- | ---: | ---: | ---: | ---: |
| 2.4.0, 8 arenas | 8 / 24 / 40 | 598.23 / 599.29 / 600.51 | +2.28 | 0 / 0 / 0 |
| 2.5.0, 8 arenas | 8 / 24 / 40 | 598.91 / 599.61 / 600.10 | +1.19 | 0 / 0 / 0 |
| 2.5.0, 16 arenas | 16 / 64 / 112 | 788.38 / 781.13 / 782.39 | -5.99 | 0 / 0 / 0 |

These short runs help detect retained jobs and snapshots. They cannot establish long-term memory stability, native memory use or cache behavior without explicit eviction. Duplicate, cancellation, queue-drain and resubmission checks ran separately after the final heap sample.

## Additional checks

The [separate Folia correctness suite](correctness.csv) passed 33 restores, including all four restore modes, a protected block, chest refills, display replacement and three rounds restoring 64 barrels with quantities of gold varying by row. A further 36 unchanged resets across 12 tall, offset arenas reported 72,828 skipped positions apiece. The suite also cancelled an active job and rejected duplicate work.

For the 1,048,576-position sparse scenario with 259 applied blocks, three warm restores took 0.248 to 0.297 seconds. With the cache cleared and all 64 chunks unloaded they took 5.10 and 7.15 seconds. Keep active arenas loaded when predictable turnaround matters. The correctness server used four JVM processors, a 1,200 MiB heap and no players. It shared the host with other compatibility checks, so these times are illustrative.

Spigot and CraftBukkit 26.3 passed the Bukkit inventory, item display and skip-count checks. A connected Paper 26.3 client verified the wand, tall wall particles, menu, status, and one completion message each for unchanged and one-edit restores. The Spigot and CraftBukkit tests cleared the cache before loading. Each retained one snapshot after the restore, consistent with the bounded read cache, and neither retained a reset task. These checks sampled specific platforms. Only Folia 26.3 ran the large concurrent tests.

## Reproduction

Use only an isolated disposable flat world bound to loopback. **The fixture changes blocks across multiple regions.** Follow the [server and checkpoint instructions](../STRESS.md#reproduce-the-test) with these changes.

- Use Folia 26.3 build 31, Java 25, six processors exposed to the JVM, four Folia region threads and a 2,048 MiB maximum heap. The host was an Intel Core i7-1165G7 running Windows 11. The test used view and simulation distances of 3, grid exponent 4, seed 1234, and arena origins 4,096 blocks apart.
- Build with JDK 21 and `./gradlew check jar benchmarkJar`. Use the benchmark JAR from this revision for both plugin versions. Set max players to 36. Allow offline clients Probe0 through Probe15 for eight arenas or through Probe31 for sixteen.
- Run the following commands from the server directory and repository respectively. For the second layout, change `ardx.arenas` and `--arenas` to 16, `ardx.side` to 128 and `ardx.rounds` to 6.
- Write each `jcmd PID GC.class_histogram` result to `heapN.txt` in the server directory before creating the corresponding `resume-N` file. Use UTF-8. Expect three checkpoints, after warmup, halfway through and at the end.

```text
java -XX:ActiveProcessorCount=6 -Xms384M -Xmx2048M -Dardx.stress=true -Dardx.walk=true -Dardx.checkCancel=true -Dardx.spacing=4096 -Dardx.arenas=8 -Dardx.side=192 -Dardx.rounds=4 -jar server.jar --nogui
python -B src/benchmark/client/watch263.py --walk --arenas 8
```

After each server has stopped, use the [results exporter](../src/benchmark/client/results.py) with one or more server directories to produce the CSV files. For example, `python -B src/benchmark/client/results.py server-a server-b server-c --output build/stress`. Each directory must still contain its own `logs/latest.log` and heap samples. Client login corrections at initial spawn precede the measured windows. Timings exclude world preparation, simulated damage, verification and heap sampling.
