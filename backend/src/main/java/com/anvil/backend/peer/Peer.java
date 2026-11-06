package com.anvil.backend.peer;

import com.anvil.backend.conflict.Conflict;
import com.anvil.backend.constraint.FkPolicy;
import com.anvil.backend.constraint.IntegrityChecker;
import com.anvil.backend.crdt.Hlc;
import com.anvil.backend.crdt.HybridClock;
import com.anvil.backend.exception.ConstraintViolationException;
import com.anvil.backend.operationlog.Operation;
import com.anvil.backend.operationlog.OperationLog;
import com.anvil.backend.parser.Parser;
import com.anvil.backend.parser.Statement;
import com.anvil.backend.relational.QueryResult;
import com.anvil.backend.relational.SelectExecutor;
import com.anvil.backend.relational.SqlPlanner;
import com.anvil.backend.relational.SqlPlanner.Draft;
import com.anvil.backend.validation.StateHasher;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * One independent ANVIL peer: its own Peer ID, HLC, operation log and database state.
 * It never reads another peer's memory; data only arrives through {@link #receive}.
 */
public final class Peer {
    private final String id;
    private final HybridClock clock;
    private final OperationLog log = new OperationLog();
    private final ReplicaState replica;
    private volatile boolean online = true;
    private volatile long lastSyncMillis;
    private long integrityNanos;

    public Peer(String id, FkPolicy policy, LongSupplier time) {
        this.id = id;
        this.clock = new HybridClock(id, time);
        this.replica = new ReplicaState(policy, log);
    }

    public String id() { return id; }
    public boolean online() { return online; }
    public void setOnline(boolean online) { this.online = online; }
    public long lastSyncMillis() { return lastSyncMillis; }
    public void markSynced() { this.lastSyncMillis = System.currentTimeMillis(); }
    public OperationLog log() { return log; }
    public ReplicaState replica() { return replica; }
    public Hlc clock() { return clock.current(); }
    /** Cumulative time spent in the post-merge constraint audit (benchmark instrumentation). */
    public long integrityNanos() { return integrityNanos; }

    // ------------------------------------------------------------------ local SQL

    /**
     * Executes SQL locally (this works while offline). Constraints are enforced immediately;
     * a violating statement changes nothing and throws {@link ConstraintViolationException}.
     */
    public synchronized ExecResult execute(String sql) {
        Statement st = Parser.parse(sql);
        if (st instanceof Statement.Select sel) {
            QueryResult q = SelectExecutor.run(sel, replica.state());
            return new ExecResult("SELECT", q.rows().size() + " row(s)", q.rows().size(), q.columns(), q.rows(), List.of());
        }
        List<Draft> drafts = SqlPlanner.plan(st, replica.state());
        String type = st.getClass().getSimpleName().toUpperCase();
        if (drafts.isEmpty()) {
            return new ExecResult(type, "0 rows affected", 0, List.of(), List.of(), List.of());
        }
        Map<String, Long> context = log.versionVector();
        long seq = log.highestSeq(id);
        List<Operation> ops = new ArrayList<>();
        for (Draft d : drafts) {
            seq++;
            ops.add(new Operation(id + "-" + seq, id, seq, clock.tick(), d.type(), d.table(), d.key(),
                    d.fields(), d.def(), context));
        }
        if (ops.size() > 1) {
            String failure = replica.trial(ops);
            if (failure != null) throw new ConstraintViolationException(failure);
        }
        for (Operation op : ops) {
            var r = replica.applyLocal(op);
            if (!r.applied()) throw new ConstraintViolationException(r.detail);
            log.add(op);
        }
        int n = ops.size();
        return new ExecResult(type, n + (n == 1 ? " operation" : " operations") + " recorded", n,
                List.of(), List.of(), ops);
    }

    /** Convenience: run several statements separated by semicolons. */
    public List<ExecResult> executeScript(String script) {
        List<ExecResult> out = new ArrayList<>();
        for (String s : Parser.splitScript(script)) out.add(execute(s));
        return out;
    }

    // ------------------------------------------------------------------ merging remote operations

    /**
     * Merges operations received from another peer:
     * 1) union them into the log (G-Set merge), 2) advance the HLC, 3) re-materialize with the
     * deterministic conflict rules, 4) re-validate every constraint.
     */
    public synchronized MergeResult receive(Collection<Operation> ops) {
        long t0 = System.nanoTime();
        var before = replica.conflictIds();
        List<Operation> fresh = log.mergeAll(ops);
        boolean rebuilt = false;
        if (!fresh.isEmpty()) {
            Hlc max = fresh.get(0).hlc();
            for (Operation op : fresh) if (op.hlc().compareTo(max) > 0) max = op.hlc();
            clock.update(max);
            rebuilt = replica.integrate(fresh);
        }
        long v0 = System.nanoTime();
        List<String> violations = IntegrityChecker.validate(replica.state());
        integrityNanos += System.nanoTime() - v0;
        List<Conflict> newConflicts = new ArrayList<>();
        for (Conflict c : replica.conflicts()) if (!before.contains(c.id())) newConflicts.add(c);
        return new MergeResult(fresh.size(), newConflicts, System.nanoTime() - t0, violations.isEmpty(), violations, rebuilt);
    }

    // ------------------------------------------------------------------ inspection

    public String stateHash() { return StateHasher.hash(replica.state()); }
    public List<String> validate() { return IntegrityChecker.validate(replica.state()); }
    public boolean isValid() { return validate().isEmpty(); }
}
