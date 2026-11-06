package com.anvil.backend.relational;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/** The materialized relational state of ONE peer: all tables and rows. */
public final class DatabaseState {

    /** A foreign key seen from the parent side: {@code childTable.fk.column -> parent}. */
    public record FkRef(String childTable, ForeignKey fk) {
    }

    private final TreeMap<String, Table> tables = new TreeMap<>();

    public Table table(String name) { return tables.get(name); }
    public Iterable<Table> tables() { return tables.values(); }
    public int tableCount() { return tables.size(); }

    void add(Table t) { tables.put(t.name(), t); }

    public int rowCount() {
        int n = 0;
        for (Table t : tables.values()) n += t.size();
        return n;
    }

    /** Every foreign key (in any table) that points at {@code parentTable}. */
    public List<FkRef> referencing(String parentTable) {
        List<FkRef> out = new ArrayList<>();
        for (Table t : tables.values()) {
            for (ForeignKey fk : t.def().foreignKeys()) {
                if (fk.refTable().equals(parentTable)) out.add(new FkRef(t.name(), fk));
            }
        }
        return out;
    }

    /** The parent row a foreign key value points to (null if missing). */
    public Row findParent(ForeignKey fk, Object value) {
        Table p = tables.get(fk.refTable());
        return p == null ? null : p.findBy(fk.refColumn(), value);
    }

    public DatabaseState copy() {
        DatabaseState s = new DatabaseState();
        tables.forEach((n, t) -> s.tables.put(n, t.copy()));
        return s;
    }
}
