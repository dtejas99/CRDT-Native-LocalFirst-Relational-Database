package com.anvil.backend.sync;

import com.anvil.backend.sync.RelayDtos.DownloadRequest;
import com.anvil.backend.sync.RelayDtos.DownloadResponse;
import com.anvil.backend.sync.RelayDtos.RelayEvent;
import com.anvil.backend.sync.RelayDtos.TransactionBundle;
import com.anvil.backend.sync.RelayDtos.UploadRequest;
import com.anvil.backend.sync.RelayDtos.UploadResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/** Durable event relay only: it stores envelopes, never materialized user tables. */
@Service
public class DurableRelayService {
    private static final int MAX_UPLOAD_TRANSACTIONS = 100;
    private static final int MAX_UPLOAD_EVENTS = 5_000;
    private static final int MAX_EVENT_PAYLOAD_CHARS = 256_000;
    private static final int MAX_UPLOAD_PAYLOAD_CHARS = 5_000_000;
    private static final int MAX_DOWNLOAD_TRANSACTIONS = 10;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper mapper;

    public DurableRelayService(JdbcTemplate jdbc, PlatformTransactionManager transactionManager, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        this.mapper = mapper;
    }

    public UploadResponse upload(String authenticatedPeerId, UploadRequest request) {
        if (request == null || request.transactions() == null) badRequest("transactions is required");
        if (request.transactions().size() > MAX_UPLOAD_TRANSACTIONS) badRequest("At most 100 transactions may be uploaded per request");
        int totalEvents = 0;
        int totalPayloadChars = 0;
        for (TransactionBundle transaction : request.transactions()) {
            validateBundle(authenticatedPeerId, transaction);
            totalEvents = Math.addExact(totalEvents, transaction.eventCount());
            for (RelayEvent event : transaction.events()) totalPayloadChars = Math.addExact(totalPayloadChars, event.payloadJson().length());
        }
        if (totalEvents > MAX_UPLOAD_EVENTS) badRequest("At most 5000 events may be uploaded per request");
        if (totalPayloadChars > MAX_UPLOAD_PAYLOAD_CHARS) badRequest("Uploaded event payloads exceed the 5 MB request limit");

        try {
            return transactions.execute(status -> {
                long lastSequence = jdbc.queryForObject(
                        "SELECT last_sequence FROM relay_peer WHERE peer_id = ? FOR UPDATE", Long.class, authenticatedPeerId);
                int accepted = 0;
                int duplicates = 0;
                for (TransactionBundle bundle : request.transactions()) {
                    String hash = hashBundle(bundle);
                    ExistingTransaction byId = findByTransactionId(bundle.transactionId());
                    if (byId != null) {
                        if (!authenticatedPeerId.equals(byId.peerId()) || !hash.equals(byId.payloadHash()))
                            conflict("transactionId was already stored with different content");
                        duplicates++;
                        continue;
                    }
                    ExistingTransaction bySequence = findByFirstSequence(authenticatedPeerId, bundle.firstSequence());
                    if (bySequence != null) conflict("peer sequence range is already stored by another transaction");
                    if (bundle.firstSequence() != lastSequence + 1)
                        conflict("peer sequence gap or replay; expected first sequence " + (lastSequence + 1));

                    jdbc.update("INSERT INTO relay_txn (transaction_id, peer_id, first_sequence, event_count, hlc_physical, hlc_logical, payload_hash) VALUES (?, ?, ?, ?, ?, ?, ?)",
                            bundle.transactionId(), authenticatedPeerId, bundle.firstSequence(), bundle.eventCount(),
                            bundle.hlcPhysical(), bundle.hlcLogical(), hash);
                    for (RelayEvent event : bundle.events()) {
                        jdbc.update("INSERT INTO relay_event (event_id, peer_id, peer_sequence, transaction_id, transaction_ordinal, transaction_event_count, payload_version, payload_json, payload_hash) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                                event.eventId(), authenticatedPeerId, event.peerSequence(), bundle.transactionId(),
                                event.transactionOrdinal(), event.transactionEventCount(), event.payloadVersion(),
                                event.payloadJson(), RelayPeerAuthService.sha256(event.payloadJson()));
                    }
                    lastSequence = Math.addExact(lastSequence, bundle.eventCount());
                    jdbc.update("UPDATE relay_peer SET last_sequence = ? WHERE peer_id = ?", lastSequence, authenticatedPeerId);
                    accepted++;
                }
                return new UploadResponse(authenticatedPeerId, accepted, duplicates, lastSequence);
            });
        } catch (DataIntegrityViolationException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Event ID or peer sequence conflicts with a stored event");
        }
    }

    public DownloadResponse download(String authenticatedPeerId, DownloadRequest request) {
        Map<String, Long> watermarks = request == null || request.afterSequences() == null
                ? Map.of() : request.afterSequences();
        Map<String, Long> knownSequences = new HashMap<>();
        jdbc.query("SELECT peer_id, last_sequence FROM relay_peer", rs -> {
            knownSequences.put(rs.getString("peer_id"), rs.getLong("last_sequence"));
        });
        Map<String, Long> next = new TreeMap<>();
        knownSequences.forEach((peer, highWater) -> {
            if (!peer.equals(authenticatedPeerId)) next.put(peer, 0L);
        });
        for (Map.Entry<String, Long> entry : watermarks.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null || entry.getValue() < 0)
                badRequest("afterSequences must map peer IDs to non-negative sequence numbers");
            if (entry.getKey().equals(authenticatedPeerId)) continue;
            Long highWater = knownSequences.get(entry.getKey());
            if (highWater == null) badRequest("afterSequences contains an unregistered peer ID");
            if (entry.getValue() > highWater) badRequest("afterSequences cannot exceed the relay's stored peer sequence");
            next.put(entry.getKey(), entry.getValue());
        }

        List<String> origins = next.keySet().stream().sorted().toList();
        List<TxHeader> candidates = new ArrayList<>();
        String sql = "SELECT transaction_id, peer_id, first_sequence, event_count, hlc_physical, hlc_logical "
                + "FROM relay_txn WHERE peer_id = ? AND first_sequence + event_count - 1 > ? "
                + "ORDER BY hlc_physical, hlc_logical, peer_id, first_sequence FETCH FIRST "
                + (MAX_DOWNLOAD_TRANSACTIONS + 1) + " ROWS ONLY";
        for (String origin : origins) {
            long after = next.get(origin);
            candidates.addAll(jdbc.query(sql, (rs, row) -> new TxHeader(rs.getString("transaction_id"),
                    rs.getString("peer_id"), rs.getLong("first_sequence"), rs.getInt("event_count"),
                    rs.getLong("hlc_physical"), rs.getInt("hlc_logical")), origin, after));
        }
        candidates.sort(Comparator.comparingLong(TxHeader::hlcPhysical).thenComparingInt(TxHeader::hlcLogical)
                .thenComparing(TxHeader::peerId).thenComparingLong(TxHeader::firstSequence));
        boolean hasMore = candidates.size() > MAX_DOWNLOAD_TRANSACTIONS;
        List<TransactionBundle> result = new ArrayList<>();
        for (TxHeader tx : candidates.stream().limit(MAX_DOWNLOAD_TRANSACTIONS).toList()) {
            List<RelayEvent> events = jdbc.query("SELECT event_id, peer_sequence, transaction_ordinal, transaction_event_count, payload_version, payload_json FROM relay_event WHERE transaction_id = ? ORDER BY transaction_ordinal",
                    (rs, row) -> new RelayEvent(rs.getString("event_id"), rs.getLong("peer_sequence"),
                            rs.getInt("transaction_ordinal"), rs.getInt("transaction_event_count"),
                            rs.getInt("payload_version"), rs.getString("payload_json")), tx.transactionId());
            if (events.size() != tx.eventCount()) throw new IllegalStateException("Stored relay transaction is incomplete");
            result.add(new TransactionBundle(tx.transactionId(), tx.peerId(), tx.firstSequence(), tx.eventCount(),
                    tx.hlcPhysical(), tx.hlcLogical(), events));
            next.merge(tx.peerId(), tx.firstSequence() + tx.eventCount() - 1L, Math::max);
        }
        return new DownloadResponse(result, next, hasMore);
    }

    private void validateBundle(String authenticatedPeerId, TransactionBundle tx) {
        if (tx == null) badRequest("transaction bundle must not be null");
        requireUuid(tx.transactionId(), "transactionId");
        if (!authenticatedPeerId.equals(tx.peerId())) conflict("authenticated peer may upload only its own transactions");
        if (tx.firstSequence() < 1 || tx.eventCount() < 1 || tx.eventCount() > 500)
            badRequest("transaction sequence and event count are invalid");
        if (tx.hlcPhysical() < 0 || tx.hlcLogical() < 0) badRequest("transaction HLC is invalid");
        if (tx.events() == null || tx.events().size() != tx.eventCount())
            badRequest("transaction bundle is incomplete");
        JsonNode transactionContext = null;
        Integer transactionPayloadVersion = null;
        for (int ordinal = 0; ordinal < tx.eventCount(); ordinal++) {
            RelayEvent event = tx.events().get(ordinal);
            if (event == null) badRequest("event must not be null");
            requireUuid(event.eventId(), "eventId");
            if (event.peerSequence() != tx.firstSequence() + ordinal || event.transactionOrdinal() != ordinal
                    || event.transactionEventCount() != tx.eventCount())
                badRequest("event sequence, ordinal, or transaction count is inconsistent");
            if (event.payloadVersion() != 1 && event.payloadVersion() != 2) badRequest("unsupported payloadVersion");
            if (transactionPayloadVersion != null && transactionPayloadVersion != event.payloadVersion())
                badRequest("a transaction cannot mix event payload versions");
            transactionPayloadVersion = event.payloadVersion();
            if (event.payloadJson() == null || event.payloadJson().length() > MAX_EVENT_PAYLOAD_CHARS)
                badRequest("event payload is missing or exceeds 256 KB");
            JsonNode payload = validatePayload(authenticatedPeerId, tx, event);
            if (event.payloadVersion() == 2) {
                JsonNode context = payload.get("causalContext");
                if (transactionContext != null && !transactionContext.equals(context))
                    badRequest("all version-2 events in a transaction must share one causal context");
                transactionContext = context;
            }
        }
    }

    private JsonNode validatePayload(String peerId, TransactionBundle tx, RelayEvent event) {
        try {
            JsonNode body = mapper.readTree(event.payloadJson());
            if (body == null || !body.isObject()) badRequest("event payload must be a JSON object");
            requireText(body, "eventId", event.eventId());
            requireText(body, "peerId", peerId);
            requireText(body, "transactionId", tx.transactionId());
            requireText(body, "table", null);
            requireText(body, "schemaVersion", null);
            requireText(body, "origin", null);
            if (body.path("peerSequence").asLong(-1) != event.peerSequence()
                    || body.path("transactionOrdinal").asInt(-1) != event.transactionOrdinal()
                    || body.path("transactionEventCount").asInt(-1) != tx.eventCount()
                    || body.path("transactionHlcPhysical").asLong(-1) != tx.hlcPhysical()
                    || body.path("transactionHlcLogical").asInt(-1) != tx.hlcLogical())
                badRequest("event payload metadata does not match its transaction envelope");
            if (event.payloadVersion() == 2) validateCausalContext(body.get("causalContext"), peerId, tx);
            String operation = body.path("operation").asText("");
            JsonNode before = body.get("before");
            JsonNode after = body.get("after");
            boolean validShape = switch (operation) {
                case "INSERT" -> (before == null || before.isNull()) && after != null && after.isObject();
                case "UPDATE" -> before != null && before.isObject() && after != null && after.isObject();
                case "DELETE" -> before != null && before.isObject() && (after == null || after.isNull());
                default -> false;
            };
            if (!validShape) badRequest("only well-formed INSERT, UPDATE, and DELETE row events are supported");
            JsonNode key = body.path("primaryKey");
            if (!key.path("columns").isArray() || key.path("columns").size() != 1
                    || !key.path("values").isArray() || key.path("values").size() != 1)
                badRequest("only single-column primary keys are supported");
            return body;
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "event payload is invalid JSON");
        }
    }

    private void validateCausalContext(JsonNode context, String peerId, TransactionBundle tx) {
        if (context == null || !context.isObject()) badRequest("version-2 event requires a causalContext object");
        JsonNode ownSequence = context.get(peerId);
        if (ownSequence == null || !ownSequence.isIntegralNumber() || !ownSequence.canConvertToLong()
                || ownSequence.asLong() != tx.firstSequence() - 1)
            badRequest("causalContext must include the sender's immediately preceding committed sequence");
        var fields = context.fields();
        while (fields.hasNext()) {
            var entry = fields.next();
            try { UUID.fromString(entry.getKey()); }
            catch (IllegalArgumentException e) { badRequest("causalContext contains an invalid peer ID"); }
            JsonNode sequence = entry.getValue();
            if (!sequence.isIntegralNumber() || !sequence.canConvertToLong() || sequence.asLong() < 0)
                badRequest("causalContext sequences must be non-negative integers");
        }
    }

    private void requireText(JsonNode body, String field, String expected) {
        JsonNode value = body.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank()
                || (expected != null && !expected.equals(value.asText())))
            badRequest("event payload has invalid " + field);
    }

    private ExistingTransaction findByTransactionId(String transactionId) {
        List<ExistingTransaction> rows = jdbc.query("SELECT peer_id, payload_hash FROM relay_txn WHERE transaction_id = ?",
                (rs, row) -> new ExistingTransaction(rs.getString(1), rs.getString(2)), transactionId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private ExistingTransaction findByFirstSequence(String peerId, long firstSequence) {
        List<ExistingTransaction> rows = jdbc.query("SELECT peer_id, payload_hash FROM relay_txn WHERE peer_id = ? AND first_sequence = ?",
                (rs, row) -> new ExistingTransaction(rs.getString(1), rs.getString(2)), peerId, firstSequence);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private String hashBundle(TransactionBundle bundle) {
        try { return RelayPeerAuthService.sha256(mapper.writeValueAsString(bundle)); }
        catch (Exception e) { throw new IllegalArgumentException("Could not fingerprint transaction bundle", e); }
    }

    private void requireUuid(String value, String name) {
        try {
            if (value == null || !UUID.fromString(value).toString().equalsIgnoreCase(value)) throw new IllegalArgumentException();
        } catch (IllegalArgumentException e) { badRequest(name + " must be a UUID"); }
    }

    private static void badRequest(String message) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST, message); }
    private static void conflict(String message) { throw new ResponseStatusException(HttpStatus.CONFLICT, message); }

    private record ExistingTransaction(String peerId, String payloadHash) {}
    private record TxHeader(String transactionId, String peerId, long firstSequence, int eventCount,
                            long hlcPhysical, int hlcLogical) {}
}
