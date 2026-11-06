package com.anvil.backend.parser;

import com.anvil.backend.exception.SqlException;
import java.util.List;
import java.util.Map;

/** One WHERE condition: {@code column op literal}. Several are combined with AND. */
public record Predicate(String column, String op, Object literal) {

    public boolean matches(Map<String, Object> row) {
        Object v = row.get(column);
        switch (op) {
            case "IS NULL": return v == null;
            case "IS NOT NULL": return v != null;
            default: break;
        }
        if (v == null || literal == null) return false;
        int c = compare(v, literal);
        return switch (op) {
            case "=" -> c == 0;
            case "!=" -> c != 0;
            case "<" -> c < 0;
            case ">" -> c > 0;
            case "<=" -> c <= 0;
            case ">=" -> c >= 0;
            default -> throw new SqlException("Unsupported operator " + op);
        };
    }

    public static boolean all(List<Predicate> where, Map<String, Object> row) {
        for (Predicate p : where) if (!p.matches(row)) return false;
        return true;
    }

    public static int compare(Object a, Object b) {
        if (a instanceof Long x && b instanceof Long y) return Long.compare(x, y);
        if (a instanceof String x && b instanceof String y) return x.compareTo(y);
        throw new SqlException("Cannot compare " + a + " with " + b);
    }
}
