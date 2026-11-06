package com.anvil.backend.relational;

import com.anvil.backend.exception.SqlException;
import java.util.ArrayList;
import java.util.List;

/** Schema of one table: columns, a single-column PRIMARY KEY, UNIQUE columns and FOREIGN KEYs. */
public final class TableDef {
    private final String name;
    private final List<Column> columns;
    private final String primaryKey;
    private final List<String> uniqueColumns;
    private final List<ForeignKey> foreignKeys;

    public TableDef(String name, List<Column> columns, String primaryKey,
                    List<String> uniqueColumns, List<ForeignKey> foreignKeys) {
        this.name = name;
        this.columns = List.copyOf(columns);
        this.primaryKey = primaryKey;
        this.uniqueColumns = List.copyOf(uniqueColumns);
        this.foreignKeys = List.copyOf(foreignKeys);
        if (primaryKey == null) throw new SqlException("Table '" + name + "' needs a PRIMARY KEY");
        if (!hasColumn(primaryKey)) throw new SqlException("PRIMARY KEY column '" + primaryKey + "' does not exist");
        List<String> seen = new ArrayList<>();
        for (Column c : columns) {
            if (seen.contains(c.name())) throw new SqlException("Duplicate column '" + c.name() + "'");
            seen.add(c.name());
        }
        for (String u : uniqueColumns) {
            if (!hasColumn(u)) throw new SqlException("UNIQUE column '" + u + "' does not exist");
        }
        for (ForeignKey fk : foreignKeys) {
            if (!hasColumn(fk.column())) throw new SqlException("FOREIGN KEY column '" + fk.column() + "' does not exist");
            if (column(fk.column()).type() != ColumnType.INT && column(fk.column()).type() != ColumnType.TEXT) {
                throw new SqlException("Unsupported FOREIGN KEY column type");
            }
        }
    }

    public String name() { return name; }
    public List<Column> columns() { return columns; }
    public String primaryKey() { return primaryKey; }
    public List<String> uniqueColumns() { return uniqueColumns; }
    public List<ForeignKey> foreignKeys() { return foreignKeys; }

    public boolean hasColumn(String col) {
        for (Column c : columns) if (c.name().equals(col)) return true;
        return false;
    }

    public Column column(String col) {
        for (Column c : columns) if (c.name().equals(col)) return c;
        throw new SqlException("Column '" + col + "' does not exist in table '" + name + "'");
    }

    /** True for the primary key and for UNIQUE columns: values of these columns identify a row. */
    public boolean isKeyLike(String col) {
        return col.equals(primaryKey) || uniqueColumns.contains(col);
    }

    /** Stable text form of the schema; used for equality and for the state hash. */
    public String canonical() {
        StringBuilder sb = new StringBuilder(name).append('(');
        for (Column c : columns) {
            sb.append(c.name()).append(' ').append(c.type()).append(c.notNull() ? " NN" : "").append(',');
        }
        sb.append(")pk=").append(primaryKey).append(";u=");
        sb.append(String.join(",", uniqueColumns.stream().sorted().toList())).append(";fk=");
        foreignKeys.stream()
                .map(f -> f.column() + ">" + f.refTable() + "." + f.refColumn())
                .sorted().forEach(s -> sb.append(s).append(','));
        return sb.toString();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof TableDef t && t.canonical().equals(canonical());
    }

    @Override
    public int hashCode() {
        return canonical().hashCode();
    }
}
