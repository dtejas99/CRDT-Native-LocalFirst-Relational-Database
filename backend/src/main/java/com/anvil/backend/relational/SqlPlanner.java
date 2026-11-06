package com.anvil.backend.relational;

import com.anvil.backend.exception.SqlException;
import com.anvil.backend.operationlog.OpType;
import com.anvil.backend.parser.Predicate;
import com.anvil.backend.parser.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Turns a write statement into row-level draft operations by looking at the current local
 * state. For example {@code UPDATE t SET x=1 WHERE y>5} becomes one UPDATE draft per matching
 * row. Replicating row-level operations (not SQL text) is what keeps every peer deterministic.
 */
public final class SqlPlanner {
    private SqlPlanner() {
    }

    /** An operation that has not yet received an id or timestamp. */
    public record Draft(OpType type, String table, Object key, Map<String, Object> fields, TableDef def) {
    }

    public static List<Draft> plan(Statement st, DatabaseState state) {
        List<Draft> out = new ArrayList<>();
        if (st instanceof Statement.CreateTable c) {
            out.add(new Draft(OpType.CREATE_TABLE, c.def().name(), null, new TreeMap<>(), c.def()));
        } else if (st instanceof Statement.Insert ins) {
            Table t = requireTable(state, ins.table());
            TableDef d = t.def();
            List<String> cols = ins.columns().isEmpty()
                    ? d.columns().stream().map(Column::name).toList() : ins.columns();
            for (String c : cols) d.column(c);
            for (List<Object> tuple : ins.rows()) {
                boolean explicit = !ins.columns().isEmpty();
                if ((explicit && tuple.size() != cols.size()) || tuple.size() > cols.size()) {
                    throw new SqlException("INSERT has " + tuple.size() + " values but " + cols.size() + " columns");
                }
                Map<String, Object> values = new TreeMap<>();
                for (Column c : d.columns()) values.put(c.name(), null);
                for (int i = 0; i < tuple.size(); i++) {
                    String col = cols.get(i);
                    values.put(col, d.column(col).type().coerce(tuple.get(i), col));
                }
                Object pk = values.get(d.primaryKey());
                if (pk == null) throw new SqlException("Primary key '" + d.primaryKey() + "' must not be NULL");
                out.add(new Draft(OpType.INSERT, d.name(), pk, values, null));
            }
        } else if (st instanceof Statement.Update up) {
            Table t = requireTable(state, up.table());
            TableDef d = t.def();
            checkWhere(d, up.where());
            Map<String, Object> set = new TreeMap<>();
            up.assignments().forEach((col, v) -> {
                if (col.equals(d.primaryKey())) throw new SqlException("The primary key cannot be updated");
                set.put(col, d.column(col).type().coerce(v, col));
            });
            for (Row r : t.rows()) {
                if (Predicate.all(up.where(), r.values())) {
                    out.add(new Draft(OpType.UPDATE, d.name(), r.pk(), new TreeMap<>(set), null));
                }
            }
        } else if (st instanceof Statement.Delete del) {
            Table t = requireTable(state, del.table());
            checkWhere(t.def(), del.where());
            for (Row r : t.rows()) {
                if (Predicate.all(del.where(), r.values())) {
                    out.add(new Draft(OpType.DELETE, t.name(), r.pk(), new TreeMap<>(), null));
                }
            }
        } else {
            throw new SqlException("Not a write statement");
        }
        return out;
    }

    private static Table requireTable(DatabaseState state, String name) {
        Table t = state.table(name);
        if (t == null) throw new SqlException("Table '" + name + "' does not exist");
        return t;
    }

    static void checkWhere(TableDef d, List<Predicate> where) {
        for (Predicate p : where) d.column(p.column());
    }
}
