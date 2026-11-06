package com.anvil.backend.simulation;

import com.anvil.backend.constraint.FkPolicy;
import com.anvil.backend.exception.PeerOfflineException;
import com.anvil.backend.exception.ResourceNotFoundException;
import com.anvil.backend.peer.Peer;
import com.anvil.backend.synchronization.NetworkFault;
import com.anvil.backend.synchronization.SyncEngine;
import com.anvil.backend.synchronization.SyncEngine.Mode;
import com.anvil.backend.synchronization.SyncReport;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Collectors;

/**
 * N simulated peers living in one JVM. Every peer is an independent {@link Peer} (own ID, HLC,
 * log and state); the cluster only decides who synchronizes with whom and in which order.
 *
 * <p>A "sync order" [p0, p1, ..., pk] means: p0&lt;-&gt;p1, p1&lt;-&gt;p2, ... (forward sweep) and then
 * back down the chain (backward sweep), so that information from every peer reaches every
 * other peer. Different orders send operations along different paths and in different
 * orders; ANVIL must end in the same state for all of them.
 */
public final class Cluster {
    private final Map<String, Peer> peers = new LinkedHashMap<>();
    private final SimulatedTime time;
    private final FkPolicy policy;
    private final SyncEngine engine = new SyncEngine();
    private final NetworkFault fault = new NetworkFault();
    private final List<SyncReport> history = new ArrayList<>();
    private Mode mode = Mode.DELTA;

    public Cluster(int peerCount, FkPolicy policy, SimulatedTime time) {
        if (peerCount < 1 || peerCount > 26) throw new IllegalArgumentException("peer count must be 1..26");
        this.policy = policy;
        this.time = time;
        for (int i = 0; i < peerCount; i++) {
            String id = peerName(i);
            peers.put(id, new Peer(id, policy, time));
        }
    }

    public Cluster(int peerCount, FkPolicy policy) {
        this(peerCount, policy, new SimulatedTime(1_000));
    }

    /** A, B, C ... Z. Peer IDs compare alphabetically, so "B" is greater than "A". */
    public static String peerName(int index) {
        return String.valueOf((char) ('A' + index));
    }

    public Peer peer(String id) {
        Peer p = peers.get(id);
        if (p == null) throw new ResourceNotFoundException("Unknown peer '" + id + "'");
        return p;
    }

    public List<Peer> peers() { return new ArrayList<>(peers.values()); }
    public List<String> peerIds() { return new ArrayList<>(peers.keySet()); }

    /** Resizes the live cluster while preserving retained peer state and identity. */
    public synchronized void resize(int peerCount) {
        if (peerCount < 1 || peerCount > 26) throw new IllegalArgumentException("peer count must be 1..26");
        while (peers.size() > peerCount) {
            String lastId = peerName(peers.size() - 1);
            peers.remove(lastId);
        }
        if (peers.size() < peerCount) {
            Peer source = peers.values().stream().findFirst().orElse(null);
            for (int i = peers.size(); i < peerCount; i++) {
                Peer added = new Peer(peerName(i), policy, time);
                if (source != null) {
                    added.receive(source.log().allOps());
                    added.markSynced();
                }
                peers.put(added.id(), added);
            }
        }
    }
    public SimulatedTime time() { return time; }
    public FkPolicy policy() { return policy; }
    public NetworkFault fault() { return fault; }
    public Mode mode() { return mode; }
    public void setMode(Mode mode) { this.mode = mode; }
    public List<SyncReport> history() { return new ArrayList<>(history); }

    // ------------------------------------------------------------------ fault injection

    public void disconnect(String id) { peer(id).setOnline(false); }
    public void reconnect(String id) { peer(id).setOnline(true); }

    // ------------------------------------------------------------------ synchronization

    /** Bidirectional exchange of missing operations between two peers. */
    public List<SyncReport> exchange(String a, String b) {
        Peer pa = peer(a);
        Peer pb = peer(b);
        if (!pa.online()) throw new PeerOfflineException(a);
        if (!pb.online()) throw new PeerOfflineException(b);
        return exchangeUnchecked(pa, pb);
    }

    private List<SyncReport> exchangeUnchecked(Peer pa, Peer pb) {
        List<SyncReport> out = new ArrayList<>();
        out.add(engine.pull(pa, pb, mode, fault));
        out.add(engine.pull(pb, pa, mode, fault));
        history.addAll(out);
        while (history.size() > 500) history.remove(0);
        return out;
    }

    /** One peer synchronizes with every other online peer. */
    public List<SyncReport> syncPeer(String id) {
        Peer p = peer(id);
        if (!p.online()) throw new PeerOfflineException(id);
        List<SyncReport> out = new ArrayList<>();
        for (Peer other : peers.values()) {
            if (other != p && other.online()) out.addAll(exchangeUnchecked(p, other));
        }
        return out;
    }

    /** Forward sweep then backward sweep along the given order; offline peers are skipped. */
    public List<SyncReport> syncOrder(List<String> order) {
        List<Peer> chain = order.stream().map(this::peer).filter(Peer::online).collect(Collectors.toList());
        List<SyncReport> out = new ArrayList<>();
        for (int i = 0; i + 1 < chain.size(); i++) out.addAll(exchangeUnchecked(chain.get(i), chain.get(i + 1)));
        for (int i = chain.size() - 2; i >= 0; i--) out.addAll(exchangeUnchecked(chain.get(i), chain.get(i + 1)));
        return out;
    }

    public List<SyncReport> syncAll() {
        return syncOrder(onlinePeerIds());
    }

    public List<String> randomOrder(long seed) {
        List<String> ids = onlinePeerIds();
        Collections.shuffle(ids, new Random(seed));
        return ids;
    }

    public List<SyncReport> syncRandom(long seed) {
        return syncOrder(randomOrder(seed));
    }

    public List<String> onlinePeerIds() {
        List<String> ids = new ArrayList<>();
        for (Peer p : peers.values()) if (p.online()) ids.add(p.id());
        return ids;
    }

    // ------------------------------------------------------------------ verification

    /** True when all ONLINE peers have an identical state hash. */
    public boolean converged() {
        String first = null;
        for (Peer p : peers.values()) {
            if (!p.online()) continue;
            String h = p.stateHash();
            if (first == null) first = h;
            else if (!first.equals(h)) return false;
        }
        return true;
    }

    public boolean allValid() {
        for (Peer p : peers.values()) if (!p.isValid()) return false;
        return true;
    }

    public Map<String, String> hashes() {
        Map<String, String> m = new LinkedHashMap<>();
        peers.values().forEach(p -> m.put(p.id(), p.stateHash()));
        return m;
    }
}
