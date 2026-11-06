package com.anvil.backend.peer;

import com.anvil.backend.conflict.Conflict;
import com.anvil.backend.constraint.FkPolicy;
import com.anvil.backend.operationlog.OpStatus;
import com.anvil.backend.operationlog.Operation;
import com.anvil.backend.operationlog.OperationLog;
import com.anvil.backend.operationlog.StatusEntry;
import com.anvil.backend.relational.DatabaseState;
import com.anvil.backend.relational.OperationApplier;
import com.anvil.backend.relational.OperationApplier.Result;
import com.anvil.backend.relational.OperationApplier.StatusChange;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The materialized view of an operation log: relational state + per-operation status + conflicts.
 *
 * <p>Key idea: the state is a pure function of the SET of operations in the log. It is obtained by
 * replaying the log in canonical order (HLC, then Peer ID) through {@link OperationApplier}.
 * New operations that sort after everything already applied are applied incrementally (fast path);
 * if an operation sorts before something already applied, the state is rebuilt by replaying the log.
 * Both paths give the same result, so order of arrival never matters.
 */
public final class ReplicaState {
    private final FkPolicy policy;
    private final OperationLog log;
    private DatabaseState state;
    private OperationApplier applier;
    private final Map<String, StatusEntry> statuses = new HashMap<>();
    private final LinkedHashMap<String, Conflict> conflicts = new LinkedHashMap<>();
    private Operation lastApplied;
    private long applyNanos;
    private long conflictNanos;
    private long replayedOps;
    private long rebuilds;

    /**
     * Cumulative cost counters (for benchmarking only; they never influence behaviour).
     * {@code conflictNanos} is the time spent applying operations that triggered conflict resolution
     * (it is a subset of {@code applyNanos}); a rebuild re-replays - and so re-pays - that cost.
     */
    public record Metrics(long applyNanos, long conflictNanos, long replayedOps, long rebuilds) {
    }

    public Metrics metrics() {
        return new Metrics(applyNanos, conflictNanos, replayedOps, rebuilds);
    }

    public ReplicaState(FkPolicy policy, OperationLog log) {
        this.policy = policy;
        this.log = log;
        reset();
    }

    private void reset() {
        state = new DatabaseState();
        applier = new OperationApplier(state, policy, log::find);
        statuses.clear();
        conflicts.clear();
        lastApplied = null;
    }

    public DatabaseState state() { return state; }
    public Map<String, StatusEntry> statuses() { return statuses; }
    public Collection<Conflict> conflicts() { return new ArrayList<>(conflicts.values()); }
    public Set<String> conflictIds() { return new java.util.HashSet<>(conflicts.keySet()); }

    /** Merges newly received operations. Returns true if the whole log had to be replayed. */
    boolean integrate(List<Operation> fresh) {
        List<Operation> sorted = new ArrayList<>(fresh);
        sorted.sort(Operation.CANONICAL);
        if (lastApplied == null || Operation.CANONICAL.compare(sorted.get(0), lastApplied) > 0) {
            for (Operation op : sorted) replay(op);
            return false;
        }
        reset();
        rebuilds++;
        for (Operation op : log.sorted()) replay(op);
        return true;
    }

    private void replay(Operation op) {
        long t0 = System.nanoTime();
        var result = applier.apply(op, false);
        long dt = System.nanoTime() - t0;
        applyNanos += dt;
        replayedOps++;
        if (!result.conflicts.isEmpty()) conflictNanos += dt;
        record(op, result);
        lastApplied = op;
    }

    /** Applies a local operation in strict mode. A rejected operation changes nothing. */
    Result applyLocal(Operation op) {
        Result r = applier.apply(op, true);
        if (r.applied()) {
            record(op, r);
            lastApplied = op;
        }
        return r;
    }

    /** Dry-runs operations on a copy of the state; returns null if all succeed, else the failure reason. */
    String trial(List<Operation> ops) {
        OperationApplier tmp = new OperationApplier(state.copy(), policy, log::find);
        for (Operation op : ops) {
            Result r = tmp.apply(op, true);
            if (!r.applied()) return r.detail;
        }
        return null;
    }

    private void record(Operation op, Result r) {
        statuses.put(op.opId(), new StatusEntry(r.status, r.detail));
        for (StatusChange ch : r.changes) statuses.put(ch.opId(), new StatusEntry(ch.status(), ch.detail()));
        for (Conflict c : r.conflicts) conflicts.putIfAbsent(c.id(), c);
    }

    public StatusEntry statusOf(String opId) {
        return statuses.getOrDefault(opId, new StatusEntry(OpStatus.APPLIED, "applied"));
    }
}
