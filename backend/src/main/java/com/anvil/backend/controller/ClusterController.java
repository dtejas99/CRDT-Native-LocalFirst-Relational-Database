package com.anvil.backend.controller;

import com.anvil.backend.service.SimulationService;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Peer simulator, SQL console, operation log, conflicts, synchronization and fault injection. */
@RestController
@RequestMapping("/api")
public class ClusterController {

    public record ResetRequest(Integer peers, String policy, Boolean bootstrap) {
    }

    public record PeerCountRequest(Integer peers, Integer peerCount) {
    }

    public record SqlRequest(String sql) {
    }

    public record RandomSyncRequest(Long seed) {
    }

    public record OrderRequest(List<String> order) {
    }

    public record ExchangeRequest(String a, String b) {
    }

    public record NetworkFailureRequest(Integer failures, Integer deliverBeforeFailure) {
    }

    public record ModeRequest(String mode) {
    }

    public record ConvergenceRequest(Integer maxOrders, Long seed) {
    }

    private final SimulationService service;

    public ClusterController(SimulationService service) {
        this.service = service;
    }

    // ---- cluster ----

    @GetMapping("/cluster")
    public Map<String, Object> cluster() {
        return service.overview();
    }

    @PostMapping("/cluster/reset")
    public Map<String, Object> reset(@RequestBody(required = false) ResetRequest req) {
        ResetRequest r = req == null ? new ResetRequest(null, null, null) : req;
        return service.reset(r.peers() == null ? 3 : r.peers(), SimulationService.parsePolicy(r.policy()),
                r.bootstrap() == null || r.bootstrap());
    }

    @PostMapping("/cluster/resize")
    public Map<String, Object> resize(@RequestBody PeerCountRequest req) {
        Integer requested = req == null ? null : req.peers() != null ? req.peers() : req.peerCount();
        if (requested == null) throw new com.anvil.backend.exception.BadRequestException("peers or peerCount is required");
        return service.resize(requested);
    }

    @PostMapping("/cluster/mode")
    public Map<String, Object> mode(@RequestBody ModeRequest req) {
        return service.setMode(req.mode());
    }

    // ---- peers ----

    @GetMapping("/peers/{id}")
    public Map<String, Object> peer(@PathVariable String id) {
        return service.peer(id);
    }

    @PostMapping("/peers/{id}/sql")
    public Map<String, Object> sql(@PathVariable String id, @RequestBody SqlRequest req) {
        return service.sql(id, req.sql());
    }

    @GetMapping("/peers/{id}/operations")
    public List<Map<String, Object>> operations(@PathVariable String id) {
        return service.operations(id);
    }

    @GetMapping("/peers/{id}/conflicts")
    public List<Map<String, Object>> conflicts(@PathVariable String id) {
        return service.conflicts(id);
    }

    @PostMapping("/peers/{id}/offline")
    public Map<String, Object> offline(@PathVariable String id) {
        return service.setOnline(id, false);
    }

    @PostMapping("/peers/{id}/online")
    public Map<String, Object> online(@PathVariable String id) {
        return service.setOnline(id, true);
    }

    // ---- synchronization ----

    @PostMapping("/peers/{id}/sync")
    public Map<String, Object> syncPeer(@PathVariable String id) {
        return service.syncPeer(id);
    }

    @PostMapping("/sync/all")
    public Map<String, Object> syncAll() {
        return service.syncAll();
    }

    @PostMapping("/sync/random")
    public Map<String, Object> syncRandom(@RequestBody(required = false) RandomSyncRequest req) {
        return service.syncRandom(req == null ? null : req.seed());
    }

    @PostMapping("/sync/order")
    public Map<String, Object> syncOrder(@RequestBody OrderRequest req) {
        return service.syncOrder(req.order());
    }

    @PostMapping("/sync/exchange")
    public Map<String, Object> exchange(@RequestBody ExchangeRequest req) {
        return service.exchange(req.a(), req.b());
    }

    @GetMapping("/sync/history")
    public List<Map<String, Object>> history() {
        return service.history();
    }

    @PostMapping("/faults/network")
    public Map<String, Object> networkFailure(@RequestBody NetworkFailureRequest req) {
        return service.armNetworkFailure(req.failures() == null ? 1 : req.failures(),
                req.deliverBeforeFailure() == null ? 0 : req.deliverBeforeFailure());
    }

    // ---- verification ----

    @PostMapping("/convergence")
    public Map<String, Object> convergence(@RequestBody(required = false) ConvergenceRequest req) {
        return service.convergence(req == null ? null : req.maxOrders(), req == null ? null : req.seed());
    }
}
