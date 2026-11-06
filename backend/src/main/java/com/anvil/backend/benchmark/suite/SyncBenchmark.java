package com.anvil.backend.benchmark.suite;

import com.anvil.backend.conflict.Conflict;
import com.anvil.backend.peer.Peer;
import com.anvil.backend.peer.ReplicaState;
import com.anvil.backend.simulation.Cluster;
import com.anvil.backend.synchronization.SyncEngine.Mode;
import com.anvil.backend.synchronization.SyncReport;
import com.anvil.backend.validation.StateHasher;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * DELTA-only versus full transfer, for 2/4/8/16 peers and several dataset sizes.
 *
 * <p>For every (peers, dataset, repetition) a pre-sync {@link ClusterSnapshot} is generated once with a
 * seeded conflicting workload and then restored separately for each strategy, so both strategies start
 * from identical operation sets. Before any timing is compared the suite checks that both strategies
 * produced the same final state hash on every peer and that the state is constraint-valid.
 */
public final class SyncBenchmark {
    private SyncBenchmark() {
    }

    /** Everything measured in one synchronization run. */
    record Run(Mode mode, double syncMs, double mergeMs, double applyMs, double conflictMs, double integrityMs,
               int transfers, long opsShipped, long opsNew, long payloadBytes, long rebuilds,
               Map<String, Integer> conflictsByType, int conflicts, String hash, boolean converged, boolean valid,
               boolean faithfulRestore, boolean divergedBefore, long dbBytes) {
    }

    public static final class Output {
        public final ResultTable summary = new ResultTable("sync_summary", "strategy", "peers", "base_rows", "offline_ops",
                "repetitions", "sync_ms_median", "sync_ms_min", "sync_ms_max", "merge_ms_median", "apply_ms_median",
                "conflict_resolution_ms_median", "integrity_audit_ms_median", "transfers", "ops_shipped_median",
                "ops_new_median", "payload_bytes_median", "payload_bytes_min", "payload_bytes_max", "state_rebuilds_median",
                "conflicts_median", "conflicts_primary_key", "conflicts_unique", "conflicts_foreign_key",
                "database_snapshot_bytes", "final_hash_prefix", "equivalent_to_other_strategy", "converged_and_valid");
        public final ResultTable runs = new ResultTable("sync_runs", "strategy", "peers", "base_rows", "repetition", "seed",
                "sync_ms", "merge_ms", "apply_ms", "conflict_resolution_ms", "integrity_audit_ms", "transfers", "ops_shipped",
                "ops_new", "payload_bytes", "state_rebuilds", "conflicts", "final_hash_prefix", "converged", "valid");
        public final List<String> skipped = new ArrayList<>();
    }

    public static Output run(SuiteConfig cfg, Validation v, Consumer<String> log) {
        Output out = new Output();
        for (int peers : cfg.peerCounts()) {
            for (int size : cfg.syncSizes()) {
                if (size >= 50_000 && peers > cfg.largeSyncMaxPeers()) {
                    out.skipped.add(peers + " peers x " + SuiteConfig.label(size) + " rows (memory/time: " + peers
                            + " replicas of a " + SuiteConfig.label(size) + "-row dataset exceed the 4 GB test machine's budget for repeated runs)");
                    continue;
                }
                log.accept("  sync: " + peers + " peers, base " + SuiteConfig.label(size) + " rows, " + cfg.syncOpsPerPeer() + " offline ops/peer");
                config(cfg, peers, size, out, v);
            }
        }
        return out;
    }

    private static void config(SuiteConfig cfg, int peers, int size, Output out, Validation v) {
        List<Run> delta = new ArrayList<>();
        List<Run> full = new ArrayList<>();
        boolean equivalent = true;
        int offlineOps = 0;
        for (int rep = 0; rep < cfg.syncReps(); rep++) {
            long seed = cfg.seed() + rep;
            ClusterSnapshot snap = ClusterSnapshot.build(peers, size, cfg.syncOpsPerPeer(), seed);
            offlineOps = snap.offlineOps();
            Run d;
            Run f;
            if (rep % 2 == 0) {                                          // alternate order to cancel ordering bias
                d = runOne(snap, Mode.DELTA);
                f = runOne(snap, Mode.FULL);
            } else {
                f = runOne(snap, Mode.FULL);
                d = runOne(snap, Mode.DELTA);
            }
            equivalent &= d.hash().equals(f.hash());
            delta.add(d);
            full.add(f);
            out.runs.add("DELTA", peers, size, rep, seed, d.syncMs(), d.mergeMs(), d.applyMs(), d.conflictMs(), d.integrityMs(),
                    d.transfers(), d.opsShipped(), d.opsNew(), d.payloadBytes(), d.rebuilds(), d.conflicts(), d.hash().substring(0, 12), d.converged(), d.valid());
            out.runs.add("FULL", peers, size, rep, seed, f.syncMs(), f.mergeMs(), f.applyMs(), f.conflictMs(), f.integrityMs(),
                    f.transfers(), f.opsShipped(), f.opsNew(), f.payloadBytes(), f.rebuilds(), f.conflicts(), f.hash().substring(0, 12), f.converged(), f.valid());
        }
        boolean allOk = true;
        boolean faithful = true;
        boolean diverged = true;
        for (Run r : concat(delta, full)) {
            allOk &= r.converged() && r.valid();
            faithful &= r.faithfulRestore();
            diverged &= r.divergedBefore();
        }
        String tag = peers + " peers / " + SuiteConfig.label(size) + " rows";
        v.add("equivalent_final_state[" + tag + "]", equivalent, "DELTA and FULL ended with identical state hashes in every repetition");
        v.add("converged_and_valid[" + tag + "]", allOk, "all peers equal and PK/UNIQUE/FK/NOT NULL audit clean after sync, both strategies");
        v.add("faithful_snapshot_restore[" + tag + "]", faithful, "restored pre-sync peer hashes equal the generated workload's");
        v.add("peers_diverged_before_sync[" + tag + "]", diverged, "peers had different states before synchronization");
        int total = delta.get(0).conflicts();
        long snapshotBytes = delta.get(0).dbBytes();
        summarize(out, "DELTA", peers, size, offlineOps, delta, equivalent, allOk, snapshotBytes);
        summarize(out, "FULL", peers, size, offlineOps, full, equivalent, allOk, snapshotBytes);
        v.add("genuine_conflicts[" + tag + "]", total > 0, delta.get(0).conflicts() + " conflicts in repetition 0 (" + delta.get(0).conflictsByType() + ")");
    }

    private static List<Run> concat(List<Run> a, List<Run> b) {
        List<Run> l = new ArrayList<>(a);
        l.addAll(b);
        return l;
    }

    private static void summarize(Output out, String strategy, int peers, int size, int offlineOps, List<Run> runs,
                                  boolean equivalent, boolean ok, long snapshotBytes) {
        double[] sync = runs.stream().mapToDouble(Run::syncMs).toArray();
        double[] payload = runs.stream().mapToDouble(r -> r.payloadBytes()).toArray();
        Run first = runs.get(0);
        out.summary.add(strategy, peers, size, offlineOps, runs.size(), Stats.median(sync), Stats.min(sync), Stats.max(sync),
                Stats.median(runs.stream().mapToDouble(Run::mergeMs).toArray()),
                Stats.median(runs.stream().mapToDouble(Run::applyMs).toArray()),
                Stats.median(runs.stream().mapToDouble(Run::conflictMs).toArray()),
                Stats.median(runs.stream().mapToDouble(Run::integrityMs).toArray()),
                first.transfers(),
                (long) Stats.median(runs.stream().mapToDouble(Run::opsShipped).toArray()),
                (long) Stats.median(runs.stream().mapToDouble(Run::opsNew).toArray()),
                (long) Stats.median(payload), (long) Stats.min(payload), (long) Stats.max(payload),
                (long) Stats.median(runs.stream().mapToDouble(Run::rebuilds).toArray()),
                (long) Stats.median(runs.stream().mapToDouble(Run::conflicts).toArray()),
                first.conflictsByType().getOrDefault("PRIMARY_KEY", 0), first.conflictsByType().getOrDefault("UNIQUE", 0),
                first.conflictsByType().getOrDefault("FOREIGN_KEY", 0), snapshotBytes, first.hash().substring(0, 12),
                equivalent, ok);
    }

    /** Restores the snapshot, synchronizes everyone with the given strategy, measures everything. */
    static Run runOne(ClusterSnapshot snap, Mode mode) {
        Cluster c = snap.restore();
        boolean faithful = true;
        for (Peer p : c.peers()) faithful &= p.stateHash().equals(snap.preSyncHashes().get(p.id()));
        boolean diverged = c.hashes().values().stream().distinct().count() > 1;
        c.setMode(mode);
        List<ReplicaState.Metrics> before = new ArrayList<>();
        List<Long> integrityBefore = new ArrayList<>();
        for (Peer p : c.peers()) {
            before.add(p.replica().metrics());
            integrityBefore.add(p.integrityNanos());
        }
        System.gc();
        long t0 = System.nanoTime();
        List<SyncReport> reports = c.syncAll();
        long syncNanos = System.nanoTime() - t0;

        long merge = 0;
        long bytes = 0;
        long shipped = 0;
        long fresh = 0;
        for (SyncReport r : reports) {
            merge += r.mergeNanos();
            bytes += r.payloadBytes();
            shipped += r.opsShipped();
            fresh += r.opsNew();
        }
        long apply = 0;
        long conflict = 0;
        long rebuilds = 0;
        long integrity = 0;
        int i = 0;
        for (Peer p : c.peers()) {
            ReplicaState.Metrics m = p.replica().metrics();
            apply += m.applyNanos() - before.get(i).applyNanos();
            conflict += m.conflictNanos() - before.get(i).conflictNanos();
            rebuilds += m.rebuilds() - before.get(i).rebuilds();
            integrity += p.integrityNanos() - integrityBefore.get(i);
            i++;
        }
        Map<String, Integer> byType = new TreeMap<>();
        int conflicts = 0;
        for (Conflict k : c.peers().get(0).replica().conflicts()) {
            byType.merge(k.type().name(), 1, Integer::sum);
            conflicts++;
        }
        boolean converged = c.converged();
        boolean valid = c.allValid();
        return new Run(mode, syncNanos / 1e6, merge / 1e6, apply / 1e6, conflict / 1e6, integrity / 1e6, reports.size(), shipped, fresh,
                bytes, rebuilds, byType, conflicts, c.peers().get(0).stateHash(), converged, valid, faithful, diverged,
                StateHasher.canonical(c.peers().get(0).replica().state()).getBytes(StandardCharsets.UTF_8).length);
    }
}
