package com.anvil.backend.validation;

import com.anvil.backend.relational.Column;
import com.anvil.backend.relational.DatabaseState;
import com.anvil.backend.relational.Row;
import com.anvil.backend.relational.Table;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Deterministic SHA-256 fingerprint of a database state (schemas + all rows, in key order).
 * Two peers have converged exactly when their hashes are equal.
 */
public final class StateHasher {
    private StateHasher() {
    }

    public static String canonical(DatabaseState state) {
        StringBuilder sb = new StringBuilder();
        for (Table t : state.tables()) {
            sb.append("T|").append(t.def().canonical()).append('\n');
            for (Row r : t.rows()) {
                for (Column c : t.def().columns()) {
                    Object v = r.get(c.name());
                    if (v == null) sb.append("N");
                    else if (v instanceof Long) sb.append("I:").append(v);
                    else sb.append("S:").append(v);
                    sb.append('\u001f');
                }
                sb.append('\n');
            }
        }
        return sb.toString();
    }

    public static String hash(DatabaseState state) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(canonical(state).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : d) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String shortHash(String hash) {
        return hash.substring(0, 12).toUpperCase();
    }
}
