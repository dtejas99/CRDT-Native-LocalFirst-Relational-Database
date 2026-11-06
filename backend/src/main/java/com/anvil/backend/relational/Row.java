package com.anvil.backend.relational;

import com.anvil.backend.crdt.Hlc;
import com.anvil.backend.crdt.LwwRegister;
import java.util.Map;
import java.util.TreeMap;

/** One row. Every cell is an {@link LwwRegister}; the row remembers which operation created it. */
public final class Row {
    private final Object pk;
    private final String createdBy;
    private final TreeMap<String, LwwRegister<Object>> cells;

    public Row(Object pk, String createdBy, Map<String, Object> values, Hlc hlc) {
        this.pk = pk;
        this.createdBy = createdBy;
        this.cells = new TreeMap<>();
        values.forEach((col, v) -> cells.put(col, new LwwRegister<>(v, hlc, createdBy)));
    }

    private Row(Object pk, String createdBy, TreeMap<String, LwwRegister<Object>> cells) {
        this.pk = pk;
        this.createdBy = createdBy;
        this.cells = cells;
    }

    public Object pk() { return pk; }
    public String createdBy() { return createdBy; }
    public Object get(String col) { return cells.get(col).value(); }
    public LwwRegister<Object> cell(String col) { return cells.get(col); }

    void write(String col, Object value, Hlc hlc, String opId) {
        cells.put(col, cells.get(col).assign(value, hlc, opId));
    }

    /** Plain column -> value view of the row. */
    public Map<String, Object> values() {
        TreeMap<String, Object> m = new TreeMap<>();
        cells.forEach((k, v) -> m.put(k, v.value()));
        return m;
    }

    Row copy() {
        return new Row(pk, createdBy, new TreeMap<>(cells));
    }
}
