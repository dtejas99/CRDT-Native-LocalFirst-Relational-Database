package com.anvil.backend.benchmark.suite;

import com.anvil.backend.peer.Peer;
import com.anvil.backend.simulation.Cluster;
import com.anvil.backend.synchronization.SyncEngine.Mode;
import com.anvil.backend.synchronization.SyncReport;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.function.Consumer;

/**
 * Different synchronization orders on identical concurrent, conflicting writes. Each order starts from
 * the same restored snapshot; the final state hash must be identical for all of them (this is the
 * order-independence claim), and cost (time, transfers, payload) is recorded per order.
 */
public final class OrderBenchmark {
    private OrderBenchmark() {
    }

    public static ResultTable run(SuiteConfig cfg, Validation v, Consumer<String> log) {
        ResultTable t = new ResultTable("orders", "peers", "base_rows", "order_kind", "order", "sync_ms", "transfers",
                "ops_shipped", "payload_bytes", "conflicts", "final_hash_prefix", "converged", "valid");
        for (int peers : cfg.orderPeerCounts()) {
            log.accept("  orders: " + peers + " peers, base " + SuiteConfig.label(cfg.orderBaseSize()) + " rows, " + (2 + cfg.randomOrders()) + " orders");
            ClusterSnapshot snap = ClusterSnapshot.build(peers, cfg.orderBaseSize(), cfg.orderOpsPerPeer(), cfg.seed());
            List<String> ids = new ArrayList<>(snap.restore().peerIds());
            List<String> reverse = new ArrayList<>(ids);
            Collections.reverse(reverse);
            List<String[]> orders = new ArrayList<>();
            orders.add(new String[] {"forward", String.join(">", ids)});
            orders.add(new String[] {"reverse", String.join(">", reverse)});
            for (int i = 0; i < cfg.randomOrders(); i++) {
                List<String> o = new ArrayList<>(ids);
                Collections.shuffle(o, new Random(cfg.seed() + 100 + i));
                orders.add(new String[] {"random(seed=" + (cfg.seed() + 100 + i) + ")", String.join(">", o)});
            }
            java.util.Set<String> hashes = new java.util.HashSet<>();
            boolean allValid = true;
            int totalConflictsMin = Integer.MAX_VALUE;
            for (String[] o : orders) {
                Cluster c = snap.restore();
                c.setMode(Mode.DELTA);
                System.gc();
                long t0 = System.nanoTime();
                List<SyncReport> reports = c.syncOrder(List.of(o[1].split(">")));
                double ms = (System.nanoTime() - t0) / 1e6;
                long shipped = 0;
                long bytes = 0;
                for (SyncReport r : reports) {
                    shipped += r.opsShipped();
                    bytes += r.payloadBytes();
                }
                Peer first = c.peers().get(0);
                boolean conv = c.converged();
                boolean valid = c.allValid();
                allValid &= conv && valid;
                hashes.add(first.stateHash());
                int conflicts = first.replica().conflicts().size();
                totalConflictsMin = Math.min(totalConflictsMin, conflicts);
                t.add(peers, cfg.orderBaseSize(), o[0], o[1].replace(">", " > "), ms, reports.size(), shipped, bytes, conflicts,
                        first.stateHash().substring(0, 12), conv, valid);
            }
            String tag = peers + " peers / " + SuiteConfig.label(cfg.orderBaseSize()) + " rows";
            v.add("order_independent_hash[" + tag + "]", hashes.size() == 1, orders.size() + " orders -> " + hashes.size() + " distinct final hash(es)");
            v.add("orders_converged_and_valid[" + tag + "]", allValid, "every order converged to a constraint-valid state");
            v.add("orders_genuine_conflicts[" + tag + "]", totalConflictsMin > 0, "min conflicts over orders = " + totalConflictsMin);
        }
        return t;
    }
}
