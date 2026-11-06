package com.anvil.backend.benchmark.suite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.anvil.backend.constraint.FkPolicy;
import com.anvil.backend.simulation.Cluster;
import com.anvil.backend.synchronization.SyncEngine.Mode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Validation of the benchmark suite itself, using the tiny "quick" profile.
 * Tagged "benchmark": excluded from the default {@code mvn test}; run with {@code mvn test -Pbenchmark-tests}.
 */
@Tag("benchmark")
class BenchmarkSuiteTest {

    private static final Set<String> ALL = new LinkedHashSet<>(BenchmarkSuite.SECTIONS);

    private static BenchmarkSuite.Results quick() {
        return BenchmarkSuite.run(SuiteConfig.quick(), ALL, s -> { });
    }

    @Test
    void quickProfileRunsAndEveryCorrectnessCheckPasses() {
        BenchmarkSuite.Results r = quick();
        for (Validation.Check c : r.validation().checks()) assertTrue(c.passed(), "failed check: " + c.name() + " :: " + c.detail());
        assertTrue(r.validation().checks().size() > 10);
    }

    @Test
    void deltaAndFullEndInEquivalentValidStates() {
        BenchmarkSuite.Results r = quick();
        for (Map<String, Object> row : r.sync().summary.rows()) {
            assertEquals(Boolean.TRUE, row.get("equivalent_to_other_strategy"));
            assertEquals(Boolean.TRUE, row.get("converged_and_valid"));
        }
    }

    @Test
    void workloadProducesGenuineConflictsOfAllThreeTypes() {
        BenchmarkSuite.Results r = quick();
        int pk = 0;
        int unique = 0;
        int fk = 0;
        for (Map<String, Object> row : r.sync().summary.rows()) {
            assertTrue(((Number) row.get("conflicts_median")).intValue() > 0, "a configuration had no conflicts at all");
            pk += ((Number) row.get("conflicts_primary_key")).intValue();
            unique += ((Number) row.get("conflicts_unique")).intValue();
            fk += ((Number) row.get("conflicts_foreign_key")).intValue();
        }
        assertTrue(pk > 0 && unique > 0 && fk > 0, "pk=" + pk + " unique=" + unique + " fk=" + fk);
    }

    @Test
    void differentSyncOrdersGiveIdenticalFinalHashes() {
        BenchmarkSuite.Results r = quick();
        assertTrue(r.orders().rows().size() >= 5);
        Set<Object> hashes = new LinkedHashSet<>();
        for (Map<String, Object> row : r.orders().rows()) {
            hashes.add(row.get("final_hash_prefix"));
            assertEquals(Boolean.TRUE, row.get("valid"));
            assertEquals(Boolean.TRUE, row.get("converged"));
        }
        assertEquals(1, hashes.size());
    }

    @Test
    void deltaShipsFewerOperationsAndBytesThanFull() {
        BenchmarkSuite.Results r = quick();
        for (Map<String, Object> d : r.sync().summary.rows()) {
            if (!"DELTA".equals(d.get("strategy"))) continue;
            var f = BenchmarkSuite.where(r.sync().summary, "strategy", "FULL", "peers", d.get("peers"), "base_rows", d.get("base_rows")).get(0);
            assertTrue(BenchmarkSuite.num(d, "ops_shipped_median") < BenchmarkSuite.num(f, "ops_shipped_median"));
            assertTrue(BenchmarkSuite.num(d, "payload_bytes_median") < BenchmarkSuite.num(f, "payload_bytes_median"));
        }
    }

    @Test
    void deterministicQuantitiesAreReproducibleForAFixedSeed() {
        Set<String> sync = Set.of("sync");
        var a = BenchmarkSuite.run(SuiteConfig.quick(), sync, s -> { }).sync().summary.rows();
        var b = BenchmarkSuite.run(SuiteConfig.quick(), sync, s -> { }).sync().summary.rows();
        assertEquals(a.size(), b.size());
        for (int i = 0; i < a.size(); i++) {
            for (String col : List.of("ops_shipped_median", "payload_bytes_median", "conflicts_median", "final_hash_prefix",
                    "conflicts_primary_key", "conflicts_unique", "conflicts_foreign_key", "offline_ops", "database_snapshot_bytes")) {
                assertEquals(a.get(i).get(col), b.get(i).get(col), "column " + col + " differs between two runs with the same seed");
            }
        }
    }

    @Test
    void differentSeedsGiveDifferentWorkloads() {
        var a = ClusterSnapshot.build(3, 200, 60, 1).preSyncHashes();
        var b = ClusterSnapshot.build(3, 200, 60, 2).preSyncHashes();
        assertFalse(a.equals(b));
        assertEquals(a, ClusterSnapshot.build(3, 200, 60, 1).preSyncHashes());
    }

    @Test
    void snapshotRestoreIsFaithfulAndPeersDivergeBeforeSync() {
        ClusterSnapshot snap = ClusterSnapshot.build(4, 300, 80, 7);
        Cluster c = snap.restore();
        assertEquals(snap.preSyncHashes(), c.hashes());
        assertTrue(c.hashes().values().stream().distinct().count() > 1);
        c.setMode(Mode.DELTA);
        c.syncAll();
        assertTrue(c.converged() && c.allValid());
    }

    @Test
    void allOutputFilesAreWrittenAndGraphsAreWellFormed() throws Exception {
        BenchmarkSuite.Results r = quick();
        Path dir = Files.createTempDirectory("anvil-suite");
        BenchmarkSuite.writeAll(r, dir, s -> { });
        for (String f : List.of("latency_throughput.csv", "merge.csv", "sync_summary.csv", "sync_runs.csv", "sync_orders.csv", "memory.csv",
                "validation.csv", "results.json", "environment.json", "REPORT.md", "latency_median_vs_dataset_size.svg", "latency_p95_vs_dataset_size.svg",
                "throughput_vs_dataset_size.svg", "sync_payload_vs_peers.svg", "sync_payload_vs_dataset.svg", "merge_time_vs_peers.svg",
                "sync_time_vs_peers.svg", "merge_cost_vs_conflict_ratio.svg", "sync_time_by_order.svg")) {
            assertTrue(Files.size(dir.resolve(f)) > 50, f + " missing or empty");
        }
        try (var s = Files.list(dir)) {
            for (Path p : s.filter(x -> x.toString().endsWith(".svg")).toList()) {
                String svg = Files.readString(p);
                ResultTableAndChartsTest.parseXml(svg);
                assertTrue(svg.contains("log scale") || svg.contains("(ms)") || svg.contains("(µs"), p + " has no unit-labelled axis");
            }
        }
        String report = Files.readString(dir.resolve("REPORT.md"));
        for (String h : List.of("## 1. What the measurements show", "## 2. Test environment", "## 3. Methodology", "## 6. Correctness validation", "## 7. Limitations", "## 9. How to reproduce")) {
            assertTrue(report.contains(h), "report lacks " + h);
        }
        assertFalse(report.contains("NaN") || report.contains("null"));
        assertNotNull(Files.readString(dir.resolve("results.json")));
        assertTrue(Files.readString(dir.resolve("results.json")).startsWith("{\"environment\":{"));
    }

    // ---- regression: the memory benchmark once reported NEGATIVE bytes/row for tiny datasets ----

    @Test
    void memoryMeasurementIsPositiveAndPlausible() {
        ResultTable t = MemoryBenchmark.run(SuiteConfig.quick(), s -> { });
        for (Map<String, Object> row : t.rows()) {
            double perRow = BenchmarkSuite.num(row, "bytes_per_row");
            assertTrue(perRow > 100 && perRow < 20_000, "implausible bytes/row: " + perRow);
            assertTrue(BenchmarkSuite.num(row, "heap_mb_per_peer_median") > 0);
        }
    }

    @Test
    void p95IsOnlyReportedWhenEnoughSamplesExist() {
        for (Map<String, Object> row : BenchmarkSuite.run(SuiteConfig.quick(), Set.of("latency"), s -> { }).latency().rows()) {
            int samples = ((Number) row.get("samples")).intValue();
            assertEquals(samples >= Stats.MIN_SAMPLES_FOR_P95, row.get("p95_us") != null);
        }
    }

    @Test
    void policyIsCascadeForBenchmarkClusters() {
        assertEquals(FkPolicy.CASCADE_DELETE, ClusterSnapshot.build(2, 100, 20, 3).restore().policy());
    }
}
