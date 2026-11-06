package com.anvil.backend.service;

import com.anvil.backend.api.ApiViews;
import com.anvil.backend.benchmark.BenchmarkRunner;
import com.anvil.backend.constraint.FkPolicy;
import com.anvil.backend.exception.BadRequestException;
import com.anvil.backend.exception.ResourceNotFoundException;
import com.anvil.backend.peer.Peer;
import com.anvil.backend.simulation.Cluster;
import com.anvil.backend.simulation.ConvergenceHarness;
import com.anvil.backend.simulation.DemoRunner;
import com.anvil.backend.simulation.SampleData;
import com.anvil.backend.synchronization.SyncEngine.Mode;
import com.anvil.backend.synchronization.SyncReport;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Holds the dashboard's current simulated cluster and exposes the operations the REST controllers
 * need. All methods are synchronized: the simulation is a single shared in-memory object.
 */
@Service
public class SimulationService {
    private static final Logger log = LoggerFactory.getLogger(SimulationService.class);

    private Cluster cluster;
    private BenchmarkRunner.Report latestBenchmark;

    public SimulationService() {
        reset(3, FkPolicy.CASCADE_DELETE, true);
    }

    // ------------------------------------------------------------------ cluster

    public synchronized Map<String, Object> reset(int peers, FkPolicy policy, boolean bootstrap) {
        if (peers < 2 || peers > 12) throw new BadRequestException("peers must be between 2 and 12");
        cluster = new Cluster(peers, policy);
        if (bootstrap) SampleData.bootstrap(cluster);
        log.info("Cluster reset: {} peers, policy {}, bootstrap {}", peers, policy, bootstrap);
        return overview();
    }

    public synchronized Map<String, Object> overview() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("peers", cluster.peers().stream().map(ApiViews::peer).toList());
        m.put("policy", cluster.policy().name());
        m.put("syncMode", cluster.mode().name());
        m.put("converged", cluster.converged());
        m.put("allValid", cluster.allValid());
        m.put("pendingNetworkFailures", cluster.fault().pending());
        return m;
    }

    public synchronized Map<String, Object> resize(int peers) {
        if (peers < 2 || peers > 12) throw new BadRequestException("peers must be between 2 and 12");
        cluster.resize(peers);
        log.info("Cluster resized to {} peers", peers);
        return overview();
    }

    public synchronized Map<String, Object> setMode(String mode) {
        try {
            cluster.setMode(Mode.valueOf(mode.toUpperCase()));
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new BadRequestException("mode must be DELTA or FULL");
        }
        return overview();
    }

    public static FkPolicy parsePolicy(String policy) {
        if (policy == null) return FkPolicy.CASCADE_DELETE;
        try {
            return FkPolicy.valueOf(policy.toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new BadRequestException("policy must be CASCADE_DELETE or RESTRICT");
        }
    }

    // ------------------------------------------------------------------ peers

    public synchronized Map<String, Object> peer(String id) {
        return ApiViews.peerDetail(cluster.peer(id));
    }

    public synchronized Map<String, Object> sql(String id, String sql) {
        if (sql == null || sql.isBlank()) throw new BadRequestException("sql must not be empty");
        Peer p = cluster.peer(id);
        log.info("Peer {} executes: {}", id, sql);
        return ApiViews.exec(p.execute(sql));
    }

    public synchronized List<Map<String, Object>> operations(String id) {
        return ApiViews.operations(cluster.peer(id));
    }

    public synchronized List<Map<String, Object>> conflicts(String id) {
        return ApiViews.conflicts(new ArrayList<>(cluster.peer(id).replica().conflicts()));
    }

    public synchronized Map<String, Object> setOnline(String id, boolean online) {
        if (online) cluster.reconnect(id);
        else cluster.disconnect(id);
        log.info("Peer {} is now {}", id, online ? "ONLINE" : "OFFLINE");
        return ApiViews.peer(cluster.peer(id));
    }

    // ------------------------------------------------------------------ synchronization

    public synchronized Map<String, Object> syncPeer(String id) {
        return syncResult(cluster.syncPeer(id), null);
    }

    public synchronized Map<String, Object> syncAll() {
        return syncResult(cluster.syncAll(), cluster.onlinePeerIds());
    }

    public synchronized Map<String, Object> syncRandom(Long seed) {
        long s = seed == null ? System.nanoTime() : seed;
        List<String> order = cluster.randomOrder(s);
        return syncResult(cluster.syncOrder(order), order);
    }

    public synchronized Map<String, Object> syncOrder(List<String> order) {
        if (order == null || order.size() < 2) throw new BadRequestException("order needs at least two peers");
        return syncResult(cluster.syncOrder(order), order);
    }

    public synchronized Map<String, Object> exchange(String a, String b) {
        return syncResult(cluster.exchange(a, b), List.of(a, b));
    }

    public synchronized Map<String, Object> armNetworkFailure(int failures, int deliverBefore) {
        if (failures < 0 || failures > 20) throw new BadRequestException("failures must be 0..20");
        cluster.fault().arm(failures, deliverBefore);
        log.info("Network failure armed: {} failure(s), delivering {} op(s) before each", failures, deliverBefore);
        return overview();
    }

    private Map<String, Object> syncResult(List<SyncReport> reports, List<String> order) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("order", order);
        m.put("reports", ApiViews.syncReports(reports));
        int shipped = 0;
        int bytes = 0;
        int conflicts = 0;
        for (SyncReport r : reports) {
            shipped += r.opsShipped();
            bytes += r.payloadBytes();
            conflicts += r.newConflicts().size();
        }
        m.put("totalOpsShipped", shipped);
        m.put("totalPayloadBytes", bytes);
        m.put("newConflicts", conflicts);
        m.put("overview", overview());
        return m;
    }

    public synchronized List<Map<String, Object>> history() {
        return ApiViews.syncReports(cluster.history());
    }

    // ------------------------------------------------------------------ verification, demos, benchmark

    /** Re-runs the live cluster's operations under several synchronization orders. */
    public synchronized Map<String, Object> convergence(Integer maxOrders, Long seed) {
        List<String> ids = cluster.peerIds();
        int limit = maxOrders == null ? 24 : Math.max(1, Math.min(maxOrders, 120));
        List<List<String>> orders = ids.size() <= 4
                ? ConvergenceHarness.permutations(ids)
                : ConvergenceHarness.randomOrders(ids, limit, seed == null ? 1 : seed);
        if (orders.size() > limit) orders = ConvergenceHarness.randomOrders(ids, limit, seed == null ? 1 : seed);
        return ApiViews.convergence(ConvergenceHarness.fromCluster(cluster, orders));
    }

    public Map<String, Object> demoCatalog() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("demos", DemoRunner.catalog());
        return m;
    }

    public Map<String, Object> runDemo(int id) {
        log.info("Running demo {}", id);
        return ApiViews.demo(DemoRunner.run(id));
    }

    public synchronized Map<String, Object> runBenchmark(String size) {
        BenchmarkRunner.Config cfg = "standard".equalsIgnoreCase(size)
                ? BenchmarkRunner.Config.standard() : BenchmarkRunner.Config.quick();
        log.info("Running {} benchmark", "standard".equalsIgnoreCase(size) ? "standard" : "quick");
        latestBenchmark = BenchmarkRunner.run(cfg);
        try {
            BenchmarkRunner.export(latestBenchmark, Path.of("benchmark-results"));
        } catch (IOException e) {
            log.warn("Could not write benchmark-results/: {}", e.getMessage());
        }
        return ApiViews.benchmark(latestBenchmark);
    }

    public synchronized Map<String, Object> latestBenchmark() {
        if (latestBenchmark == null) throw new ResourceNotFoundException("No benchmark has been run yet");
        return ApiViews.benchmark(latestBenchmark);
    }
}
