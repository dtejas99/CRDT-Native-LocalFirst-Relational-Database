package com.anvil.agent;

import java.util.List;
import java.util.Locale;
import java.util.TreeMap;

/** Shared, explicit table allowlist for baseline inspection and synchronizable SQL writes. */
final class SynchronizedTableAllowlist {
    private final List<String> names;

    SynchronizedTableAllowlist(String configured) {
        if (configured == null || configured.isBlank()) {
            names = List.of();
            return;
        }
        TreeMap<String, String> parsed = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (String item : configured.split(",")) {
            String name = item.trim();
            if (!name.matches("[A-Za-z_][A-Za-z0-9_$]*") || reserved(name))
                throw new IllegalArgumentException("ANVIL_SYNC_TABLES contains an invalid or reserved table name");
            if (parsed.putIfAbsent(name, name) != null)
                throw new IllegalArgumentException("ANVIL_SYNC_TABLES contains duplicate table names");
        }
        names = parsed.values().stream().toList();
    }

    List<String> names() { return names; }

    boolean isEmpty() { return names.isEmpty(); }

    boolean allows(String table) {
        if (table == null || reserved(table)) return false;
        return names.stream().anyMatch(name -> name.equalsIgnoreCase(table));
    }

    private static boolean reserved(String table) {
        return table.toLowerCase(Locale.ROOT).startsWith("__anvil_");
    }
}
