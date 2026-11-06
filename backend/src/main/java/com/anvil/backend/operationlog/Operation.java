package com.anvil.backend.operationlog;

import com.anvil.backend.crdt.Hlc;
import com.anvil.backend.relational.TableDef;
import java.util.Comparator;
import java.util.Map;

/**
 * One accepted, immutable, row-level operation. This is the unit that is logged and replicated.
 *
 * @param opId     globally unique id: {@code <peerId>-<seq>}
 * @param peerId   peer that created it (origin)
 * @param seq      1,2,3... per origin peer; contiguous, which makes version vectors work
 * @param hlc      Hybrid Logical Clock timestamp
 * @param type     CREATE_TABLE / INSERT / UPDATE / DELETE
 * @param table    table name
 * @param key      primary key value of the affected row (null for CREATE_TABLE)
 * @param fields   INSERT: the whole row; UPDATE: only the changed columns; DELETE: empty
 * @param tableDef schema payload (only for CREATE_TABLE)
 * @param context  version vector of the origin peer when the op was created: tells us which
 *                 operations the origin had already seen (used to detect concurrency)
 */
public record Operation(String opId, String peerId, long seq, Hlc hlc, OpType type, String table,
                        Object key, Map<String, Object> fields, TableDef tableDef,
                        Map<String, Long> context) {

    /** The canonical total order in which every peer replays the operations. */
    public static final Comparator<Operation> CANONICAL =
            Comparator.comparing(Operation::hlc).thenComparing(Operation::opId);

    /** True if this operation was already known to {@code other}'s origin when it was created. */
    public boolean happenedBefore(Operation other) {
        if (peerId.equals(other.peerId)) return seq < other.seq;
        return other.context.getOrDefault(peerId, 0L) >= seq;
    }

    public boolean concurrentWith(Operation other) {
        return !happenedBefore(other) && !other.happenedBefore(this);
    }

    /** Short readable form such as {@code INSERT student {id=3, name='Rahul'}}. */
    public String describe() {
        return switch (type) {
            case CREATE_TABLE -> "CREATE TABLE " + table;
            case DELETE -> "DELETE " + table + " WHERE key=" + format(key);
            case INSERT -> "INSERT " + table + " " + formatFields();
            case UPDATE -> "UPDATE " + table + " key=" + format(key) + " SET " + formatFields();
        };
    }

    private String formatFields() {
        StringBuilder sb = new StringBuilder("{");
        fields.forEach((k, v) -> {
            if (sb.length() > 1) sb.append(", ");
            sb.append(k).append('=').append(format(v));
        });
        return sb.append('}').toString();
    }

    public static String format(Object v) {
        if (v == null) return "NULL";
        if (v instanceof String s) return "'" + s + "'";
        return String.valueOf(v);
    }
}
