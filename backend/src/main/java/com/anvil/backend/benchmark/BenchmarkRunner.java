package com.anvil.backend.benchmark;

import com.anvil.backend.constraint.FkPolicy;
import com.anvil.backend.operationlog.OperationJson;
import com.anvil.backend.peer.Peer;
import com.anvil.backend.simulation.Cluster;
import com.anvil.backend.synchronization.SyncEngine.Mode;
import com.anvil.backend.synchronization.SyncReport;
import com.anvil.backend.validation.StateHasher;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Measures ANVIL synchronization. EVERY number here is measured by actually running the
 * workload (System.nanoTime, real byte counts); nothing is estimated or hard-coded.
 *
 * <p>Scenario per measurement: N peers share {@code base} operations of history, then each peer
 * works offline ({@code opsPerPeer} INSERTs, some of which collide with other peers), then all
 * peers synchronize. The same scenario is run with DELTA sync (ANVIL) and FULL sync (every
 * transfer ships the sender's entire log) so the two strategies can be compared.
 */
public final class BenchmarkRunner {

    public record Config(List<Integer> opsPerPeer, List<Integer> peerCounts, List<Integer> conflictsPerPeer,
                         int baseHistory, int repetitions) {
        public static Config standard() {
            return new Config(List.of(50, 100, 200, 400, 800), List.of(2, 3, 4, 6, 8), List.of(0, 10, 25, 50, 100), 300, 3);
        }

        public static Config quick() {
            return new Config(List.of(25, 50, 100, 200), List.of(2, 3, 4, 5), List.of(0, 5, 10, 20), 100, 2);
        }
    }

    /** One measured run (median of the repetitions). */
    public record Measurement(String series, String mode, int peers, int baseOps, int opsPerPeer, int newOps,
                              int conflicts, double syncMs, double mergeMs, int opsShipped, long payloadBytes,
                              long fullLogBytes, long fullDatabaseBytes, double verifyMs, boolean converged,
                              boolean valid) {
    }

    public record Report(String generatedAt, Config config, List<Measurement> measurements,
                         Map<String, String> graphs, String notes) {
    }

    // ------------------------------------------------------------------ public API

    public static Report run(Config cfg) {
        for (int i = 0; i < 4; i++) {                    // warm-up (JIT), results discarded
            measureOnce(3, 60, 60, 3, Mode.DELTA);
            measureOnce(3, 60, 60, 3, Mode.FULL);
        }
        List<Measurement> all = new ArrayList<>();
        int midPeers = 3;
        int midOps = cfg.opsPerPeer().get(Math.min(1, cfg.opsPerPeer().size() - 1));
        for (int ops : cfg.opsPerPeer()) {
            int conflicts = ops / 20;
            for (Mode m : Mode.values()) all.add(median("ops", m, midPeers, cfg.baseHistory(), ops, conflicts, cfg.repetitions()));
        }
        for (int peers : cfg.peerCounts()) {
            for (Mode m : Mode.values()) all.add(median("peers", m, peers, cfg.baseHistory(), midOps, midOps / 20, cfg.repetitions()));
        }
        int confOps = cfg.opsPerPeer().get(cfg.opsPerPeer().size() / 2);
        for (int conflicts : cfg.conflictsPerPeer()) {
            all.add(median("conflicts", Mode.DELTA, midPeers, cfg.baseHistory(), confOps, Math.min(conflicts, confOps), cfg.repetitions()));
        }
        return new Report(Instant.now().toString(), cfg, all, graphs(all),
                "All values were measured on this machine during this run. FULL = every transfer ships the sender's "
                        + "entire operation log (full-state baseline); DELTA = only operations above the receiver's version vector.");
    }

    public static Map<String, String> graphs(List<Measurement> all) {
        Map<String, String> g = new LinkedHashMap<>();
        g.put("operations_vs_sync_time", SvgChart.line("Operations vs synchronization time", "new operations (all peers)", "sync time (ms)",
                List.of(series("ops", "DELTA (ANVIL)", Mode.DELTA, all, m -> m.newOps(), m -> m.syncMs()),
                        series("ops", "FULL sync", Mode.FULL, all, m -> m.newOps(), m -> m.syncMs()))));
        g.put("peers_vs_sync_time", SvgChart.line("Number of peers vs synchronization time", "peers", "sync time (ms)",
                List.of(series("peers", "DELTA (ANVIL)", Mode.DELTA, all, m -> m.peers(), m -> m.syncMs()),
                        series("peers", "FULL sync", Mode.FULL, all, m -> m.peers(), m -> m.syncMs()))));
        g.put("operations_vs_delta_size", SvgChart.line("Operations vs payload size", "new operations (all peers)", "bytes shipped",
                List.of(series("ops", "DELTA payload", Mode.DELTA, all, m -> m.newOps(), m -> m.payloadBytes()),
                        series("ops", "FULL payload", Mode.FULL, all, m -> m.newOps(), m -> m.payloadBytes()),
                        series("ops", "serialized database", Mode.DELTA, all, m -> m.newOps(), m -> m.fullDatabaseBytes()))));
        g.put("conflicts_vs_merge_time", SvgChart.line("Conflicts vs merge time", "conflicts detected", "merge time (ms)",
                List.of(series("conflicts", "DELTA (ANVIL)", Mode.DELTA, all, m -> m.conflicts(), m -> m.mergeMs()))));
        return g;
    }

    /** Writes measurements.csv and the four SVG graphs into {@code dir}. */
    public static void export(Report r, Path dir) throws IOException {
        Files.createDirectories(dir);
        StringBuilder csv = new StringBuilder("series,mode,peers,baseOps,opsPerPeer,newOps,conflicts,syncMs,mergeMs,opsShipped,payloadBytes,fullLogBytes,fullDatabaseBytes,verifyMs,converged,valid\n");
        for (Measurement m : r.measurements()) {
            csv.append(String.join(",", m.series(), m.mode(), String.valueOf(m.peers()), String.valueOf(m.baseOps()),
                    String.valueOf(m.opsPerPeer()), String.valueOf(m.newOps()), String.valueOf(m.conflicts()),
                    String.format(java.util.Locale.ROOT, "%.3f", m.syncMs()), String.format(java.util.Locale.ROOT, "%.3f", m.mergeMs()),
                    String.valueOf(m.opsShipped()), String.valueOf(m.payloadBytes()), String.valueOf(m.fullLogBytes()),
                    String.valueOf(m.fullDatabaseBytes()), String.format(java.util.Locale.ROOT, "%.3f", m.verifyMs()),
                    String.valueOf(m.converged()), String.valueOf(m.valid()))).append('\n');
        }
        Files.writeString(dir.resolve("measurements.csv"), csv.toString(), StandardCharsets.UTF_8);
        for (Map.Entry<String, String> e : r.graphs().entrySet()) {
            Files.writeString(dir.resolve(e.getKey() + ".svg"), e.getValue(), StandardCharsets.UTF_8);
        }
    }

    // ------------------------------------------------------------------ measuring

    private interface Metric {
        double of(Measurement m);
    }

    private static SvgChart.Series series(String name, String label, Mode mode, List<Measurement> all, Metric x, Metric y) {
        List<double[]> pts = new ArrayList<>();
        for (Measurement m : all) {
            if (m.series().equals(name) && m.mode().equals(mode.name())) pts.add(new double[] {x.of(m), y.of(m)});
        }
        pts.sort((a, b) -> Double.compare(a[0], b[0]));
        return new SvgChart.Series(label, pts);
    }

    private static Measurement median(String series, Mode mode, int peers, int base, int ops, int conflicts, int reps) {
        List<Measurement> runs = new ArrayList<>();
        for (int i = 0; i < Math.max(1, reps); i++) runs.add(measureOnce(peers, base, ops, conflicts, mode));
        Measurement mid = runs.stream().sorted((a, b) -> Double.compare(a.syncMs(), b.syncMs())).toList().get(runs.size() / 2);
        double merge = runs.stream().mapToDouble(Measurement::mergeMs).sorted().toArray()[runs.size() / 2];
        return new Measurement(series, mode.name(), mid.peers(), mid.baseOps(), mid.opsPerPeer(), mid.newOps(), mid.conflicts(),
                mid.syncMs(), merge, mid.opsShipped(), mid.payloadBytes(), mid.fullLogBytes(), mid.fullDatabaseBytes(),
                mid.verifyMs(), runs.stream().allMatch(Measurement::converged), runs.stream().allMatch(Measurement::valid));
    }

    /** One real run of the scenario. */
    static Measurement measureOnce(int peers, int base, int opsPerPeer, int conflictsPerPeer, Mode mode) {
        Cluster c = new Cluster(peers, FkPolicy.CASCADE_DELETE);
        Peer first = c.peers().get(0);
        first.execute("CREATE TABLE item (id INT PRIMARY KEY, label TEXT UNIQUE, owner TEXT)");
        for (int j = 0; j < base; j++) first.execute("INSERT INTO item VALUES (" + j + ", 'base-" + j + "', 'A')");
        c.syncAll();                                                    // shared history, not measured
        c.setMode(mode);

        int index = 0;
        for (Peer p : c.peers()) {                                      // offline work
            for (int j = 0; j < opsPerPeer; j++) {
                boolean shared = j < conflictsPerPeer;
                long id = shared ? 500_000L + j : 1_000_000L * (index + 1) + j;
                String label = shared ? "shared-" + j : "p" + index + "-" + j;
                p.execute("INSERT INTO item VALUES (" + id + ", '" + label + "', '" + p.id() + "')");
            }
            index++;
        }

        long t0 = System.nanoTime();
        List<SyncReport> reports = c.syncAll();
        long syncNanos = System.nanoTime() - t0;

        long merge = 0;
        long bytes = 0;
        long shipped = 0;
        for (SyncReport r : reports) {
            merge += r.mergeNanos();
            bytes += r.payloadBytes();
            shipped += r.opsShipped();
        }
        long v0 = System.nanoTime();
        boolean converged = c.converged();
        boolean valid = c.allValid();
        double verifyMs = (System.nanoTime() - v0) / 1e6;

        Peer ref = c.peers().get(0);
        long fullLog = OperationJson.byteSize(OperationJson.toJson(ref.log().allOps()));
        long fullDb = StateHasher.canonical(ref.replica().state()).getBytes(StandardCharsets.UTF_8).length;
        return new Measurement("", mode.name(), peers, base, opsPerPeer, peers * opsPerPeer, ref.replica().conflicts().size(),
                syncNanos / 1e6, merge / 1e6, (int) shipped, bytes, fullLog, fullDb, verifyMs, converged, valid);
    }
}
