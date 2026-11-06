package com.anvil.backend.api;

import com.anvil.backend.benchmark.BenchmarkRunner;
import com.anvil.backend.conflict.Conflict;
import com.anvil.backend.crdt.Hlc;
import com.anvil.backend.operationlog.Operation;
import com.anvil.backend.operationlog.StatusEntry;
import com.anvil.backend.peer.ExecResult;
import com.anvil.backend.peer.Peer;
import com.anvil.backend.relational.TableSnapshot;
import com.anvil.backend.simulation.ConvergenceHarness;
import com.anvil.backend.simulation.DemoResult;
import com.anvil.backend.simulation.DemoRunner;
import com.anvil.backend.simulation.PeerSummary;
import com.anvil.backend.synchronization.SyncReport;
import com.anvil.backend.validation.StateHasher;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Converts engine objects into plain maps/lists for JSON. Keeping this in one place means the
 * engine classes stay free of any web-framework dependency.
 */
public final class ApiViews {
    private ApiViews() {
    }

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    public static Map<String, Object> hlc(Hlc h) {
        return map("physical", h.physical(), "logical", h.logical(), "peer", h.nodeId(), "text", h.toString());
    }

    public static Map<String, Object> peer(Peer p) {
        String hash = p.stateHash();
        List<String> violations = p.validate();
        return map("id", p.id(), "online", p.online(), "operationCount", p.log().size(),
                "lastSync", p.lastSyncMillis() == 0 ? null : Instant.ofEpochMilli(p.lastSyncMillis()).toString(),
                "hash", hash, "shortHash", StateHasher.shortHash(hash), "valid", violations.isEmpty(),
                "violations", violations, "clock", p.clock().toString(),
                "conflictCount", p.replica().conflicts().size(),
                "tableCount", p.replica().state().tableCount(), "rowCount", p.replica().state().rowCount());
    }

    public static Map<String, Object> peerDetail(Peer p) {
        Map<String, Object> m = peer(p);
        m.put("tables", TableSnapshot.of(p.replica().state()));
        return m;
    }

    public static Map<String, Object> operation(Operation op, StatusEntry status) {
        Map<String, Object> m = map("opId", op.opId(), "peerId", op.peerId(), "seq", op.seq(), "hlc", hlc(op.hlc()),
                "type", op.type().name(), "table", op.table(), "key", op.key(), "fields", op.fields(),
                "summary", op.describe());
        if (status != null) {
            m.put("status", status.status().name());
            m.put("detail", status.detail());
        }
        return m;
    }

    public static List<Map<String, Object>> operations(Peer p) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Operation op : p.log().sorted()) out.add(operation(op, p.replica().statusOf(op.opId())));
        return out;
    }

    public static Map<String, Object> conflict(Conflict c) {
        return map("id", c.id(), "type", c.type().name(), "table", c.table(), "constraint", c.constraint(),
                "opA", operation(c.opA(), null), "opB", operation(c.opB(), null),
                "rule", c.rule().name(), "ruleDescription", c.rule().description(),
                "winnerOpId", c.winner().opId(), "winnerPeer", c.winner().peerId(),
                "loserOpId", c.loser().opId(), "loserPeer", c.loser().peerId(),
                "finalAction", c.finalAction(), "explanation", c.explanation());
    }

    public static List<Map<String, Object>> conflicts(List<Conflict> list) {
        return list.stream().map(ApiViews::conflict).toList();
    }

    public static Map<String, Object> syncReport(SyncReport r) {
        return map("from", r.from(), "to", r.to(), "mode", r.mode().name(), "status", r.status().name(), "message", r.message(),
                "opsBefore", r.opsBefore(), "opsShipped", r.opsShipped(), "opsNew", r.opsNew(), "opsAfter", r.opsAfter(),
                "payloadBytes", r.payloadBytes(), "syncMs", r.syncNanos() / 1e6, "mergeMs", r.mergeNanos() / 1e6,
                "newConflicts", r.newConflicts().size(), "hashAfter", StateHasher.shortHash(r.hashAfter()), "valid", r.valid());
    }

    public static List<Map<String, Object>> syncReports(List<SyncReport> list) {
        return list.stream().map(ApiViews::syncReport).toList();
    }

    public static Map<String, Object> exec(ExecResult r) {
        return map("statementType", r.statementType(), "message", r.message(), "rowsAffected", r.rowsAffected(),
                "columns", r.columns(), "rows", r.rows(),
                "operations", r.operations().stream().map(o -> operation(o, null)).toList());
    }

    public static Map<String, Object> convergence(ConvergenceHarness.Report r) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (ConvergenceHarness.OrderResult o : r.results()) {
            rows.add(map("order", o.order(), "orderText", o.orderText(), "hash", o.finalHash(),
                    "shortHash", ConvergenceHarness.shortHash(o.finalHash()), "valid", o.valid(),
                    "allPeersEqual", o.allPeersEqual(), "verifyMs", o.verifyNanos() / 1e6, "peerHashes", o.peerHashes()));
        }
        return map("results", rows, "identicalAcrossOrders", r.identicalAcrossOrders(), "allValid", r.allValid(), "peers", r.peers());
    }

    public static Map<String, Object> benchmark(BenchmarkRunner.Report r) {
        return map("generatedAt", r.generatedAt(), "config", r.config(), "measurements", r.measurements(),
                "graphs", r.graphs(), "notes", r.notes());
    }

    public static Map<String, Object> demo(DemoResult d) {
        List<Map<String, Object>> groups = new ArrayList<>();
        for (DemoResult.Group g : d.groups()) groups.add(map("label", g.label(), "peers", g.peers()));
        return map("id", d.id(), "title", d.title(), "success", d.success(), "steps", d.steps(), "groups", groups,
                "conflicts", conflicts(d.conflicts()), "syncReports", syncReports(d.syncReports()),
                "convergence", d.convergence() == null ? null : convergence(d.convergence()),
                "benchmark", d.benchmark() == null ? null : benchmark(d.benchmark()),
                "finalMessage", d.finalMessage(), "anvilMessage", DemoRunner.ANVIL_MESSAGE);
    }

    public static List<Map<String, Object>> peerSummaries(List<PeerSummary> list) {
        return list.stream().map(p -> map("id", p.id(), "shortHash", p.shortHash(), "valid", p.valid(), "tables", p.tables())).toList();
    }
}
