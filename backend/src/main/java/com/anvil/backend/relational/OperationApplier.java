package com.anvil.backend.relational;

import com.anvil.backend.conflict.Conflict;
import com.anvil.backend.conflict.ConflictResolver;
import com.anvil.backend.conflict.ConflictResolver.Decision;
import com.anvil.backend.conflict.ConflictRule;
import com.anvil.backend.conflict.ConflictType;
import com.anvil.backend.constraint.ConstraintValidator;
import com.anvil.backend.constraint.ConstraintValidator.Collision;
import com.anvil.backend.constraint.FkPolicy;
import com.anvil.backend.operationlog.OpStatus;
import com.anvil.backend.operationlog.Operation;
import com.anvil.backend.relational.DatabaseState.FkRef;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * Applies ONE operation to a {@link DatabaseState}, enforcing PRIMARY KEY, UNIQUE, NOT NULL and
 * FOREIGN KEY constraints. This class is the heart of ANVIL's deterministic merge.
 *
 * <h3>Two modes</h3>
 * <ul>
 *   <li><b>strict</b> (a user's local write): any violation rejects the operation and nothing
 *       changes. The operation is then never logged.</li>
 *   <li><b>replay</b> (materializing the log, including remote operations): operations are
 *       replayed in canonical HLC order. A violation here can only come from operations that
 *       were concurrent on different peers, so the conflict rules below decide the outcome.</li>
 * </ul>
 *
 * <h3>Conflict rules (replay mode)</h3>
 * <ol>
 *   <li>INSERT collides on PRIMARY KEY / UNIQUE with an existing row: the operation with the
 *       greater HLC wins (equal HLC time: greater Peer ID wins). Because we replay in ascending
 *       order the incoming INSERT is always the later one, so it evicts the existing row.</li>
 *   <li>UPDATE collides on UNIQUE: the UPDATE is rejected; an UPDATE never evicts a row.</li>
 *   <li>Parent DELETE vs child row: governed by {@link FkPolicy}.</li>
 * </ol>
 * Since the result depends only on the SET of operations (replayed in a fixed order), every peer
 * holding the same operations reaches exactly the same state.
 */
public final class OperationApplier {

    /** Later change of an earlier operation's status (e.g. EVICTED, CASCADED). */
    public record StatusChange(String opId, OpStatus status, String detail) {
    }

    /** Outcome of applying one operation. */
    public static final class Result {
        public OpStatus status = OpStatus.APPLIED;
        public String detail = "applied";
        public final List<Conflict> conflicts = new ArrayList<>();
        public final List<StatusChange> changes = new ArrayList<>();

        public boolean applied() {
            return status == OpStatus.APPLIED;
        }

        private Result fail(String message) {
            status = OpStatus.REJECTED;
            detail = message;
            return this;
        }

        private Result skip(String message) {
            status = OpStatus.SKIPPED;
            detail = message;
            return this;
        }
    }

    private final DatabaseState state;
    private final FkPolicy policy;
    private final Function<String, Operation> lookup;
    private final ConflictResolver resolver = new ConflictResolver();
    /** "table.column=value" -> the operation that removed that key (used only to explain FK conflicts). */
    private final Map<String, Operation> tombstones = new HashMap<>();

    public OperationApplier(DatabaseState state, FkPolicy policy, Function<String, Operation> lookup) {
        this.state = state;
        this.policy = policy;
        this.lookup = lookup;
    }

    public DatabaseState state() {
        return state;
    }

    public Result apply(Operation op, boolean strict) {
        return switch (op.type()) {
            case CREATE_TABLE -> createTable(op);
            case INSERT -> insert(op, strict);
            case UPDATE -> update(op, strict);
            case DELETE -> delete(op, strict);
        };
    }

    // ------------------------------------------------------------------ CREATE TABLE

    private Result createTable(Operation op) {
        Result r = new Result();
        TableDef d = op.tableDef();
        Table existing = state.table(d.name());
        if (existing != null) {
            if (existing.def().equals(d)) return r.skip("table already exists with an identical definition");
            return r.fail("table '" + d.name() + "' already exists with a different definition "
                    + "(the first CREATE TABLE in canonical order wins)");
        }
        for (ForeignKey fk : d.foreignKeys()) {
            TableDef ref;
            if (fk.refTable().equals(d.name())) {
                ref = d;
            } else {
                Table rt = state.table(fk.refTable());
                ref = rt == null ? null : rt.def();
            }
            if (ref == null) return r.fail("foreign key references unknown table '" + fk.refTable() + "'");
            if (!ref.hasColumn(fk.refColumn()) || !ref.isKeyLike(fk.refColumn())) {
                return r.fail("foreign key must reference the PRIMARY KEY or a UNIQUE column of " + fk.refTable());
            }
            if (d.column(fk.column()).type() != ref.column(fk.refColumn()).type()) {
                return r.fail("foreign key column type does not match " + fk.refTable() + "." + fk.refColumn());
            }
        }
        state.add(new Table(d));
        return r;
    }

    // ------------------------------------------------------------------ INSERT

    private Result insert(Operation op, boolean strict) {
        Result r = new Result();
        Table t = state.table(op.table());
        if (t == null) return r.fail("table '" + op.table() + "' does not exist");
        TableDef d = t.def();
        Map<String, Object> values = new TreeMap<>();
        for (Column c : d.columns()) values.put(c.name(), op.fields().get(c.name()));
        Object pk = values.get(d.primaryKey());

        String nn = ConstraintValidator.notNullViolation(d, values);
        if (nn != null) return r.fail(nn);

        // 1. the new row's own foreign keys must have a parent
        for (ForeignKey fk : d.foreignKeys()) {
            Object v = values.get(fk.column());
            if (v == null) continue;
            boolean selfParent = fk.refTable().equals(d.name()) && Objects.equals(values.get(fk.refColumn()), v);
            if (!selfParent && state.findParent(fk, v) == null) return missingParent(op, d, fk, v, strict, r);
        }

        // 2. PRIMARY KEY / UNIQUE collisions with existing rows
        TreeMap<Object, Collision> collisions =
                ConstraintValidator.findCollisions(t, values, true, d.uniqueColumns(), null);
        Row newRow = new Row(pk, op.opId(), values, op.hlc());
        if (collisions.isEmpty()) {
            t.put(newRow);
            return r;
        }
        if (strict) return r.fail(ConstraintValidator.describe(collisions.values()));

        // replay mode: decide every collision with the deterministic rule
        Map<Collision, Operation> incumbentOps = new HashMap<>();
        boolean incomingWinsAll = true;
        for (Collision c : collisions.values()) {
            Operation inc = decisiveOp(c);
            incumbentOps.put(c, inc);
            if (inc != null && resolver.decide(inc, op).winner() == inc) incomingWinsAll = false;
        }
        if (policy == FkPolicy.RESTRICT) {
            for (Collision c : collisions.values()) {
                if (wouldOrphan(t, c.row, newRow)) {
                    Operation inc = incumbentOps.get(c);
                    if (inc != null) {
                        r.conflicts.add(resolver.keyConflict(typeOf(c), t.name(), String.join(" + ", c.constraints),
                                inc, op, ConflictRule.FK_RESTRICT_BLOCKS_EVICTION, inc,
                                "Peer " + op.peerId() + "'s operation " + op.opId()
                                        + " was rejected; the existing row " + t.name() + "[" + c.row.pk() + "] was kept."));
                    }
                    return r.fail("replacing row " + c.row.pk() + " would orphan child rows (policy RESTRICT)");
                }
            }
        }
        if (!incomingWinsAll) {
            for (Collision c : collisions.values()) {
                Operation inc = incumbentOps.get(c);
                if (inc == null) continue;
                Decision dec = resolver.decide(inc, op);
                r.conflicts.add(resolver.keyConflict(typeOf(c), t.name(), String.join(" + ", c.constraints), inc, op,
                        dec.rule(), dec.winner(), "Peer " + op.peerId() + "'s operation " + op.opId()
                                + " was rejected; the existing row " + t.name() + "[" + c.row.pk() + "] was kept."));
            }
            return r.fail("lost a PRIMARY KEY/UNIQUE conflict: " + ConstraintValidator.describe(collisions.values()));
        }
        // the incoming INSERT wins: evict every colliding row, then insert
        for (Collision c : collisions.values()) {
            t.remove(c.row);
            recordTombstones(t, c.row, op);
        }
        t.put(newRow);
        for (Collision c : collisions.values()) {
            Operation inc = incumbentOps.get(c);
            String why = "lost " + String.join(" + ", c.constraints) + " conflict to " + op.opId();
            r.changes.add(new StatusChange(c.row.createdBy(), OpStatus.EVICTED, why));
            for (String tag : c.tags) {
                if (!tag.equals(c.row.createdBy())) r.changes.add(new StatusChange(tag, OpStatus.EVICTED, why));
            }
            if (inc != null) {
                Decision dec = resolver.decide(inc, op);
                r.conflicts.add(resolver.keyConflict(typeOf(c), t.name(), String.join(" + ", c.constraints), inc, op,
                        dec.rule(), dec.winner(), "Peer " + inc.peerId() + "'s operation " + inc.opId()
                                + " lost: its row " + t.name() + "[" + c.row.pk() + "] was removed. Peer "
                                + op.peerId() + "'s row " + t.name() + "[" + pk + "] was kept."));
            }
            cascadeDependents(t, c.row, op, true, r);
        }
        return r;
    }

    // ------------------------------------------------------------------ UPDATE

    private Result update(Operation op, boolean strict) {
        Result r = new Result();
        Table t = state.table(op.table());
        if (t == null) return r.fail("table '" + op.table() + "' does not exist");
        TableDef d = t.def();
        Row row = t.get(op.key());
        if (row == null) return r.skip("row " + op.key() + " no longer exists (deleted, evicted or rejected earlier)");
        Map<String, Object> fields = op.fields();
        Map<String, Object> newValues = row.values();
        newValues.putAll(fields);

        String nn = ConstraintValidator.notNullViolation(d, newValues);
        if (nn != null) return r.fail(nn);

        List<String> changedUnique = new ArrayList<>();
        for (String col : fields.keySet()) {
            if (d.uniqueColumns().contains(col) && !Objects.equals(row.get(col), fields.get(col))) changedUnique.add(col);
        }
        TreeMap<Object, Collision> collisions = ConstraintValidator.findCollisions(t, newValues, false, changedUnique, row);
        if (!collisions.isEmpty()) {
            if (!strict) {
                for (Collision c : collisions.values()) {
                    Operation inc = decisiveOp(c);
                    if (inc == null) continue;
                    r.conflicts.add(resolver.keyConflict(ConflictType.UNIQUE, t.name(), String.join(" + ", c.constraints),
                            inc, op, ConflictRule.UPDATE_NEVER_EVICTS, inc, "Peer " + op.peerId() + "'s UPDATE "
                                    + op.opId() + " was rejected; the existing row " + t.name() + "[" + c.row.pk() + "] was kept."));
                }
            }
            return r.fail(ConstraintValidator.describe(collisions.values()));
        }
        for (ForeignKey fk : d.foreignKeys()) {
            if (!fields.containsKey(fk.column())) continue;
            Object v = fields.get(fk.column());
            if (v != null && !Objects.equals(v, row.get(fk.column())) && state.findParent(fk, v) == null) {
                return missingParent(op, d, fk, v, strict, r);
            }
        }
        for (FkRef ref : state.referencing(t.name())) {
            String rc = ref.fk().refColumn();
            if (!fields.containsKey(rc)) continue;
            Object oldV = row.get(rc);
            if (oldV == null || Objects.equals(oldV, fields.get(rc))) continue;
            if (!state.table(ref.childTable()).findAllBy(ref.fk().column(), oldV).isEmpty()) {
                return r.fail("UPDATE would orphan child rows of " + ref.childTable() + " that reference "
                        + t.name() + "." + rc + "=" + oldV);
            }
        }
        for (Map.Entry<String, Object> e : fields.entrySet()) {
            t.writeCell(row, e.getKey(), e.getValue(), op.hlc(), op.opId());
        }
        return r;
    }

    // ------------------------------------------------------------------ DELETE

    private Result delete(Operation op, boolean strict) {
        Result r = new Result();
        Table t = state.table(op.table());
        if (t == null) return r.fail("table '" + op.table() + "' does not exist");
        Row row = t.get(op.key());
        if (row == null) return r.skip("row " + op.key() + " no longer exists (already deleted, evicted or rejected)");
        if (policy == FkPolicy.RESTRICT) {
            boolean blocked = false;
            for (FkRef ref : state.referencing(t.name())) {
                Object rv = row.get(ref.fk().refColumn());
                for (Row child : state.table(ref.childTable()).findAllBy(ref.fk().column(), rv)) {
                    blocked = true;
                    Operation cop = lookup.apply(child.createdBy());
                    if (!strict && cop != null && op.concurrentWith(cop)) {
                        r.conflicts.add(resolver.foreignKeyConflict(fkDesc(ref.childTable(), ref.fk()),
                                t.name() + " " + ref.fk().refColumn() + "=" + rv, op, cop, policy,
                                ConflictRule.FK_RESTRICT_EARLIER_WINS, cop,
                                "Peer " + op.peerId() + "'s DELETE " + op.opId() + " was rejected; "
                                        + t.name() + "[" + row.pk() + "] and its child rows were kept."));
                    }
                }
            }
            if (blocked) return r.fail("DELETE restricted: child rows still reference " + t.name() + "[" + row.pk() + "]");
        }
        t.remove(row);
        recordTombstones(t, row, op);
        cascadeDependents(t, row, op, !strict, r);
        return r;
    }

    // ------------------------------------------------------------------ helpers

    /**
     * A child row whose parent value is missing. In replay mode, if the parent was removed by a
     * known operation, this is a foreign-key conflict governed by the FK policy.
     */
    private Result missingParent(Operation op, TableDef d, ForeignKey fk, Object v, boolean strict, Result r) {
        String msg = "FOREIGN KEY violated: " + fk.refTable() + "." + fk.refColumn() + "=" + v + " does not exist";
        Operation tomb = strict ? null : tombstones.get(tombKey(fk.refTable(), fk.refColumn(), v));
        if (tomb != null) {
            ConflictRule rule = policy == FkPolicy.CASCADE_DELETE
                    ? ConflictRule.FK_CASCADE_DELETE_WINS : ConflictRule.FK_RESTRICT_EARLIER_WINS;
            r.conflicts.add(resolver.foreignKeyConflict(fkDesc(d.name(), fk), fk.refTable() + " " + fk.refColumn() + "=" + v,
                    tomb, op, policy, rule, tomb, "Peer " + op.peerId() + "'s operation " + op.opId()
                            + " was rejected; " + fk.refTable() + " " + fk.refColumn() + "=" + v + " stays deleted."));
        }
        return r.fail(msg);
    }

    /** Removes child rows left without a parent after {@code removed} left {@code t}. */
    private void cascadeDependents(Table t, Row removed, Operation cause, boolean record, Result r) {
        for (FkRef ref : state.referencing(t.name())) {
            Object rv = removed.get(ref.fk().refColumn());
            if (rv == null || t.findBy(ref.fk().refColumn(), rv) != null) continue;
            Table child = state.table(ref.childTable());
            for (Row c : child.findAllBy(ref.fk().column(), rv)) {
                child.remove(c);
                recordTombstones(child, c, cause);
                String why = "removed by FK cascade: " + cause.opId() + " removed " + t.name() + "." + ref.fk().refColumn() + "=" + rv;
                r.changes.add(new StatusChange(c.createdBy(), OpStatus.CASCADED, why));
                Operation cop = lookup.apply(c.createdBy());
                if (record && cop != null && cause.concurrentWith(cop)) {
                    r.conflicts.add(resolver.foreignKeyConflict(fkDesc(ref.childTable(), ref.fk()),
                            t.name() + " " + ref.fk().refColumn() + "=" + rv, cause, cop, policy,
                            ConflictRule.FK_CASCADE_DELETE_WINS, cause, "Peer " + cop.peerId() + "'s operation "
                                    + cop.opId() + " was undone: " + child.name() + "[" + c.pk() + "] was removed by the cascade."));
                }
                cascadeDependents(child, c, cause, record, r);
            }
        }
    }

    private boolean wouldOrphan(Table t, Row removed, Row replacement) {
        for (FkRef ref : state.referencing(t.name())) {
            Object rv = removed.get(ref.fk().refColumn());
            if (rv == null || Objects.equals(replacement.get(ref.fk().refColumn()), rv)) continue;
            if (!state.table(ref.childTable()).findAllBy(ref.fk().column(), rv).isEmpty()) return true;
        }
        return false;
    }

    /** The incumbent's operation that is responsible for the clash: the one with the greatest HLC. */
    private Operation decisiveOp(Collision c) {
        Operation best = null;
        for (String tag : c.tags) {
            Operation o = lookup.apply(tag);
            if (o != null && (best == null || o.hlc().compareTo(best.hlc()) > 0)) best = o;
        }
        return best != null ? best : lookup.apply(c.row.createdBy());
    }

    private static ConflictType typeOf(Collision c) {
        return c.constraints.get(0).startsWith("PRIMARY KEY") ? ConflictType.PRIMARY_KEY : ConflictType.UNIQUE;
    }

    private void recordTombstones(Table t, Row row, Operation cause) {
        TableDef d = t.def();
        tombstones.put(tombKey(t.name(), d.primaryKey(), row.pk()), cause);
        for (String u : d.uniqueColumns()) {
            Object v = row.get(u);
            if (v != null) tombstones.put(tombKey(t.name(), u, v), cause);
        }
    }

    private static String tombKey(String table, String col, Object v) {
        return table + "." + col + "=" + v;
    }

    private static String fkDesc(String childTable, ForeignKey fk) {
        return "FOREIGN KEY " + childTable + "(" + fk.column() + ") -> " + fk.refTable() + "(" + fk.refColumn() + ")";
    }
}
