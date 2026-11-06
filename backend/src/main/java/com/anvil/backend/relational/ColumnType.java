package com.anvil.backend.relational;

import com.anvil.backend.exception.SqlException;

/** The two column types ANVIL supports: INT (stored as Long) and TEXT (stored as String). */
public enum ColumnType {
    INT, TEXT;

    /** Checks a value against this type and normalizes it (Integer becomes Long). */
    public Object coerce(Object v, String column) {
        if (v == null) return null;
        if (this == INT) {
            if (v instanceof Long) return v;
            if (v instanceof Integer i) return i.longValue();
            throw new SqlException("Column '" + column + "' expects INT but got " + v);
        }
        if (v instanceof String) return v;
        throw new SqlException("Column '" + column + "' expects TEXT but got " + v);
    }
}
