package com.anvil.backend.benchmark.suite;

import com.anvil.backend.benchmark.suite.SuiteCharts.Series;
import com.anvil.backend.synchronization.SyncEngine.Mode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Runs the whole Phase 2 benchmark suite and writes its outputs: one CSV per table, results.json,
 * environment.json, SVG graphs and REPORT.md. Every number in every output comes from this run.
 */
public final class BenchmarkSuite {
    private BenchmarkSuite() {
    }

    public static final List<String> SECTIONS = List.of("latency", "merge", "sync", "orders", "memory");

    public record Results(SuiteConfig cfg, Map<String, Object> env, ResultTable latency, ResultTable merge,
                          SyncBenchmark.Output sync, ResultTable orders, ResultTable memory, Validation validation,
                          long totalMillis, Set<String> sectionsRun) {
    }

    public static Results run(SuiteConfig cfg, Set<String> only, Consumer<String> log) {
        long t0 = System.currentTimeMillis();
        Validation v = new Validation();
        Map<String, Object> env = Environment.capture(cfg.profile(), cfg.seed());
        log.accept("ANVIL benchmark suite, profile '" + cfg.profile() + "', seed " + cfg.seed() + ", sections " + only);
        warmUp(cfg, log);

        ResultTable latency = new ResultTable("latency", "operation");
        ResultTable merge = new ResultTable("merge", "path");
        SyncBenchmark.Output sync = new SyncBenchmark.Output();
        ResultTable orders = new ResultTable("orders", "peers");
        ResultTable memory = new ResultTable("memory", "dataset_rows");
        if (only.contains("latency")) {
            log.accept("[1/5] statement latency and throughput");
            latency = LatencyBenchmark.run(cfg, log);
        }
        if (only.contains("merge")) {
            log.accept("[2/5] CRDT merge with and without conflicts");
            merge = MergeBenchmark.run(cfg, log);
            boolean ok = merge.rows().stream().allMatch(r -> Boolean.TRUE.equals(r.get("final_hash_equal_and_valid")));
            v.add("merge_benchmark_states_equal_and_valid", ok, "after each isolated merge both peers hold equal, valid states");
            boolean genuine = merge.rows().stream().filter(r -> ((Double) r.get("conflict_ratio")) > 0)
                    .allMatch(r -> ((Number) r.get("conflicts_found")).intValue() > 0);
            v.add("merge_benchmark_conflicts_are_genuine", genuine, "every merge with conflict_ratio > 0 detected at least one conflict");
        }
        if (only.contains("sync")) {
            log.accept("[3/5] DELTA vs FULL synchronization, peer scaling");
            sync = SyncBenchmark.run(cfg, v, log);
        }
        if (only.contains("orders")) {
            log.accept("[4/5] synchronization orders");
            orders = OrderBenchmark.run(cfg, v, log);
        }
        if (only.contains("memory")) {
            log.accept("[5/5] memory");
            memory = MemoryBenchmark.run(cfg, log);
        }
        if (only.contains("sync")) {
            boolean allTypes = sync.summary.rows().stream().anyMatch(r -> num(r, "conflicts_primary_key") > 0)
                    && sync.summary.rows().stream().anyMatch(r -> num(r, "conflicts_unique") > 0)
                    && sync.summary.rows().stream().anyMatch(r -> num(r, "conflicts_foreign_key") > 0);
            v.add("all_three_conflict_types_exercised", allTypes, "PRIMARY_KEY, UNIQUE and FOREIGN_KEY conflicts each occurred in at least one configuration");
        }
        long ms = System.currentTimeMillis() - t0;
        log.accept("done in " + ms / 1000 + " s; validation " + (v.allPassed() ? "ALL PASSED" : "FAILED"));
        return new Results(cfg, env, latency, merge, sync, orders, memory, v, ms, only);
    }

    /** JIT warm-up: exercises every code path that will be measured; results are discarded. */
    private static void warmUp(SuiteConfig cfg, Consumer<String> log) {
        log.accept("warm-up (" + cfg.warmupPasses() + " passes, results discarded)");
        int size = Math.max(cfg.latencySizes().get(0), Math.min(2_000, cfg.latencySizes().get(0) * 2));
        for (int i = 0; i < cfg.warmupPasses(); i++) {
            LatencyBenchmark.measureRun(size, 250, cfg.seed() - 7 - i);
            MergeBenchmark.one(200, 60, 0.5);
            ClusterSnapshot s = ClusterSnapshot.build(4, 400, 60, cfg.seed() - 11 - i);
            SyncBenchmark.runOne(s, Mode.DELTA);
            SyncBenchmark.runOne(s, Mode.FULL);
        }
        System.gc();
    }

    // ------------------------------------------------------------------ outputs

    public static void writeAll(Results r, Path dir, Consumer<String> log) throws IOException {
        Files.createDirectories(dir);
        List<ResultTable> tables = new ArrayList<>(List.of(r.latency(), r.merge(), r.sync().summary, r.sync().runs, r.orders(),
                r.memory(), r.validation().toTable()));
        Map<String, String> fileNames = Map.of("latency", "latency_throughput", "merge", "merge", "sync_summary", "sync_summary",
                "sync_runs", "sync_runs", "orders", "sync_orders", "memory", "memory", "validation", "validation");
        StringBuilder json = new StringBuilder("{\"environment\":").append(ResultTable.jsonValue(r.env()));
        json.append(",\"configuration\":").append(ResultTable.jsonValue(configMap(r.cfg())));
        json.append(",\"durationSeconds\":").append(r.totalMillis() / 1000.0);
        for (ResultTable t : tables) {
            String file = fileNames.get(t.name());
            write(dir.resolve(file + ".csv"), t.toCsv());
            json.append(",\"").append(t.name()).append("\":").append(t.toJson());
        }
        json.append(",\"skipped\":").append(ResultTable.jsonValue(r.sync().skipped)).append('}');
        write(dir.resolve("results.json"), json.toString());
        write(dir.resolve("environment.json"), ResultTable.jsonValue(r.env()));
        Map<String, String> charts = charts(r);
        for (Map.Entry<String, String> e : charts.entrySet()) write(dir.resolve(e.getKey() + ".svg"), e.getValue());
        write(dir.resolve("REPORT.md"), ReportWriter.render(r, charts.keySet()));
        log.accept("wrote " + tables.size() + " CSV files, results.json, environment.json, " + charts.size() + " SVG graphs, REPORT.md to " + dir.toAbsolutePath());
    }

    private static void write(Path p, String content) throws IOException {
        Files.writeString(p, content, StandardCharsets.UTF_8);
    }

    static Map<String, Object> configMap(SuiteConfig c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("profile", c.profile());
        m.put("seed", c.seed());
        m.put("latencyDatasetSizes", c.latencySizes());
        m.put("latencyRepetitions", c.latencyReps());
        m.put("latencySamplesPerRepetition", c.latencyMinSamples() + ".." + c.latencyMaxSamples());
        m.put("warmupPasses", c.warmupPasses());
        m.put("peerCounts", c.peerCounts());
        m.put("syncDatasetSizes", c.syncSizes());
        m.put("syncOfflineOpsPerPeer", c.syncOpsPerPeer());
        m.put("syncRepetitions", c.syncReps());
        m.put("largeDatasetMaxPeers", c.largeSyncMaxPeers());
        m.put("mergeDatasetSizes", c.mergeSizes());
        m.put("mergeOpsPerPeer", c.mergeOpsPerPeer());
        m.put("mergeConflictRatios", c.conflictRatios());
        m.put("mergeRepetitions", c.mergeReps());
        m.put("orderPeerCounts", c.orderPeerCounts());
        m.put("orderBaseRows", c.orderBaseSize());
        m.put("randomOrders", c.randomOrders());
        m.put("memoryDatasetSizes", c.memorySizes());
        return m;
    }

    // ------------------------------------------------------------------ charts

    static double num(Map<String, Object> row, String key) {
        Object o = row.get(key);
        return o instanceof Number n ? n.doubleValue() : Double.NaN;
    }

    private static Double boxed(Map<String, Object> row, String key) {
        double d = num(row, key);
        return Double.isNaN(d) ? null : d;
    }

    static List<Map<String, Object>> where(ResultTable t, Object... kv) {
        List<Map<String, Object>> out = new ArrayList<>();
        outer:
        for (Map<String, Object> r : t.rows()) {
            for (int i = 0; i < kv.length; i += 2) {
                Object have = r.get((String) kv[i]);
                Object want = kv[i + 1];
                boolean eq = have instanceof Number a && want instanceof Number b ? a.doubleValue() == b.doubleValue() : String.valueOf(have).equals(String.valueOf(want));
                if (!eq) continue outer;
            }
            out.add(r);
        }
        return out;
    }

    static String conditions(Results r, String extra) {
        Map<String, Object> e = r.env();
        return extra + " · JDK " + e.get("javaVersion") + " · " + e.get("availableProcessors") + " CPU core(s) · max heap "
                + e.get("maxHeapMB") + " MB · profile " + r.cfg().profile() + " · seed " + r.cfg().seed();
    }

    public static Map<String, String> charts(Results r) {
        Map<String, String> g = new LinkedHashMap<>();
        SuiteConfig cfg = r.cfg();
        if (!r.latency().rows().isEmpty()) {
            List<String> cats = cfg.latencySizes().stream().map(SuiteConfig::label).toList();
            String x = "dataset size (student rows at the start of the measurement)";
            String cond = conditions(r, "statement latency via Peer.execute, " + cfg.latencyReps() + " repetitions pooled");
            g.put("latency_median_vs_dataset_size", SuiteCharts.lines("Statement latency vs dataset size (median)", cond, x,
                    "median latency per statement (µs, log scale)", cats, latencySeries(r, "median_us"), true));
            g.put("latency_p95_vs_dataset_size", SuiteCharts.lines("Statement latency vs dataset size (P95)", cond, x,
                    "95th-percentile latency per statement (µs, log scale)", cats, latencySeries(r, "p95_us"), true));
            g.put("throughput_vs_dataset_size", SuiteCharts.lines("Throughput vs dataset size", conditions(r, "sequential single-threaded Peer.execute"),
                    x, "throughput (statements per second, log scale)", cats, latencySeries(r, "throughput_ops_per_s"), true));
        }
        if (!r.sync().summary.rows().isEmpty()) {
            List<Integer> peerCounts = cfg.peerCounts();
            int mid = cfg.syncSizes().get(cfg.syncSizes().size() / 2);
            int fixedPeers = peerCounts.contains(4) ? 4 : peerCounts.get(peerCounts.size() - 1);
            ResultTable s = r.sync().summary;
            String cond = conditions(r, "median of " + cfg.syncReps() + " runs, " + cfg.syncOpsPerPeer() + " conflicting offline ops/peer");

            g.put("sync_payload_vs_peers", SuiteCharts.bars("Synchronization payload: delta-only vs full transfer, by peer count",
                    cond + " · base dataset " + SuiteConfig.label(mid) + " rows", "number of peers", "bytes put on the wire per full synchronization round (log scale)",
                    peerCounts.stream().map(String::valueOf).toList(), payloadSeries(s, peerCounts, true, mid), true));
            List<Integer> sizes = cfg.syncSizes().stream().filter(sz -> !where(s, "peers", fixedPeers, "base_rows", sz).isEmpty()).toList();
            g.put("sync_payload_vs_dataset", SuiteCharts.bars("Synchronization payload: delta-only vs full transfer, by dataset size",
                    cond + " · " + fixedPeers + " peers", "base dataset size (student rows)", "bytes put on the wire per full synchronization round (log scale)",
                    sizes.stream().map(SuiteConfig::label).toList(), payloadSeries(s, sizes, false, fixedPeers), true));

            List<String> pc = peerCounts.stream().map(String::valueOf).toList();
            g.put("merge_time_vs_peers", SuiteCharts.lines("Merge performance vs number of peers",
                    conditions(r, "median of " + cfg.syncReps() + " runs, summed over all peers and transfers") + " · base dataset " + SuiteConfig.label(mid) + " rows",
                    "number of peers", "time summed over all peers (ms, log scale)", pc, List.of(
                            col("merge, DELTA-only", s, peerCounts, "DELTA", mid, "merge_ms_median", true),
                            col("merge, FULL transfer", s, peerCounts, "FULL", mid, "merge_ms_median", true),
                            col("conflict resolution (subset of merge), DELTA", s, peerCounts, "DELTA", mid, "conflict_resolution_ms_median", true),
                            col("post-merge constraint audit, DELTA", s, peerCounts, "DELTA", mid, "integrity_audit_ms_median", true)), true));
            List<Double> dLo = new ArrayList<>();
            List<Double> dHi = new ArrayList<>();
            List<Double> fLo = new ArrayList<>();
            List<Double> fHi = new ArrayList<>();
            for (int p : peerCounts) {
                var d = where(s, "strategy", "DELTA", "peers", p, "base_rows", mid);
                var f = where(s, "strategy", "FULL", "peers", p, "base_rows", mid);
                dLo.add(d.isEmpty() ? null : boxed(d.get(0), "sync_ms_min"));
                dHi.add(d.isEmpty() ? null : boxed(d.get(0), "sync_ms_max"));
                fLo.add(f.isEmpty() ? null : boxed(f.get(0), "sync_ms_min"));
                fHi.add(f.isEmpty() ? null : boxed(f.get(0), "sync_ms_max"));
            }
            Series d = col("DELTA-only (median, whiskers = min/max)", s, peerCounts, "DELTA", mid, "sync_ms_median", true);
            Series f = col("FULL transfer (median, whiskers = min/max)", s, peerCounts, "FULL", mid, "sync_ms_median", true);
            g.put("sync_time_vs_peers", SuiteCharts.lines("Synchronization wall-clock time vs number of peers",
                    cond + " · base dataset " + SuiteConfig.label(mid) + " rows · in-process, no network latency", "number of peers",
                    "time for one full synchronization round (ms, log scale)", pc,
                    List.of(new Series(d.name(), d.values(), dLo, dHi), new Series(f.name(), f.values(), fLo, fHi)), true));
        }
        if (!r.merge().rows().isEmpty()) {
            int base = cfg.mergeSizes().get(cfg.mergeSizes().size() - 1);
            int w = cfg.mergeOpsPerPeer().get(cfg.mergeOpsPerPeer().size() - 1);
            List<Double> ratios = cfg.conflictRatios();
            List<String> cats = ratios.stream().map(x -> Math.round(x * 100) + "%").toList();
            List<Series> ser = new ArrayList<>();
            for (String path : List.of("rebuild (B receives A)", "incremental (A receives B)")) {
                for (String metric : List.of("merge_ms_median", "conflict_resolution_ms_median")) {
                    List<Double> vals = new ArrayList<>();
                    for (double ratio : ratios) {
                        var rows = where(r.merge(), "path", path, "base_rows", base, "ops_per_peer", w, "conflict_ratio", ratio);
                        vals.add(rows.isEmpty() ? null : boxed(rows.get(0), metric));
                    }
                    ser.add(new Series((metric.startsWith("merge") ? "merge total" : "conflict resolution") + ", " + path.split(" ")[0], vals));
                }
            }
            g.put("merge_cost_vs_conflict_ratio", SuiteCharts.lines("CRDT merge cost vs fraction of conflicting operations",
                    conditions(r, "2 peers, base " + SuiteConfig.label(base) + " rows, " + w + " INSERTs per peer, median of " + cfg.mergeReps() + " runs"),
                    "fraction of each peer's INSERTs that collide with the other peer's (PK + UNIQUE)", "time to merge one delta (ms)", cats, ser, false));
        }
        if (!r.orders().rows().isEmpty()) {
            int peers = cfg.orderPeerCounts().get(cfg.orderPeerCounts().size() - 1);
            var rows = where(r.orders(), "peers", peers);
            List<String> cats = new ArrayList<>();
            List<Double> vals = new ArrayList<>();
            int rnd = 0;
            for (Map<String, Object> row : rows) {
                String kind = String.valueOf(row.get("order_kind"));
                cats.add(kind.startsWith("random") ? "random " + (++rnd) : kind);
                vals.add(boxed(row, "sync_ms"));
            }
            String hash = rows.isEmpty() ? "" : String.valueOf(rows.get(0).get("final_hash_prefix"));
            boolean same = rows.stream().map(x -> String.valueOf(x.get("final_hash_prefix"))).distinct().count() == 1;
            g.put("sync_time_by_order", SuiteCharts.bars("Synchronization time for different sync orders",
                    conditions(r, peers + " peers, base " + SuiteConfig.label(cfg.orderBaseSize()) + " rows, concurrent conflicting writes") + " · final state hash "
                            + (same ? "identical for all " + rows.size() + " orders (" + hash + ")" : "DIFFERS between orders"),
                    "synchronization order", "time for one full synchronization round (ms)", cats, List.of(new Series("DELTA-only", vals)), false));
        }
        return g;
    }

    private static List<Series> latencySeries(Results r, String metric) {
        List<Series> out = new ArrayList<>();
        for (String op : LatencyBenchmark.OPS) {
            List<Double> vals = new ArrayList<>();
            for (int size : r.cfg().latencySizes()) {
                var rows = where(r.latency(), "operation", op, "dataset_rows", size);
                vals.add(rows.isEmpty() ? null : boxed(rows.get(0), metric));
            }
            out.add(new Series(op, vals));
        }
        return out;
    }

    private static Series col(String name, ResultTable t, List<Integer> peers, String strategy, int size, String metric, boolean byPeers) {
        List<Double> vals = new ArrayList<>();
        for (int p : peers) {
            var rows = where(t, "strategy", strategy, "peers", p, "base_rows", size);
            vals.add(rows.isEmpty() ? null : boxed(rows.get(0), metric));
        }
        return new Series(name, vals);
    }

    /** byPeers: x = peers (dataset fixed = fixedValue); otherwise x = dataset sizes (peers fixed = fixedValue). */
    private static List<Series> payloadSeries(ResultTable t, List<Integer> xs, boolean byPeers, int fixedValue) {
        List<Double> delta = new ArrayList<>();
        List<Double> full = new ArrayList<>();
        List<Double> db = new ArrayList<>();
        for (int x : xs) {
            int peers = byPeers ? x : fixedValue;
            int size = byPeers ? fixedValue : x;
            var d = where(t, "strategy", "DELTA", "peers", peers, "base_rows", size);
            var f = where(t, "strategy", "FULL", "peers", peers, "base_rows", size);
            delta.add(d.isEmpty() ? null : boxed(d.get(0), "payload_bytes_median"));
            full.add(f.isEmpty() ? null : boxed(f.get(0), "payload_bytes_median"));
            db.add(d.isEmpty() ? null : boxed(d.get(0), "database_snapshot_bytes"));
        }
        return List.of(new Series("DELTA-only (ANVIL)", delta), new Series("FULL transfer (entire operation log)", full),
                new Series("serialized final database (reference)", db));
    }
}
