package com.anvil.backend.benchmark.suite;

import com.anvil.backend.constraint.FkPolicy;
import com.anvil.backend.operationlog.Operation;
import com.anvil.backend.peer.MergeResult;
import com.anvil.backend.peer.Peer;
import com.anvil.backend.peer.ReplicaState;
import com.anvil.backend.simulation.Cluster;
import com.anvil.backend.simulation.SimulatedTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Isolated CRDT merge cost, with and without conflicts. Two peers share a base dataset, each performs
 * W offline INSERTs of which a controlled fraction collides with the other peer's INSERTs (same primary
 * key and email), then one delta is merged and the time is split into its components.
 *
 * <p>Peer A acts first, then peer B, so A's operations all sort BEFORE B's:
 * <ul>
 *   <li><b>rebuild</b> path: B receives A's delta - operations sort before B's own, so B replays its whole log;</li>
 *   <li><b>incremental</b> path: A receives B's delta - operations sort after everything A has, so they are simply appended.</li>
 * </ul>
 */
public final class MergeBenchmark {
    private MergeBenchmark() {
    }

    public static ResultTable run(SuiteConfig cfg, java.util.function.Consumer<String> log) {
        ResultTable t = new ResultTable("merge", "path", "base_rows", "ops_per_peer", "conflict_ratio", "repetitions",
                "delta_ops", "conflicts_found", "merge_ms_median", "merge_ms_min", "merge_ms_max", "apply_ms_median",
                "conflict_resolution_ms_median", "integrity_audit_ms_median", "merge_us_per_op_median",
                "conflict_resolution_us_per_conflict_median", "rebuilt_state", "final_hash_equal_and_valid");
        for (int base : cfg.mergeSizes()) {
            for (int w : cfg.mergeOpsPerPeer()) {
                for (double ratio : cfg.conflictRatios()) {
                    log.accept("  merge: base " + SuiteConfig.label(base) + ", " + w + " ops/peer, conflict ratio " + ratio);
                    one(base, w, ratio);                                    // warm repetition, discarded
                    List<Sample> rebuild = new ArrayList<>();
                    List<Sample> incremental = new ArrayList<>();
                    for (int rep = 0; rep < cfg.mergeReps(); rep++) {
                        System.gc();
                        Sample[] s = one(base, w, ratio);
                        rebuild.add(s[0]);
                        incremental.add(s[1]);
                    }
                    row(t, "rebuild (B receives A)", base, w, ratio, rebuild);
                    row(t, "incremental (A receives B)", base, w, ratio, incremental);
                }
            }
        }
        return t;
    }

    record Sample(int deltaOps, int conflicts, double mergeMs, double applyMs, double conflictMs, double integrityMs,
                  boolean rebuilt, boolean ok) {
    }

    private static void row(ResultTable t, String path, int base, int w, double ratio, List<Sample> s) {
        double[] merge = s.stream().mapToDouble(Sample::mergeMs).toArray();
        double mergeMed = Stats.median(merge);
        double conflictMed = Stats.median(s.stream().mapToDouble(Sample::conflictMs).toArray());
        int conflicts = s.get(0).conflicts();
        t.add(path, base, w, ratio, s.size(), s.get(0).deltaOps(), conflicts, mergeMed, Stats.min(merge), Stats.max(merge),
                Stats.median(s.stream().mapToDouble(Sample::applyMs).toArray()), conflictMed,
                Stats.median(s.stream().mapToDouble(Sample::integrityMs).toArray()),
                mergeMed * 1000.0 / s.get(0).deltaOps(),
                conflicts == 0 ? null : conflictMed * 1000.0 / conflicts,
                s.get(0).rebuilt(), s.stream().allMatch(Sample::ok));
    }

    /** One run: returns {rebuild-path sample, incremental-path sample}. */
    static Sample[] one(int base, int w, double ratio) {
        Cluster c = new Cluster(2, FkPolicy.CASCADE_DELETE, new SimulatedTime(1_000));
        BenchSchema.loadAndReplicate(c, base);
        int d = BenchSchema.departments(base);
        int contested = (int) Math.round(ratio * w);
        for (Peer p : c.peers()) {                                           // A acts first, then B
            for (int k = 0; k < w; k++) {
                if (k < contested) {
                    p.execute("INSERT INTO student VALUES (" + (OfflineWorkload.HOT_BASE + k) + ", 'hot-" + p.id() + "-" + k + "', 'hot" + k + "@bench.edu', " + (1 + k % d) + ")");
                } else {
                    long id = ("A".equals(p.id()) ? 1_000_000L : 2_000_000_000L) + k;
                    p.execute("INSERT INTO student VALUES (" + id + ", 'n" + id + "', 'p" + p.id() + "-" + k + "@bench.edu', " + (1 + k % d) + ")");
                }
            }
        }
        Peer a = c.peer("A");
        Peer b = c.peer("B");
        Sample rebuild = merge(b, a.log().missingFor(b.log().versionVector()));
        Sample incremental = merge(a, b.log().missingFor(a.log().versionVector()));
        boolean ok = a.stateHash().equals(b.stateHash()) && a.isValid() && b.isValid();
        return new Sample[] {withOk(rebuild, ok), withOk(incremental, ok)};
    }

    private static Sample withOk(Sample s, boolean ok) {
        return new Sample(s.deltaOps, s.conflicts, s.mergeMs, s.applyMs, s.conflictMs, s.integrityMs, s.rebuilt, ok);
    }

    private static Sample merge(Peer receiver, List<Operation> delta) {
        ReplicaState.Metrics before = receiver.replica().metrics();
        long integrityBefore = receiver.integrityNanos();
        MergeResult mr = receiver.receive(delta);
        ReplicaState.Metrics after = receiver.replica().metrics();
        return new Sample(delta.size(), mr.newConflicts().size(), mr.mergeNanos() / 1e6,
                (after.applyNanos() - before.applyNanos()) / 1e6, (after.conflictNanos() - before.conflictNanos()) / 1e6,
                (receiver.integrityNanos() - integrityBefore) / 1e6, mr.rebuilt(), true);
    }
}
