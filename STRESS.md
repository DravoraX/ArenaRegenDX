# ArenaRegenDX 2.4.0 on Folia 26.3

Four simultaneous requests to restore **4,128,768 changed blocks** finished in **4.172 seconds** in the first dense run, down from **13.768 seconds** on 2.3.0. All four arenas were in different Folia regions with two connected clients each. The measured speedup applies to this layout.

[Per-probe tick and timing data](stress-26.3.csv) · [Live heap counts](stress-heap.csv) · [Test fixture](src/benchmark/java/arena/benchmark/FoliaStress.java)

## Time to finish all four arenas

Each arena covers 128 × 64 × 128 positions. The top layer is air, with 63 stone layers below it. The fixture changes entire layers to andesite. It submits all four safe INSTANT restores together and times the batch until the last job completes, including queue and snapshot loading time. Setup, edits, verification and heap checks are outside the timing windows.

| Changed layers | Total writes | 2.3.0 first six rounds | 2.4.0 first six rounds | 2.4.0 all 18 rounds |
|---|---:|---:|---:|---:|
| 63 | 4,128,768 | 13.768 s | 4.172 s | 3.322 s |
| 4 | 262,144 | 2.468 s | 0.821 s | 0.870 s |
| 0 | 0 | 1.818 s | 0.771 s | 0.770 s |

Cells are medians after one warmup batch. Each six-round sequence contains one dense, three partial and two unchanged batches. The three dense times on 2.4.0 were 4.172, 3.320 and 3.322 seconds. No unchanged batch wrote a block. Every unchanged job reported 1,048,576 skipped. The benchmark checks applied and skipped counts, reads back every intentionally changed position, and checks that the queue drains.

## Tick rates with eight clients online

The test used eight local Minecraft protocol clients. Each opened a TCP connection, logged in, acknowledged teleports and received chunk updates. The fixture checked the online count every global tick. The first two runs used stationary spectators 4,096 blocks apart by arena origin. A separate survival run sent walking packets at about four blocks per second along a 40-block path. The server observed all eight moving over eight blocks away from their start points. These tests do not simulate combat, explosions or other plugins.

| Run | Peak active jobs | Dense batch | Idle TPS | Mean reset TPS | Lowest rolling TPS | Longest reset tick gap |
|---|---:|---:|---:|---:|---:|---:|
| 2.3.0 separate, spectators | 1 | 13.768 s | 19.999 | 19.9978 | 19.961 | 51.858 ms |
| 2.4.0 separate, spectators | 4 | 3.322 s median | 19.999 | 19.9958 | 19.920 | 54.147 ms |
| 2.4.0 separate, walking | 4 | 3.419 s | 19.999 | 19.9925 | 19.963 | 53.215 ms |
| 2.4.0 shared, spectators | 1 | 14.115 s | 19.999 | 19.9960 | 19.849 | 55.767 ms |

Every arena center and the global region had a once-per-tick callback. The table uses the four arena probes. TPS is the number of callback intervals divided by elapsed seconds, capped at 20. Mean reset TPS gives equal weight to each probe and measured round. Rolling TPS uses the slowest 20 consecutive intervals within a measured round. Blanks in the CSV mean the batch ended before 20 intervals accumulated. The longest gap includes short batches. A normal gap is 50 ms. These gaps include scheduler jitter and cannot measure plugin CPU time. The eight-second idle measurement on 2.4.0 with separate regions also had a 69.207 ms gap and dipped to 19.626 rolling TPS.

**Layout matters.** At 4,096 blocks, each region owned one arena center. At 1,024 blocks, one region owned all four. The scheduler kept that group serial. A separate benchmark compilation briefly used the same host during this shared-region check. Nearby arenas, spawn transfers and ordered modes can also run serially. All test chunks stayed loaded. Cold chunks, complex block entities and higher view distance can change both timing and tick rates.

## Memory and correctness

| Completed resets in the main 2.4.0 run | Server live heap | Shallow bytes in plugin classes | Retained restore objects |
|---:|---:|---:|---:|
| 4 | 378.66 MiB | 2,760 | 0 |
| 40 | 379.34 MiB | 2,760 | 0 |
| 76 | 379.94 MiB | 2,760 | 0 |

At each checkpoint the fixture cleared the snapshot cache, waited 20 ticks and paused new jobs while the JDK took a live class histogram. The server's live heap grew by 1.29 MiB across these samples. No live instances of `Snapshot`, `RegenTask`, `WorkerQuota`, `RegenFeedback`, `Request` or `ActiveJob` remained at the checkpoints. Shallow bytes count only objects whose class name starts with the plugin package. Arrays, collection contents and other referenced objects may be counted elsewhere. The walking run had 28 completed resets, with the live server heap falling from 384.54 to 382.64 MiB. These short runs cannot rule out slow leaks, cache growth during normal operation or native memory growth.

After the final checkpoint, the fixture checked duplicate rejection, cancellation while waiting, cancellation of all jobs, and a clean resubmission. Separate [client tests](BENCHMARKS.md#repeating-the-wall-test) on Folia, Paper, Spigot and CraftBukkit 26.3 checked particles near a tall wall, both wand corners, RGB colors, menu and status labels, and exactly one completion message each for a zero-edit and one-edit restore. These are network assertions. Rendering depends on the client, font and particle settings.

## Reproduce the test

**The benchmark overwrites world data. Only run it in an isolated disposable server directory.** Keep the benchmark JAR out of production. The release contains only the regular plugin.

1. Build with JDK 21 and `./gradlew check jar benchmarkJar`. Copy the regular and benchmark JARs from `build/libs` to the disposable server's plugins directory. For the baseline, substitute the released 2.3.0 production JAR and keep the same fixture.
2. Use Folia 26.3 build 31, Java 25, a fresh flat plains world with seed 1234, structures off, view and simulation distance 3, and at least eight slots. Use the default plugin settings. In `config/paper-global.yml`, set `threaded-regions.threads` to 4 and keep grid exponent 4. This run used Temurin 25.0.4+7 on Windows 11 with an Intel Core i7-1165G7.
3. Bind exclusively to `127.0.0.1:28650` with `online-mode=false`, `enforce-secure-profile=false` and `pause-when-empty-seconds=-1`. In this isolated test instance, set the Bukkit connection throttle to -1 and allow the offline names Probe0 through Probe7.
4. Launch from the server directory with the command below. Once startup completes, run `python -B src/benchmark/client/watch263.py` from the repository in a separate terminal.
5. On each `STRESS_HEAP N` message, run `jcmd PID GC.class_histogram` for the server JVM and save the output. Create an empty file named `resume-N` in the server directory, replacing N with the printed number. Wait for `STRESS_CANCEL_PASSED` and `STRESS_PASSED` before stopping. Discard the server directory between runs.

```text
java -XX:ActiveProcessorCount=6 -Xms384M -Xmx1550M -Dardx.stress=true -Dardx.spacing=4096 -Dardx.rounds=18 -Dardx.checkCancel=true -jar server.jar --nogui
```

Use six rounds for the 2.3.0 baseline or the walking test. For walking, add `-Dardx.walk=true` before `-jar` and pass `--walk` to the Python client. For the shared-region check use spacing 1024 and two rounds. Verify the reported ownership counts, since Folia can merge and split regions. Initial spawn position corrections appeared in the server logs before clients moved to the arenas. No clients disconnected during measurements.
