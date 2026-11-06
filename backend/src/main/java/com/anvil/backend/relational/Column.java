package com.anvil.backend.relational;

/** One column of a table. */
public record Column(String name, ColumnType type, boolean notNull) {
}
