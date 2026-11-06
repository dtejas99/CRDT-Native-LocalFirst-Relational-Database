package com.anvil.backend.relational;

import java.util.ArrayList;
import java.util.List;

/** Plain, display-friendly copy of one table (used by the API and the dashboard). */
public record TableSnapshot(String name, List<String> columns, String primaryKey, List<List<Object>> rows) {

    public static List<TableSnapshot> of(DatabaseState state) {
        List<TableSnapshot> out = new ArrayList<>();
        for (Table t : state.tables()) {
            List<String> cols = t.def().columns().stream().map(Column::name).toList();
            List<List<Object>> rows = new ArrayList<>();
            for (Row r : t.rows()) {
                List<Object> row = new ArrayList<>();
                for (String c : cols) row.add(r.get(c));
                rows.add(row);
            }
            out.add(new TableSnapshot(t.name(), cols, t.def().primaryKey(), rows));
        }
        return out;
    }
}
