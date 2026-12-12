package com.anvil.agent;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Read-only description of one canonical business-data checkpoint. */
public record BaselineManifest(int protocolVersion, String baselineId, List<String> synchronizedTables,
                               String schemaHash, String dataHash, Map<String, Long> frontier,
                               HlcCheckpoint hlcCheckpoint, long synchronizedRowCount,
                               long otherBusinessRowCount) {
    public static final int CURRENT_VERSION = 2;

    public BaselineManifest {
        synchronizedTables = synchronizedTables == null ? List.of() : synchronizedTables.stream().sorted().toList();
        // Preserve malformed wire data long enough for hasValidId() to reject it safely.
        // LinkedHashMap permits null keys/values; sorting is only done after validation.
        frontier = frontier == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(frontier));
    }

    public record HlcCheckpoint(long physical, int logical, String nodeId) {}

    public static BaselineManifest create(List<String> tables, String schemaHash, String dataHash,
                                          Map<String, Long> frontier, HlcCheckpoint hlc) {
        return create(tables, schemaHash, dataHash, frontier, hlc, 0, 0);
    }

    public static BaselineManifest create(List<String> tables, String schemaHash, String dataHash,
                                          Map<String, Long> frontier, HlcCheckpoint hlc,
                                          long synchronizedRowCount, long otherBusinessRowCount) {
        if (!validFrontier(frontier, hlc))
            throw new IllegalArgumentException("Baseline frontier must include a valid local peer sequence and valid entries");
        BaselineManifest unsigned = new BaselineManifest(CURRENT_VERSION, "", tables, schemaHash,
                dataHash, frontier, hlc, synchronizedRowCount, otherBusinessRowCount);
        return new BaselineManifest(CURRENT_VERSION, OutboxTransactionService.sha256(unsigned.canonicalMaterial()),
                unsigned.synchronizedTables(), schemaHash, dataHash, unsigned.frontier(), hlc,
                synchronizedRowCount, otherBusinessRowCount);
    }

    public boolean hasValidId() {
        if (protocolVersion != CURRENT_VERSION || baselineId == null || !baselineId.matches("[0-9a-f]{64}")
                || schemaHash == null || !schemaHash.matches("[0-9a-f]{64}")
                || dataHash == null || !dataHash.matches("[0-9a-f]{64}") || hlcCheckpoint == null
                || hlcCheckpoint.physical() < 0 || hlcCheckpoint.logical() < 0 || !isUuid(hlcCheckpoint.nodeId())
                || synchronizedRowCount < 0 || otherBusinessRowCount < 0)
            return false;
        if (synchronizedTables.isEmpty()) return false;
        String previous = null;
        for (String table : synchronizedTables) {
            if (table == null || !table.matches("[A-Za-z_][A-Za-z0-9_$]*")
                    || table.toLowerCase(Locale.ROOT).startsWith("__anvil_")
                    || (previous != null && previous.compareTo(table) >= 0)) return false;
            previous = table;
        }
        if (!validFrontier(frontier, hlcCheckpoint)) return false;
        try { return baselineId.equals(OutboxTransactionService.sha256(canonicalMaterial())); }
        catch (RuntimeException e) { return false; }
    }

    private static boolean validFrontier(Map<String, Long> frontier, HlcCheckpoint checkpoint) {
        if (frontier == null || checkpoint == null || !isUuid(checkpoint.nodeId())) return false;
        boolean localPeerPresent = false;
        for (Map.Entry<String, Long> entry : frontier.entrySet()) {
            if (!isUuid(entry.getKey()) || entry.getValue() == null || entry.getValue() < 0) return false;
            if (entry.getKey().equalsIgnoreCase(checkpoint.nodeId())) localPeerPresent = true;
        }
        return localPeerPresent;
    }

    private static boolean isUuid(String value) {
        try { return value != null && java.util.UUID.fromString(value).toString().equalsIgnoreCase(value); }
        catch (IllegalArgumentException e) { return false; }
    }

    private String canonicalMaterial() {
        StringBuilder value = new StringBuilder("ANVIL-BASELINE-").append(protocolVersion).append('\n');
        append(value, String.join("\n", synchronizedTables));
        append(value, schemaHash);
        append(value, dataHash);
        append(value, Long.toString(synchronizedRowCount));
        append(value, Long.toString(otherBusinessRowCount));
        new TreeMap<>(frontier).forEach((peer, sequence) -> {
            append(value, peer);
            append(value, Long.toString(sequence));
        });
        if (hlcCheckpoint == null) {
            append(value, ""); append(value, ""); append(value, "");
        } else {
            append(value, Long.toString(hlcCheckpoint.physical()));
            append(value, Integer.toString(hlcCheckpoint.logical()));
            append(value, hlcCheckpoint.nodeId());
        }
        return value.toString();
    }

    private static void append(StringBuilder target, String part) {
        byte[] bytes = (part == null ? "" : part).getBytes(StandardCharsets.UTF_8);
        target.append(bytes.length).append(':').append(part == null ? "" : part).append('\n');
    }
}
