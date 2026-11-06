package com.anvil.backend.relational;

import com.anvil.backend.crdt.Hlc;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/** Rows of one table (sorted by primary key) plus a hash index per UNIQUE column. */
public final class Table {
    private final TableDef def;
    private final TreeMap<Object, Row> rows = new TreeMap<>();
    private final Map<String, Map<Object, Object>> uniqueIndex = new HashMap<>();

    public Table(TableDef def) {
        this.def = def;
        for (String u : def.uniqueColumns()) {
            if (!u.equals(def.primaryKey())) uniqueIndex.put(u, new HashMap<>());
        }
    }

    public TableDef def() { return def; }
    public String name() { return def.name(); }
    public int size() { return rows.size(); }
    public Iterable<Row> rows() { return rows.values(); }
    public Row get(Object pk) { return rows.get(pk); }

    /** Finds the row whose {@code col} equals {@code value} (null if none). */
    public Row findBy(String col, Object value) {
        if (value == null) return null;
        if (col.equals(def.primaryKey())) return rows.get(value);
        Map<Object, Object> idx = uniqueIndex.get(col);
        if (idx != null) {
            Object pk = idx.get(value);
            return pk == null ? null : rows.get(pk);
        }
        for (Row r : rows.values()) if (Objects.equals(r.get(col), value)) return r;
        return null;
    }

    /** All rows whose {@code col} equals {@code value}, in primary-key order. */
    public List<Row> findAllBy(String col, Object value) {
        List<Row> out = new ArrayList<>();
        if (value == null) return out;
        for (Row r : rows.values()) if (Objects.equals(r.get(col), value)) out.add(r);
        return out;
    }

    void put(Row r) {
        rows.put(r.pk(), r);
        uniqueIndex.forEach((col, idx) -> {
            Object v = r.get(col);
            if (v != null) idx.put(v, r.pk());
        });
    }

    void remove(Row r) {
        rows.remove(r.pk());
        uniqueIndex.forEach((col, idx) -> {
            Object v = r.get(col);
            if (v != null) idx.remove(v);
        });
    }

    /** Writes one cell (LWW) and keeps the unique index in sync. */
    void writeCell(Row r, String col, Object value, Hlc hlc, String opId) {
        Map<Object, Object> idx = uniqueIndex.get(col);
        if (idx != null) {
            Object old = r.get(col);
            if (old != null) idx.remove(old);
        }
        r.write(col, value, hlc, opId);
        if (idx != null && r.get(col) != null) idx.put(r.get(col), r.pk());
    }

    Table copy() {
        Table t = new Table(def);
        for (Row r : rows.values()) t.put(r.copy());
        return t;
    }
}
