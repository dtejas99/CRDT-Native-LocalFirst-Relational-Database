package com.anvil.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Stores caller-local work, persistent peer clock/sequence state, and the corresponding versioned outbox rows.
 */
@Service
public class OutboxTransactionService {
    @FunctionalInterface
    public interface LocalWork { void run(); }
    @FunctionalInterface
    public interface GeneratedWork<T> { GeneratedBatch<T> run(); }
    public record GeneratedBatch<T>(T result, List<OutboxEventDraft> events) {}
    public record GeneratedReceipt<T>(T result, TransactionReceipt receipt) {}

    private final JdbcTemplate jdbc;
    private final PeerMetadataRepository metadata;
    private final TransactionTemplate transactions;
    private final ObjectMapper mapper;
    private final Clock clock;

    @Autowired
    public OutboxTransactionService(JdbcTemplate jdbc, PeerMetadataRepository metadata,
                                    PlatformTransactionManager transactionManager, ObjectMapper mapper) {
        this(jdbc, metadata, transactionManager, mapper, Clock.systemUTC());
    }

    OutboxTransactionService(JdbcTemplate jdbc, PeerMetadataRepository metadata,
                             PlatformTransactionManager transactionManager, ObjectMapper mapper, Clock clock) {
        this.jdbc = jdbc;
        this.metadata = metadata;
        this.transactions = new TransactionTemplate(transactionManager);
        this.mapper = mapper;
        this.clock = clock;
    }

    public TransactionReceipt record(String requestId, List<OutboxEventDraft> events, LocalWork localWork) {
        validate(requestId, events, localWork);
        metadata.ensureInitialized();
        String requestHash = requestHash(events);
        return transactions.execute(status -> {
            TransactionReceipt prior = metadata.findByRequestId(requestId, requestHash);
            if (prior != null) return prior;

            PersistentPeerState previous = metadata.lockForUpdate();
            // A concurrent retry may have committed while this transaction waited for the peer row.
            prior = metadata.findByRequestId(requestId, requestHash);
            if (prior != null) return prior;
            CausalContext causalContext = CausalContext.forTransaction(previous.peerId(),
                    previous.nextSequence() - 1, metadata.readAppliedWatermarks(previous.peerId()));
            int eventCount = events.size();
            long firstSequence = previous.nextSequence();
            long nextSequence = Math.addExact(firstSequence, eventCount);
            long now = clock.millis();
            long hlcPhysical = now > previous.hlcPhysical() ? now : previous.hlcPhysical();
            int hlcLogical = now > previous.hlcPhysical() ? 0 : Math.addExact(previous.hlcLogical(), 1);
            PersistentPeerState next = new PersistentPeerState(previous.peerId(), nextSequence,
                    hlcPhysical, hlcLogical, previous.schemaEpoch());
            metadata.update(next);

            String transactionId = UUID.randomUUID().toString();
            jdbc.update("INSERT INTO __anvil_transactions (transaction_id, request_id, request_hash, peer_id, "
                            + "first_sequence, event_count, hlc_physical, hlc_logical, causal_context_json) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    transactionId, requestId, requestHash, previous.peerId(), firstSequence,
                    eventCount, hlcPhysical, hlcLogical, serializeCausalContext(causalContext));

            localWork.run();
            for (int ordinal = 0; ordinal < events.size(); ordinal++) {
                OutboxEventDraft event = events.get(ordinal);
                jdbc.update("INSERT INTO __anvil_outbox (event_id, transaction_id, peer_id, peer_sequence, "
                                + "transaction_ordinal, transaction_event_count, payload_version, payload_json) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                        event.eventId(), transactionId, previous.peerId(), firstSequence + ordinal,
                        ordinal, eventCount, event.payloadVersion(), event.payloadJson());
            }
            return new TransactionReceipt(transactionId, previous.peerId(), firstSequence, eventCount,
                    hlcPhysical, hlcLogical, false, requestHash);
        });
    }

    /** Runs row mutation work and persists its generated row events in this same Spring JDBC transaction. */
    public <T> GeneratedReceipt<T> recordGenerated(String requestId, String requestHash, GeneratedWork<T> work) {
        if (requestId == null || requestId.isBlank() || requestId.length() > 128)
            throw new IllegalArgumentException("requestId must contain 1 to 128 characters");
        if (requestHash == null || !requestHash.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("requestHash must be a SHA-256 hex digest");
        if (work == null) throw new IllegalArgumentException("work is required");
        metadata.ensureInitialized();
        return transactions.execute(status -> {
            TransactionReceipt prior = metadata.findByRequestId(requestId, requestHash);
            if (prior != null) return new GeneratedReceipt<T>(null, prior);
            PersistentPeerState previous = metadata.lockForUpdate();
            prior = metadata.findByRequestId(requestId, requestHash);
            if (prior != null) return new GeneratedReceipt<T>(null, prior);

            // Capture applied knowledge before the row mutation and sequence allocation. Staging cursors
            // are intentionally excluded: only a future successful apply advances causal knowledge.
            CausalContext causalContext = CausalContext.forTransaction(previous.peerId(),
                    previous.nextSequence() - 1, metadata.readAppliedWatermarks(previous.peerId()));

            GeneratedBatch<T> batch = work.run();
            if (batch == null || batch.events() == null) throw new IllegalArgumentException("write callback returned no event batch");
            if (batch.events().isEmpty()) return new GeneratedReceipt<>(batch.result(), null);
            validate(requestId, batch.events(), () -> {});

            int eventCount = batch.events().size();
            long firstSequence = previous.nextSequence();
            long nextSequence = Math.addExact(firstSequence, eventCount);
            long now = clock.millis();
            long hlcPhysical = now > previous.hlcPhysical() ? now : previous.hlcPhysical();
            int hlcLogical = now > previous.hlcPhysical() ? 0 : Math.addExact(previous.hlcLogical(), 1);
            metadata.update(new PersistentPeerState(previous.peerId(), nextSequence, hlcPhysical, hlcLogical,
                    previous.schemaEpoch()));
            String transactionId = UUID.randomUUID().toString();
            jdbc.update("INSERT INTO __anvil_transactions (transaction_id, request_id, request_hash, peer_id, first_sequence, event_count, hlc_physical, hlc_logical, causal_context_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    transactionId, requestId, requestHash, previous.peerId(), firstSequence, eventCount,
                    hlcPhysical, hlcLogical, serializeCausalContext(causalContext));
            for (int i = 0; i < eventCount; i++) {
                OutboxEventDraft event = batch.events().get(i);
                try {
                    com.fasterxml.jackson.databind.node.ObjectNode body = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(event.payloadJson());
                    body.put("eventId", event.eventId());
                    body.put("peerId", previous.peerId());
                    body.put("peerSequence", firstSequence + i);
                    body.put("transactionId", transactionId);
                    body.put("transactionOrdinal", i);
                    body.put("transactionEventCount", eventCount);
                    body.put("transactionHlcPhysical", hlcPhysical);
                    body.put("transactionHlcLogical", hlcLogical);
                    body.put("schemaEpoch", previous.schemaEpoch());
                    body.set("causalContext", mapper.valueToTree(causalContext.frontier()));
                    jdbc.update("INSERT INTO __anvil_outbox (event_id, transaction_id, peer_id, peer_sequence, transaction_ordinal, transaction_event_count, payload_version, payload_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                            event.eventId(), transactionId, previous.peerId(), firstSequence + i, i, eventCount,
                            2, mapper.writeValueAsString(body));
                } catch (Exception e) {
                    throw new IllegalArgumentException("Could not persist generated outbox event", e);
                }
            }
            return new GeneratedReceipt<>(batch.result(), new TransactionReceipt(transactionId, previous.peerId(),
                    firstSequence, eventCount, hlcPhysical, hlcLogical, false, requestHash));
        });
    }

    public static String sha256(String input) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.getBytes(java.nio.charset.StandardCharsets.UTF_8))); }
        catch (Exception e) { throw new IllegalStateException("SHA-256 is unavailable", e); }
    }

    private String serializeCausalContext(CausalContext context) {
        try { return mapper.writeValueAsString(context.frontier()); }
        catch (Exception e) { throw new IllegalArgumentException("Could not serialize causal context", e); }
    }

    private void validate(String requestId, List<OutboxEventDraft> events, LocalWork localWork) {
        if (requestId == null || requestId.isBlank() || requestId.length() > 128) {
            throw new IllegalArgumentException("requestId must contain 1 to 128 characters");
        }
        if (events == null || events.isEmpty()) throw new IllegalArgumentException("at least one event is required");
        if (localWork == null) throw new IllegalArgumentException("localWork is required");
        Set<String> eventIds = new HashSet<>();
        for (OutboxEventDraft event : events) {
            if (event == null || event.eventId() == null || event.payloadJson() == null || event.payloadVersion() < 1) {
                throw new IllegalArgumentException("each outbox event requires an ID, positive payload version, and JSON payload");
            }
            try {
                UUID.fromString(event.eventId());
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("eventId must be a UUID", e);
            }
            if (!eventIds.add(event.eventId())) throw new IllegalArgumentException("event IDs must be unique within a transaction");
            try {
                JsonNode body = mapper.readTree(event.payloadJson());
                if (body == null || !body.isObject()) throw new IllegalArgumentException("event payload must be a JSON object");
            } catch (Exception e) {
                if (e instanceof IllegalArgumentException iae) throw iae;
                throw new IllegalArgumentException("event payload must be valid JSON", e);
            }
        }
    }

    private String requestHash(List<OutboxEventDraft> events) {
        try {
            byte[] canonical = mapper.writeValueAsBytes(events);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical));
        } catch (Exception e) {
            throw new IllegalArgumentException("Could not fingerprint the event request", e);
        }
    }
}
