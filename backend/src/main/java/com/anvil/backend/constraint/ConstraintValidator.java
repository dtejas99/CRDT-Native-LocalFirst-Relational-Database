package com.anvil.backend.constraint;

import com.anvil.backend.relational.Column;
import com.anvil.backend.relational.Row;
import com.anvil.backend.relational.Table;
import com.anvil.backend.relational.TableDef;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Pure checks for NOT NULL, PRIMARY KEY and UNIQUE. (FOREIGN KEY checks need the whole state.) */
public final class ConstraintValidator {
    private ConstraintValidator() {
    }

    /** An existing row that clashes with a row we want to write. */
    public static final class Collision {
        public final Row row;
        public final List<String> constraints = new ArrayList<>();
        /** Ids of the operations that wrote the clashing values (the incumbent's claim). */
        public final Set<String> tags = new TreeSet<>();

        Collision(Row row) {
            this.row = row;
        }
    }

    /** Returns a message if a NOT NULL / primary key column is null, else null. */
    public static String notNullViolation(TableDef d, Map<String, Object> values) {
        for (Column c : d.columns()) {
            if ((c.notNull() || c.name().equals(d.primaryKey())) && values.get(c.name()) == null) {
                return "NOT NULL constraint violated: column '" + c.name() + "' of table '" + d.name() + "'";
            }
        }
        return null;
    }

    /**
     * Finds existing rows that collide with {@code values}.
     *
     * @param checkPk    also check the primary key (true for INSERT)
     * @param uniqueCols the UNIQUE columns to check
     * @param ignore     a row that may not count as a collision (the row being updated)
     */
    public static TreeMap<Object, Collision> findCollisions(Table t, Map<String, Object> values, boolean checkPk,
                                                           Collection<String> uniqueCols, Row ignore) {
        TreeMap<Object, Collision> out = new TreeMap<>();
        TableDef d = t.def();
        if (checkPk) {
            Row r = t.get(values.get(d.primaryKey()));
            if (r != null && r != ignore) {
                Collision c = out.computeIfAbsent(r.pk(), k -> new Collision(r));
                c.constraints.add("PRIMARY KEY (" + d.primaryKey() + ")");
                c.tags.add(r.createdBy());
            }
        }
        for (String col : uniqueCols) {
            if (col.equals(d.primaryKey())) continue;
            Object v = values.get(col);
            if (v == null) continue;
            Row r = t.findBy(col, v);
            if (r != null && r != ignore) {
                Collision c = out.computeIfAbsent(r.pk(), k -> new Collision(r));
                c.constraints.add("UNIQUE (" + col + ")");
                c.tags.add(r.cell(col).tag());
            }
        }
        return out;
    }

    public static String describe(Collection<Collision> collisions) {
        List<String> parts = new ArrayList<>();
        for (Collision c : collisions) {
            parts.add(String.join(" + ", c.constraints) + " clashes with the existing row " + c.row.pk());
        }
        return String.join("; ", parts);
    }
}
