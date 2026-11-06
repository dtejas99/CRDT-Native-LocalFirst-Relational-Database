package com.anvil.backend.relational;

import com.anvil.backend.exception.SqlException;
import com.anvil.backend.parser.Predicate;
import com.anvil.backend.parser.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Runs a SELECT against a peer's local state. */
public final class SelectExecutor {
    private SelectExecutor() {
    }

    public static QueryResult run(Statement.Select s, DatabaseState state) {
        Table t = state.table(s.table());
        if (t == null) throw new SqlException("Table '" + s.table() + "' does not exist");
        TableDef d = t.def();
        SqlPlanner.checkWhere(d, s.where());
        List<String> cols = s.columns().isEmpty() ? d.columns().stream().map(Column::name).toList() : s.columns();
        for (String c : cols) d.column(c);
        List<Map<String, Object>> matched = new ArrayList<>();
        for (Row r : t.rows()) {
            Map<String, Object> v = r.values();
            if (Predicate.all(s.where(), v)) matched.add(v);
        }
        if (s.orderBy() != null) {
            d.column(s.orderBy());
            String ob = s.orderBy();
            matched.sort((a, b) -> {
                Object x = a.get(ob);
                Object y = b.get(ob);
                int c = x == null ? (y == null ? 0 : -1) : y == null ? 1 : Predicate.compare(x, y);
                return s.descending() ? -c : c;
            });
        }
        List<List<Object>> rows = new ArrayList<>();
        for (Map<String, Object> m : matched) {
            if (s.limit() >= 0 && rows.size() >= s.limit()) break;
            List<Object> row = new ArrayList<>();
            for (String c : cols) row.add(m.get(c));
            rows.add(row);
        }
        return new QueryResult(cols, rows);
    }
}
