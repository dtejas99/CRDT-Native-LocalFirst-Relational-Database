package com.anvil.backend.simulation;

import com.anvil.backend.constraint.FkPolicy;
import com.anvil.backend.operationlog.Operation;
import com.anvil.backend.peer.Peer;
import com.anvil.backend.validation.StateHasher;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Convergence-proof harness. For every synchronization order it builds a FRESH cluster, performs
 * the SAME offline work, synchronizes in that order, then compares the state hash of every peer.
 * If ANVIL is order-independent, every order yields one single identical hash and every state is
 * constraint-valid.
 */
public final class ConvergenceHarness {
    private ConvergenceHarness() {
    }

    /** Result for one sync order. */
    public record OrderResult(List<String> order, String finalHash, boolean allPeersEqual, boolean valid,
                              long verifyNanos, Map<String, String> peerHashes) {
        public String orderText() {
            return String.join(" → ", order);
        }
    }

    public record Report(List<OrderResult> results, boolean identicalAcrossOrders, boolean allValid, int peers) {
    }

    /**
     * @param offlineWork performs the offline operations on a freshly created cluster; it must be
     *                    deterministic (same operations every time it is called)
     */
    public static Report run(int peerCount, FkPolicy policy, Consumer<Cluster> offlineWork, List<List<String>> orders) {
        List<OrderResult> results = new ArrayList<>();
        for (List<String> order : orders) {
            Cluster c = new Cluster(peerCount, policy);
            offlineWork.accept(c);
            c.syncOrder(order);
            long t0 = System.nanoTime();
            Map<String, String> hashes = c.hashes();
            boolean equal = hashes.values().stream().distinct().count() == 1;
            boolean valid = c.allValid();
            long nanos = System.nanoTime() - t0;
            results.add(new OrderResult(order, equal ? hashes.values().iterator().next() : "DIVERGED", equal, valid, nanos, hashes));
        }
        boolean allEqual = results.stream().allMatch(OrderResult::allPeersEqual);
        boolean sameHash = results.stream().map(OrderResult::finalHash).distinct().count() == 1;
        boolean valid = results.stream().allMatch(OrderResult::valid);
        return new Report(results, allEqual && sameHash, valid, peerCount);
    }

    /**
     * Tests the operations currently stored in a live cluster: each peer is recreated holding only
     * the operations it ORIGINATED, then all orders are replayed on those.
     */
    public static Report fromCluster(Cluster live, List<List<String>> orders) {
        List<Peer> livePeers = live.peers();
        Map<String, List<Operation>> own = new LinkedHashMap<>();
        for (Peer p : livePeers) {
            own.put(p.id(), p.log().allOps().stream().filter(o -> o.peerId().equals(p.id())).collect(Collectors.toList()));
        }
        List<OrderResult> results = new ArrayList<>();
        for (List<String> order : orders) {
            Cluster c = new Cluster(livePeers.size(), live.policy());
            own.forEach((id, ops) -> c.peer(id).receive(ops));
            c.syncOrder(order);
            long t0 = System.nanoTime();
            Map<String, String> hashes = c.hashes();
            boolean equal = hashes.values().stream().distinct().count() == 1;
            boolean valid = c.allValid();
            results.add(new OrderResult(order, equal ? hashes.values().iterator().next() : "DIVERGED", equal, valid,
                    System.nanoTime() - t0, hashes));
        }
        boolean allEqual = results.stream().allMatch(OrderResult::allPeersEqual);
        boolean sameHash = results.stream().map(OrderResult::finalHash).distinct().count() == 1;
        return new Report(results, allEqual && sameHash, results.stream().allMatch(OrderResult::valid), livePeers.size());
    }

    /** All permutations of the ids (use only for small N). */
    public static List<List<String>> permutations(List<String> ids) {
        List<List<String>> out = new ArrayList<>();
        permute(new ArrayList<>(ids), 0, out);
        return out;
    }

    private static void permute(List<String> a, int k, List<List<String>> out) {
        if (k == a.size()) {
            out.add(new ArrayList<>(a));
            return;
        }
        for (int i = k; i < a.size(); i++) {
            Collections.swap(a, k, i);
            permute(a, k + 1, out);
            Collections.swap(a, k, i);
        }
    }

    /** {@code count} random orders (reproducible by seed). */
    public static List<List<String>> randomOrders(List<String> ids, int count, long seed) {
        Random rnd = new Random(seed);
        List<List<String>> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            List<String> o = new ArrayList<>(ids);
            Collections.shuffle(o, rnd);
            out.add(o);
        }
        return out;
    }

    /** Short hash for display. */
    public static String shortHash(String hash) {
        return hash.equals("DIVERGED") ? hash : StateHasher.shortHash(hash);
    }
}
