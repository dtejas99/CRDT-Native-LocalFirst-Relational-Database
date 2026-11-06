package com.anvil.backend.benchmark.suite;

import java.util.List;

/**
 * Every parameter of the benchmark suite. Dataset sizes are the number of STUDENT rows present at
 * the start of a measurement (a DEPARTMENT table of max(10, rows/25) rows exists as well).
 *
 * <ul>
 *   <li><b>standard</b> - the profile used for the published results: small = 1,000 rows,
 *       medium = 10,000 rows, large = 50,000 rows.</li>
 *   <li><b>quick</b> - tiny sizes, used by the automated tests and for a fast smoke run.</li>
 * </ul>
 */
public record SuiteConfig(
        String profile, long seed,
        // single-peer statement latency / throughput
        List<Integer> latencySizes, int latencyReps, int latencyMinSamples, int latencyMaxSamples,
        // warm-up
        int warmupPasses,
        // synchronization strategies and peer scaling
        List<Integer> peerCounts, List<Integer> syncSizes, int largeSyncMaxPeers, int syncOpsPerPeer, int syncReps,
        // isolated merge micro-benchmark
        List<Integer> mergeSizes, List<Integer> mergeOpsPerPeer, List<Double> conflictRatios, int mergeReps,
        // synchronization-order experiment
        List<Integer> orderPeerCounts, int orderBaseSize, int orderOpsPerPeer, int randomOrders,
        // memory
        List<Integer> memorySizes, int memoryReps) {

    public static SuiteConfig standard() {
        return new SuiteConfig("standard", 42L,
                List.of(1_000, 10_000, 50_000), 3, 100, 500,
                2,
                List.of(2, 4, 8, 16), List.of(1_000, 10_000, 50_000), 4, 200, 3,
                List.of(1_000, 10_000), List.of(200, 1_000), List.of(0.0, 0.25, 0.5, 1.0), 3,
                List.of(4, 8), 10_000, 200, 8,
                List.of(1_000, 10_000, 50_000), 3);
    }

    public static SuiteConfig quick() {
        return new SuiteConfig("quick", 42L,
                List.of(200, 600), 2, 100, 150,
                1,
                List.of(2, 4), List.of(200, 600), 4, 60, 2,
                List.of(200), List.of(60, 120), List.of(0.0, 0.5, 1.0), 2,
                List.of(4), 300, 60, 3,
                List.of(200, 600), 2);
    }

    public static SuiteConfig byName(String name) {
        return switch (name) {
            case "standard" -> standard();
            case "quick" -> quick();
            default -> throw new IllegalArgumentException("unknown profile '" + name + "' (use quick or standard)");
        };
    }

    public SuiteConfig withSeed(long newSeed) {
        return new SuiteConfig(profile, newSeed, latencySizes, latencyReps, latencyMinSamples, latencyMaxSamples, warmupPasses,
                peerCounts, syncSizes, largeSyncMaxPeers, syncOpsPerPeer, syncReps, mergeSizes, mergeOpsPerPeer, conflictRatios,
                mergeReps, orderPeerCounts, orderBaseSize, orderOpsPerPeer, randomOrders, memorySizes, memoryReps);
    }

    /** Samples per repetition: fewer for big (slow, scanning) datasets, but always enough for a pooled P95. */
    public int samplesFor(int datasetRows) {
        return Math.max(latencyMinSamples, Math.min(latencyMaxSamples, 5_000_000 / Math.max(1, datasetRows)));
    }

    public static String label(int rows) {
        return rows >= 1000 && rows % 1000 == 0 ? (rows / 1000) + "k" : String.valueOf(rows);
    }
}
