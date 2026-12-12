package com.anvil.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Reads complete committed local outbox transactions and durably stages relay downloads. */
@Repository
public class LocalSyncRepository {
    private static final int MAX_TRANSACTIONS = 100;
    private static final int MAX_EVENTS = 5_000;
    private static final int MAX_PAYLOAD_CHARS = 5_000_000;
    private static final int MAX_EVENT_CHARS = 256_000;

    private final JdbcTemplate jdbc;
    private final PeerMetadataRepository peerMetadata;
    private final ObjectMapper mapper;
    private final TransactionTemplate transactions;
    private volatile boolean initialized;

    public LocalSyncRepository(JdbcTemplate jdbc, PeerMetadataRepository peerMetadata, ObjectMapper mapper,
                               PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.peerMetadata = peerMetadata;
        this.mapper = mapper;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    public long uploadedThroughSequence() {
        ensureInitialized();
        return jdbc.queryForObject("SELECT uploaded_through_sequence FROM __anvil_sync_state WHERE singleton_id = 1", Long.class);
    }

    /** Returns a relay-sized page containing only whole transactions after the durable ack cursor. */
    public List<RelayWireDtos.Transaction> pendingTransactions() {
        ensureInitialized();
        long acknowledged = uploadedThroughSequence();
        String peerId = peerMetadata.read().peerId();
        List<TransactionHeader> headers = jdbc.query("SELECT transaction_id, peer_id, first_sequence, event_count, "
                        + "hlc_physical, hlc_logical FROM __anvil_transactions WHERE peer_id = ? "
                        + "AND first_sequence + event_count - 1 > ? ORDER BY first_sequence LIMIT ?",
                (rs, row) -> new TransactionHeader(rs.getString("transaction_id"), rs.getString("peer_id"),
                        rs.getLong("first_sequence"), rs.getInt("event_count"), rs.getLong("hlc_physical"),
                        rs.getInt("hlc_logical")), peerId, acknowledged, MAX_TRANSACTIONS);
        List<RelayWireDtos.Transaction> result = new ArrayList<>();
        long expectedSequence = acknowledged + 1;
        int eventCount = 0;
        int payloadChars = 0;
        for (TransactionHeader header : headers) {
            if (!peerId.equals(header.peerId()) || header.firstSequence() != expectedSequence || header.eventCount() < 1)
                throw new LocalSyncException("Local outbox sequence is incomplete or inconsistent");
            List<RelayWireDtos.Event> events = jdbc.query("SELECT event_id, peer_sequence, transaction_ordinal, "
                            + "transaction_event_count, payload_version, payload_json FROM __anvil_outbox "
                            + "WHERE transaction_id = ? ORDER BY transaction_ordinal",
                    (rs, row) -> new RelayWireDtos.Event(rs.getString("event_id"), rs.getLong("peer_sequence"),
                            rs.getInt("transaction_ordinal"), rs.getInt("transaction_event_count"),
                            rs.getInt("payload_version"), rs.getString("payload_json")), header.transactionId());
            if (events.size() != header.eventCount()) throw new LocalSyncException("Local outbox transaction is incomplete");
            int txnPayloadChars = 0;
            com.fasterxml.jackson.databind.JsonNode causalContext = null;
            Integer transactionPayloadVersion = null;
            for (int i = 0; i < events.size(); i++) {
                RelayWireDtos.Event event = events.get(i);
                if (event.peerSequence() != header.firstSequence() + i || event.transactionOrdinal() != i
                        || event.transactionEventCount() != header.eventCount() || !supportedPayloadVersion(event.payloadVersion())
                        || event.payloadJson() == null || event.payloadJson().length() > MAX_EVENT_CHARS)
                    throw new LocalSyncException("Local outbox event metadata is inconsistent or unsupported");
                if (transactionPayloadVersion != null && transactionPayloadVersion != event.payloadVersion())
                    throw new LocalSyncException("Local transaction mixes event payload versions");
                transactionPayloadVersion = event.payloadVersion();
                com.fasterxml.jackson.databind.JsonNode context = validateCausalPayload(event.payloadVersion(), peerId,
                        header.firstSequence(), event.payloadJson());
                if (context != null && causalContext != null && !causalContext.equals(context))
                    throw new LocalSyncException("Local transaction events contain different causal contexts");
                if (context != null) causalContext = context;
                txnPayloadChars = Math.addExact(txnPayloadChars, event.payloadJson().length());
            }
            if (txnPayloadChars > MAX_PAYLOAD_CHARS)
                throw new LocalSyncException("A complete local transaction exceeds the relay's 5 MB upload limit");
            if (!result.isEmpty() && (eventCount + events.size() > MAX_EVENTS
                    || payloadChars + txnPayloadChars > MAX_PAYLOAD_CHARS)) break;
            result.add(new RelayWireDtos.Transaction(header.transactionId(), peerId, header.firstSequence(),
                    header.eventCount(), header.hlcPhysical(), header.hlcLogical(), events));
            expectedSequence = Math.addExact(expectedSequence, header.eventCount());
            eventCount = Math.addExact(eventCount, events.size());
            payloadChars = Math.addExact(payloadChars, txnPayloadChars);
        }
        return List.copyOf(result);
    }

    public Map<String, Long> downloadWatermarks() {
        ensureInitialized();
        Map<String, Long> result = new TreeMap<>();
        jdbc.query("SELECT origin_peer_id, last_sequence FROM __anvil_sync_watermark ORDER BY origin_peer_id",
                (org.springframework.jdbc.core.RowCallbackHandler) rs -> result.put(rs.getString(1), rs.getLong(2)));
        return result;
    }

    public int pendingTransactionCount() {
        ensureInitialized();
        return jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_transactions t WHERE t.peer_id = ? "
                        + "AND t.first_sequence + t.event_count - 1 > ?", Integer.class,
                peerMetadata.read().peerId(), uploadedThroughSequence());
    }

    /** Stores complete received transactions and their new watermarks in the same MySQL transaction. */
    public int stageDownload(String localPeerId, RelayWireDtos.DownloadResponse response) {
        if (response == null || response.transactions() == null || response.nextSequences() == null)
            throw new LocalSyncException("Relay returned an incomplete download response");
        if (response.transactions().size() > 10) throw new LocalSyncException("Relay returned too many transactions in one page");
        ensureInitialized();
        try {
            return transactions.execute(status -> {
                peerMetadata.lockForUpdate();
                Map<String, Long> current = new TreeMap<>(downloadWatermarks());
                Map<String, Long> cursors = new TreeMap<>(current);
                int insertedTransactions = 0;
                for (RelayWireDtos.Transaction tx : response.transactions()) {
                    validateDownloadedTransaction(localPeerId, tx);
                    RelayWireDtos.Transaction existing = readInboxTransaction(tx.transactionId());
                    if (existing != null) {
                        if (!existing.equals(tx)) throw new LocalSyncException("Relay transaction ID conflicts with staged content");
                        long last = tx.firstSequence() + tx.eventCount() - 1L;
                        if (last > cursors.getOrDefault(tx.peerId(), 0L))
                            throw new LocalSyncException("Staged transaction exists beyond its persisted download watermark");
                        continue;
                    }
                    long cursor = cursors.getOrDefault(tx.peerId(), 0L);
                    if (tx.firstSequence() != cursor + 1)
                        throw new LocalSyncException("Relay download contains a sequence gap for origin " + tx.peerId());
                    storeTransaction(tx);
                    cursors.put(tx.peerId(), tx.firstSequence() + tx.eventCount() - 1L);
                    insertedTransactions++;
                }

                for (Map.Entry<String, Long> entry : response.nextSequences().entrySet()) {
                    String origin = entry.getKey();
                    Long nextSequence = entry.getValue();
                    if (origin == null || nextSequence == null || origin.equals(localPeerId) || nextSequence < 0)
                        throw new LocalSyncException("Relay returned an invalid origin watermark");
                    long stagedCursor = cursors.getOrDefault(origin, 0L);
                    if (nextSequence != stagedCursor || nextSequence < current.getOrDefault(origin, 0L))
                        throw new LocalSyncException("Relay watermark does not match the complete transactions staged locally");
                    saveWatermark(origin, nextSequence);
                }
                for (Map.Entry<String, Long> entry : cursors.entrySet()) {
                    if (!response.nextSequences().containsKey(entry.getKey())
                            && entry.getValue() != current.getOrDefault(entry.getKey(), 0L))
                        throw new LocalSyncException("Relay omitted a watermark for a downloaded origin");
                }
                updateAttempt("pull", "OK", null);
                return insertedTransactions;
            });
        } catch (DataAccessException e) {
            throw new LocalSyncException("Could not durably stage relay transactions", e);
        }
    }

    public void acknowledgeUpload(String peerId, long acknowledgedSequence, long expectedSequence) {
        ensureInitialized();
        try {
            transactions.executeWithoutResult(status -> {
                PersistentPeerState peer = peerMetadata.lockForUpdate();
                if (!peer.peerId().equals(peerId) || acknowledgedSequence != expectedSequence)
                    throw new LocalSyncException("Relay acknowledgement does not match the uploaded local sequence");
                long existing = uploadedThroughSequence();
                if (acknowledgedSequence < existing) throw new LocalSyncException("Relay acknowledgement moved backwards");
                jdbc.update("UPDATE __anvil_sync_state SET uploaded_through_sequence = ?, last_push_at = CURRENT_TIMESTAMP(6), "
                                + "last_push_status = 'OK', last_push_error = NULL WHERE singleton_id = 1",
                        acknowledgedSequence);
            });
        } catch (DataAccessException e) {
            throw new LocalSyncException("Could not persist relay upload acknowledgement", e);
        }
    }

    public void recordFailure(String direction, String message) {
        ensureInitialized();
        String columnAt = direction.equals("push") ? "last_push_at" : "last_pull_at";
        String columnStatus = direction.equals("push") ? "last_push_status" : "last_pull_status";
        String columnError = direction.equals("push") ? "last_push_error" : "last_pull_error";
        String safe = message == null || message.isBlank() ? "Synchronization failed" : message;
        if (safe.length() > 512) safe = safe.substring(0, 512);
        jdbc.update("UPDATE __anvil_sync_state SET " + columnAt + " = CURRENT_TIMESTAMP(6), " + columnStatus
                + " = 'ERROR', " + columnError + " = ? WHERE singleton_id = 1", safe);
    }

    public Map<String, Object> status(boolean configured) {
        ensureInitialized();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("relayConfigured", configured);
        result.put("peerId", peerMetadata.read().peerId());
        result.put("uploadedThroughSequence", uploadedThroughSequence());
        result.put("pendingTransactions", pendingTransactionCount());
        result.put("stagedTransactions", jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_inbox_transactions", Integer.class));
        result.put("downloadWatermarks", downloadWatermarks());
        jdbc.queryForObject("SELECT last_push_status, last_push_error, last_push_at, last_pull_status, last_pull_error, last_pull_at "
                        + "FROM __anvil_sync_state WHERE singleton_id = 1", (rs, row) -> {
                    result.put("lastPushStatus", rs.getString("last_push_status"));
                    result.put("lastPushError", rs.getString("last_push_error"));
                    result.put("lastPushAt", rs.getTimestamp("last_push_at"));
                    result.put("lastPullStatus", rs.getString("last_pull_status"));
                    result.put("lastPullError", rs.getString("last_pull_error"));
                    result.put("lastPullAt", rs.getTimestamp("last_pull_at"));
                    return 1;
                });
        return result;
    }

    private synchronized void ensureInitialized() {
        if (initialized) return;
        peerMetadata.ensureInitialized();
        Integer rows = jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_sync_state WHERE singleton_id = 1", Integer.class);
        if (rows == null || rows == 0) {
            jdbc.update("INSERT INTO __anvil_sync_state (singleton_id, uploaded_through_sequence) VALUES (1, 0)");
        }
        initialized = true;
    }

    private void validateDownloadedTransaction(String localPeerId, RelayWireDtos.Transaction tx) {
        if (tx == null || tx.peerId() == null || tx.peerId().equals(localPeerId) || tx.transactionId() == null
                || tx.firstSequence() < 1 || tx.eventCount() < 1 || tx.events() == null
                || tx.events().size() != tx.eventCount() || tx.hlcPhysical() < 0 || tx.hlcLogical() < 0)
            throw new LocalSyncException("Relay returned an invalid transaction envelope");
        com.fasterxml.jackson.databind.JsonNode transactionContext = null;
        Integer payloadVersion = null;
        for (int i = 0; i < tx.eventCount(); i++) {
            RelayWireDtos.Event event = tx.events().get(i);
            if (event == null || event.peerSequence() != tx.firstSequence() + i || event.transactionOrdinal() != i
                    || event.transactionEventCount() != tx.eventCount() || !supportedPayloadVersion(event.payloadVersion())
                    || event.eventId() == null || event.payloadJson() == null || event.payloadJson().length() > MAX_EVENT_CHARS)
                throw new LocalSyncException("Relay returned an incomplete or unsupported event bundle");
            if (payloadVersion != null && payloadVersion != event.payloadVersion())
                throw new LocalSyncException("Relay transaction mixes event payload versions");
            payloadVersion = event.payloadVersion();
            com.fasterxml.jackson.databind.JsonNode context = validateDownloadedEventPayload(tx, event);
            if (context != null && transactionContext != null && !transactionContext.equals(context))
                throw new LocalSyncException("Relay transaction contains inconsistent causal contexts");
            if (context != null) transactionContext = context;
        }
    }

    private static boolean supportedPayloadVersion(int version) { return version == 1 || version == 2; }

    private com.fasterxml.jackson.databind.JsonNode validateDownloadedEventPayload(RelayWireDtos.Transaction tx,
                                                                                   RelayWireDtos.Event event) {
        try {
            com.fasterxml.jackson.databind.JsonNode body = mapper.readTree(event.payloadJson());
            if (body == null || !body.isObject()) throw invalidDownloadedPayload(event.payloadVersion());
            requirePayloadText(body, "eventId", event.eventId());
            requirePayloadText(body, "peerId", tx.peerId());
            requirePayloadText(body, "transactionId", tx.transactionId());
            requirePayloadText(body, "table", null);
            requirePayloadText(body, "schemaVersion", null);
            requirePayloadText(body, "origin", null);
            if (!integralEquals(body.get("peerSequence"), event.peerSequence())
                    || !integralEquals(body.get("transactionOrdinal"), event.transactionOrdinal())
                    || !integralEquals(body.get("transactionEventCount"), tx.eventCount())
                    || !integralEquals(body.get("transactionHlcPhysical"), tx.hlcPhysical())
                    || !integralEquals(body.get("transactionHlcLogical"), tx.hlcLogical()))
                throw invalidDownloadedPayload(event.payloadVersion());
            requireUuid(tx.transactionId());
            requireUuid(tx.peerId());
            requireUuid(event.eventId());

            String operation = body.path("operation").asText("");
            com.fasterxml.jackson.databind.JsonNode before = body.get("before");
            com.fasterxml.jackson.databind.JsonNode after = body.get("after");
            boolean validShape = switch (operation) {
                case "INSERT" -> (before == null || before.isNull()) && after != null && after.isObject();
                case "UPDATE" -> before != null && before.isObject() && after != null && after.isObject();
                case "DELETE" -> before != null && before.isObject() && (after == null || after.isNull());
                default -> false;
            };
            com.fasterxml.jackson.databind.JsonNode key = body.path("primaryKey");
            com.fasterxml.jackson.databind.JsonNode columns = key.path("columns");
            com.fasterxml.jackson.databind.JsonNode values = key.path("values");
            if (!validShape || !columns.isArray() || columns.size() != 1 || !columns.get(0).isTextual()
                    || columns.get(0).asText().isBlank() || !values.isArray() || values.size() != 1
                    || !values.get(0).isValueNode() || values.get(0).isNull())
                throw invalidDownloadedPayload(event.payloadVersion());
            String primaryKey = columns.get(0).asText();
            if ((operation.equals("INSERT") || operation.equals("UPDATE"))
                    && !rowContainsKeyValue(after, primaryKey, values.get(0)))
                throw invalidDownloadedPayload(event.payloadVersion());
            if ((operation.equals("UPDATE") || operation.equals("DELETE"))
                    && !rowContainsKeyValue(before, primaryKey, values.get(0)))
                throw invalidDownloadedPayload(event.payloadVersion());

            if (event.payloadVersion() == 1) return null;
            return validateCausalPayload(body.get("causalContext"), tx.peerId(), tx.firstSequence());
        } catch (LocalSyncException e) {
            throw e;
        } catch (Exception e) {
            throw new LocalSyncException("Downloaded event payload is invalid", e);
        }
    }

    private com.fasterxml.jackson.databind.JsonNode validateCausalPayload(com.fasterxml.jackson.databind.JsonNode context,
                                                                           String peerId, long firstSequence) {
        if (context == null || !context.isObject()) throw new LocalSyncException("Version-2 event lacks causal context");
        com.fasterxml.jackson.databind.JsonNode ownSequence = context.get(peerId);
        if (ownSequence == null || !ownSequence.isIntegralNumber() || !ownSequence.canConvertToLong()
                || ownSequence.asLong() != firstSequence - 1)
            throw new LocalSyncException("Version-2 causal context does not include the preceding local sequence");
        var fields = context.fields();
        while (fields.hasNext()) {
            var entry = fields.next();
            try {
                String uuid = java.util.UUID.fromString(entry.getKey()).toString();
                if (!uuid.equalsIgnoreCase(entry.getKey())) throw new IllegalArgumentException();
            } catch (IllegalArgumentException e) {
                throw new LocalSyncException("Version-2 causal context has an invalid peer ID");
            }
            com.fasterxml.jackson.databind.JsonNode sequence = entry.getValue();
            if (!sequence.isIntegralNumber() || !sequence.canConvertToLong() || sequence.asLong() < 0)
                throw new LocalSyncException("Version-2 causal context has an invalid sequence");
        }
        return context;
    }

    private com.fasterxml.jackson.databind.JsonNode validateCausalPayload(int version, String peerId,
                                                                          long firstSequence, String payloadJson) {
        if (version == 1) return null;
        try {
            com.fasterxml.jackson.databind.JsonNode body = mapper.readTree(payloadJson);
            return validateCausalPayload(body == null ? null : body.get("causalContext"), peerId, firstSequence);
        } catch (LocalSyncException e) {
            throw e;
        } catch (Exception e) {
            throw new LocalSyncException("Version-2 causal metadata is invalid", e);
        }
    }

    private static boolean integralEquals(com.fasterxml.jackson.databind.JsonNode value, long expected) {
        return value != null && value.isIntegralNumber() && value.canConvertToLong() && value.asLong() == expected;
    }

    private static void requireUuid(String value) {
        try {
            if (value == null || !java.util.UUID.fromString(value).toString().equalsIgnoreCase(value))
                throw new IllegalArgumentException();
        } catch (IllegalArgumentException e) {
            throw new LocalSyncException("Downloaded event envelope contains an invalid UUID", e);
        }
    }

    private static boolean rowContainsKeyValue(com.fasterxml.jackson.databind.JsonNode row, String key,
                                                com.fasterxml.jackson.databind.JsonNode value) {
        var fields = row.fields();
        while (fields.hasNext()) {
            var field = fields.next();
            if (field.getKey().equalsIgnoreCase(key)) return field.getValue().equals(value);
        }
        return false;
    }

    private static void requirePayloadText(com.fasterxml.jackson.databind.JsonNode body, String field, String expected) {
        com.fasterxml.jackson.databind.JsonNode value = body.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank()
                || (expected != null && !expected.equals(value.asText())))
            throw new LocalSyncException("Downloaded event payload has invalid " + field);
    }

    private static LocalSyncException invalidDownloadedPayload(int version) {
        return new LocalSyncException("Version-" + version + " downloaded event payload has an invalid structure");
    }

    private RelayWireDtos.Transaction readInboxTransaction(String transactionId) {
        List<TransactionHeader> headers = jdbc.query("SELECT transaction_id, peer_id, first_sequence, event_count, "
                        + "hlc_physical, hlc_logical FROM __anvil_inbox_transactions WHERE transaction_id = ?",
                (rs, row) -> new TransactionHeader(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getInt(4),
                        rs.getLong(5), rs.getInt(6)), transactionId);
        if (headers.isEmpty()) return null;
        TransactionHeader h = headers.get(0);
        List<RelayWireDtos.Event> events = jdbc.query("SELECT event_id, peer_sequence, transaction_ordinal, "
                        + "transaction_event_count, payload_version, payload_json FROM __anvil_inbox_events "
                        + "WHERE transaction_id = ? ORDER BY transaction_ordinal",
                (rs, row) -> new RelayWireDtos.Event(rs.getString(1), rs.getLong(2), rs.getInt(3), rs.getInt(4),
                        rs.getInt(5), rs.getString(6)), transactionId);
        if (events.size() != h.eventCount()) throw new LocalSyncException("Staged inbox transaction is incomplete");
        return new RelayWireDtos.Transaction(h.transactionId(), h.peerId(), h.firstSequence(), h.eventCount(),
                h.hlcPhysical(), h.hlcLogical(), events);
    }

    private void storeTransaction(RelayWireDtos.Transaction tx) {
        String hash;
        try { hash = OutboxTransactionService.sha256(mapper.writeValueAsString(tx)); }
        catch (Exception e) { throw new LocalSyncException("Could not fingerprint downloaded transaction", e); }
        jdbc.update("INSERT INTO __anvil_inbox_transactions (transaction_id, peer_id, first_sequence, event_count, "
                        + "hlc_physical, hlc_logical, payload_hash) VALUES (?, ?, ?, ?, ?, ?, ?)",
                tx.transactionId(), tx.peerId(), tx.firstSequence(), tx.eventCount(), tx.hlcPhysical(), tx.hlcLogical(), hash);
        for (RelayWireDtos.Event event : tx.events()) {
            jdbc.update("INSERT INTO __anvil_inbox_events (event_id, peer_id, peer_sequence, transaction_id, "
                            + "transaction_ordinal, transaction_event_count, payload_version, payload_json) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    event.eventId(), tx.peerId(), event.peerSequence(), tx.transactionId(), event.transactionOrdinal(),
                    event.transactionEventCount(), event.payloadVersion(), event.payloadJson());
        }
    }

    private void saveWatermark(String origin, long sequence) {
        Integer rows = jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_sync_watermark WHERE origin_peer_id = ?",
                Integer.class, origin);
        if (rows == null || rows == 0) {
            jdbc.update("INSERT INTO __anvil_sync_watermark (origin_peer_id, last_sequence) VALUES (?, ?)", origin, sequence);
        } else {
            // MySQL may report zero changed rows when a retry writes the same cursor; existence is checked above.
            jdbc.update("UPDATE __anvil_sync_watermark SET last_sequence = ?, updated_at = CURRENT_TIMESTAMP(6) "
                    + "WHERE origin_peer_id = ?", sequence, origin);
        }
    }

    private void updateAttempt(String direction, String status, String error) {
        if (direction.equals("pull")) jdbc.update("UPDATE __anvil_sync_state SET last_pull_at = CURRENT_TIMESTAMP(6), "
                + "last_pull_status = ?, last_pull_error = ? WHERE singleton_id = 1", status, error);
    }

    private record TransactionHeader(String transactionId, String peerId, long firstSequence, int eventCount,
                                     long hlcPhysical, int hlcLogical) {}

    public static final class LocalSyncException extends RuntimeException {
        public LocalSyncException(String message) { super(message); }
        public LocalSyncException(String message, Throwable cause) { super(message, cause); }
    }
}
