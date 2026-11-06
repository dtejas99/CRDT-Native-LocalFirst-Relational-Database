package com.anvil.backend.constraint;

import com.anvil.backend.relational.Column;
import com.anvil.backend.relational.DatabaseState;
import com.anvil.backend.relational.ForeignKey;
import com.anvil.backend.relational.Row;
import com.anvil.backend.relational.Table;
import com.anvil.backend.relational.TableDef;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Independent whole-database audit. It deliberately does NOT use the unique indexes the engine
 * maintains: it re-scans every row, so it can catch a bug in the engine itself. ANVIL runs it
 * after every merge and before declaring a state valid.
 */
public final class IntegrityChecker {
    private IntegrityChecker() {
    }

    /** Returns a list of violations; an empty list means the database is constraint-valid. */
    public static List<String> validate(DatabaseState state) {
        List<String> violations = new ArrayList<>();
        Map<String, Map<String, Set<Object>>> valuesSeen = new HashMap<>();
        for (Table t : state.tables()) {
            TableDef d = t.def();
            for (String col : keyColumns(d)) {
                valuesSeen.computeIfAbsent(t.name(), k -> new HashMap<>()).put(col, new HashSet<>());
            }
        }
        for (Table t : state.tables()) {
            TableDef d = t.def();
            Map<String, Set<Object>> seen = valuesSeen.get(t.name());
            for (Row r : t.rows()) {
                if (!Objects.equals(r.pk(), r.get(d.primaryKey()))) {
                    violations.add(t.name() + ": row key " + r.pk() + " does not match its primary key column");
                }
                for (Column c : d.columns()) {
                    if ((c.notNull() || c.name().equals(d.primaryKey())) && r.get(c.name()) == null) {
                        violations.add(t.name() + "[" + r.pk() + "]: NOT NULL violated on " + c.name());
                    }
                }
                for (String col : keyColumns(d)) {
                    Object v = r.get(col);
                    if (v != null && !seen.get(col).add(v)) {
                        violations.add(t.name() + ": duplicate value " + v + " in "
                                + (col.equals(d.primaryKey()) ? "PRIMARY KEY " : "UNIQUE ") + col);
                    }
                }
            }
        }
        for (Table t : state.tables()) {
            for (ForeignKey fk : t.def().foreignKeys()) {
                Table parent = state.table(fk.refTable());
                if (parent == null) {
                    violations.add(t.name() + ": references missing table " + fk.refTable());
                    continue;
                }
                Set<Object> parentValues = new HashSet<>();
                for (Row p : parent.rows()) parentValues.add(p.get(fk.refColumn()));
                for (Row r : t.rows()) {
                    Object v = r.get(fk.column());
                    if (v != null && !parentValues.contains(v)) {
                        violations.add(t.name() + "[" + r.pk() + "]: FOREIGN KEY " + fk.column() + "=" + v
                                + " has no parent in " + fk.refTable() + "." + fk.refColumn());
                    }
                }
            }
        }
        return violations;
    }

    private static List<String> keyColumns(TableDef d) {
        List<String> cols = new ArrayList<>();
        cols.add(d.primaryKey());
        for (String u : d.uniqueColumns()) if (!cols.contains(u)) cols.add(u);
        return cols;
    }
}
