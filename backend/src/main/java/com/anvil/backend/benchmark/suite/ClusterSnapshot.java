package com.anvil.backend.benchmark.suite;

import com.anvil.backend.constraint.FkPolicy;
import com.anvil.backend.operationlog.Operation;
import com.anvil.backend.peer.Peer;
import com.anvil.backend.simulation.Cluster;
import com.anvil.backend.simulation.SimulatedTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The state of a cluster immediately BEFORE synchronization (shared base dataset + each peer's own
 * offline operations). It can be restored any number of times, so that DELTA and FULL synchronization,
 * and every synchronization order, start from provably identical operation sets.
 */
public final class ClusterSnapshot {
    private final int peers;
    private final List<Operation> baseOps;
    private final Map<String, List<Operation>> ownOps = new LinkedHashMap<>();
    private final Map<String, String> preSyncHashes = new LinkedHashMap<>();
    private final OfflineWorkload.Outcome outcome;
    private final int baseStudents;

    private ClusterSnapshot(int peers, int baseStudents, List<Operation> baseOps, OfflineWorkload.Outcome outcome) {
        this.peers = peers;
        this.baseStudents = baseStudents;
        this.baseOps = baseOps;
        this.outcome = outcome;
    }

    /** Generates the workload with real SQL on real peers and captures the pre-sync state. */
    public static ClusterSnapshot build(int peers, int baseStudents, int opsPerPeer, long seed) {
        Cluster c = new Cluster(peers, FkPolicy.CASCADE_DELETE, new SimulatedTime(1_000));
        BenchSchema.loadAndReplicate(c, baseStudents);
        List<Operation> base = c.peers().get(0).log().allOps();
        OfflineWorkload.Outcome out = OfflineWorkload.run(c, baseStudents, opsPerPeer, seed);
        ClusterSnapshot s = new ClusterSnapshot(peers, baseStudents, base, out);
        for (Peer p : c.peers()) {
            List<Operation> own = new ArrayList<>();
            for (Operation op : p.log().allOps()) if (op.peerId().equals(p.id())) own.add(op);
            s.ownOps.put(p.id(), own);
            s.preSyncHashes.put(p.id(), p.stateHash());
        }
        return s;
    }

    /** A fresh cluster in the exact pre-sync state. */
    public Cluster restore() {
        Cluster c = new Cluster(peers, FkPolicy.CASCADE_DELETE, new SimulatedTime(5_000_000));
        String first = c.peerIds().get(0);
        for (Peer p : c.peers()) {
            if (!p.id().equals(first)) p.receive(baseOps);
            p.receive(ownOps.get(p.id()));
        }
        return c;
    }

    public Map<String, String> preSyncHashes() { return preSyncHashes; }
    public OfflineWorkload.Outcome outcome() { return outcome; }
    public int baseStudents() { return baseStudents; }
    public int peers() { return peers; }

    /** Total number of distinct operations in the cluster (base + all offline). */
    public int totalOps() {
        int n = baseOps.size();
        for (var e : ownOps.entrySet()) n += e.getKey().equals("A") ? e.getValue().size() - baseOps.size() : e.getValue().size();
        return n;
    }

    List<Operation> baseOps() { return baseOps; }

    List<Operation> ownOps(String peerId) { return ownOps.get(peerId); }

    public int offlineOps() { return totalOps() - baseOps.size(); }
    public int baseOpCount() { return baseOps.size(); }
}
