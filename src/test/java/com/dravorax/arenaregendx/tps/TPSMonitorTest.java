package com.dravorax.arenaregendx.tps;

/** Deterministic checks of the tick probe without a live scheduler. */
public final class TPSMonitorTest {
    public static void main(String[] args) {
        var monitor = new TPSMonitor(null, null);
        monitor.configure(65536, 19.5, 18, 14, 6);
        check(monitor.averageTickTimeMs() == 50, "initial estimate");
        for (int i = 0; i < 60; i++) monitor.recordInterval(51_500_000L);
        check(monitor.averageTickTimeMs() == 51.5, "sub-millisecond precision");
        double tps = 1000 / monitor.averageTickTimeMs();
        check(monitor.adaptiveBlockBudget(tps) < 65536 && monitor.adaptiveNanosBudget(tps) < 6000000,
                "throttle above 51 ms");
        monitor.recordInterval(81_500_000L);
        check(monitor.averageTickTimeMs() == 52, "evict oldest sample");
        for (int i = 0; i < 60; i++) monitor.recordInterval(50_000_000L);
        check(monitor.averageTickTimeMs() == 50, "recovery");
        check(monitor.adaptiveBlockBudget(20) == 65536 && monitor.adaptiveNanosBudget(20) == 6000000,
                "full speed");
        check(monitor.adaptiveBlockBudget(14) == 6553 && monitor.adaptiveNanosBudget(14) == 750000,
                "crawl");
        System.out.println("TPS precision, sliding window and adaptive budget checks passed.");
    }

    private static void check(boolean pass, String message) {
        if (!pass) throw new AssertionError(message);
    }
}
