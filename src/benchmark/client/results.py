"""Summarize completed FoliaStress runs without exporting server logs or player data."""
import argparse
import csv
from pathlib import Path
import re
from statistics import mean

RESTORE_CLASSES = {
    "snapshot.Snapshot", "regen.RegenTask", "regen.RegenTask$WorkerQuota",
    "regen.RegenManager$ActiveJob", "regen.RegenManager$Request", "regen.RegenFeedback",
}


def heap_stats(path):
    histogram = path.read_text(encoding="utf-8")
    live = int(re.search(r"^Total\s+\d+\s+(\d+)", histogram, re.M)[1])
    plugin = retained = 0
    pattern = r"^\s*\d+:\s+(\d+)\s+(\d+)\s+com\.dravorax\.arenaregendx\.(\S+)"
    for count, size, name in re.findall(pattern, histogram, re.M):
        plugin += int(size)
        if name in RESTORE_CLASSES:
            retained += int(count)
    if plugin == 0:
        raise ValueError(f"Missing plugin classes in {path}")
    return live, plugin, retained


def export(folder, timing, memory):
    log = (folder / "logs/latest.log").read_text(encoding="utf-8")
    if "STRESS_PASSED" not in log or "STRESS_FAILED" in log:
        raise ValueError(f"Incomplete or failed run in {folder}")
    version = re.search(r"Enabling ArenaRegenDX v([\w.-]+)", log)[1]
    count, side, spacing, walk = re.search(r"STRESS_LAYOUT (\d+) (\d+) (\d+) (true|false)", log).groups()
    count, side = int(count), int(side)
    layout = [version, count, side, spacing, "walking" if walk == "true" else "stationary"]
    jobs, probes, owners, rounds = {}, {}, {}, {}
    for line in log.splitlines():
        if "[ArenaRegenBenchmark] STRESS_" not in line:
            continue
        event, *data = line.split("STRESS_")[-1].split()
        if event == "OWNERSHIP":
            owners[int(data[0])] = int(data[1])
        elif event == "ROUND":
            n, height, ms, peak = map(int, data)
            rounds[n] = height, ms, peak
        elif event == "JOB":
            n, i, elapsed = map(int, data)
            jobs[n, i] = elapsed
        elif event == "TICKS":
            n, i, intervals = map(int, data[:3])
            tps, worst, p95, gap = map(float, data[3:])
            probes[n, i] = intervals, tps, worst, p95, gap
        elif event == "HEAP":
            n = int(data[0])
            stats = heap_stats(folder / f"heap{n}.txt")
            memory.writerow(layout + [n, count * (n + 1), *stats])
            print(version, count, n, "live MiB", round(stats[0] / 1048576, 2), "retained", stats[2])
    for n, (height, ms, peak) in sorted(rounds.items()):
        kind = "idle" if n == -1 else "warmup" if n == 0 else {63: "dense", 4: "partial", 0: "unchanged"}[height]
        for i in range(count + 1):
            intervals, tps, worst, p95, gap = probes[n, i]
            region = i if i < count else "global"
            elapsed = jobs[n, i] if n >= 0 and i < count else ""
            timing.writerow(layout + [n, kind, height * side**2 * count, peak, ms, region,
                                      owners[i] if i < count else "", elapsed, intervals, tps,
                                      worst if worst > 0 else "", p95, gap])
        regions = [probes[n, i] for i in range(count)]
        print(version, count, n, kind, ms, "ms", peak, "active", round(mean(t[1] for t in regions), 4),
              "TPS", min((t[2] for t in regions if t[2] > 0), default="-"), "low", max(t[4] for t in regions), "ms max")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("runs", type=Path, nargs="+", help="Server directories with latest.log and heapN.txt")
    parser.add_argument("--output", type=Path, default=Path("build/stress"))
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    with (args.output / "ticks.csv").open("w", newline="") as t, (args.output / "heap.csv").open("w", newline="") as h:
        ticks, heap = csv.writer(t, lineterminator="\n"), csv.writer(h, lineterminator="\n")
        prefix = ["plugin", "arenas", "side", "spacing", "clients", "round"]
        ticks.writerow(prefix + ["workload", "applied_total", "peak_active", "batch_ms", "probe",
                                 "centers_owned", "job_ms", "intervals", "tps", "worst_20_tick_tps",
                                 "p95_gap_ms", "max_gap_ms"])
        heap.writerow(prefix + ["completed_resets", "live_bytes", "plugin_shallow_bytes", "retained_restore_objects"])
        for run in args.runs:
            export(run, ticks, heap)
