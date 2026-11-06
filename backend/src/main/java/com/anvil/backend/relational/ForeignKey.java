package com.anvil.backend.relational;

/** {@code column} of the owning table references {@code refTable(refColumn)}. */
public record ForeignKey(String column, String refTable, String refColumn) {
}
