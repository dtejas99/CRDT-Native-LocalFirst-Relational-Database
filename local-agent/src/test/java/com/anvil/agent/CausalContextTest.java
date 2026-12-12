package com.anvil.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

class CausalContextTest {
    @Test
    void generatedEventsIncludeUnsentLocalHistoryAndAppliedButNeverStagedRemoteHistory() throws Exception {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:causal_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        JdbcTemplate jdbc = new JdbcTemplate(source);
        PeerMetadataRepository peer = new PeerMetadataRepository(jdbc);
        var txManager = new DataSourceTransactionManager(source);
        ObjectMapper mapper = new ObjectMapper();
        OutboxTransactionService outbox = new OutboxTransactionService(jdbc, peer, txManager, mapper);
        LocalSyncRepository sync = new LocalSyncRepository(jdbc, peer, mapper, txManager);
        peer.ensureInitialized();
        sync.status(false);

        String local = peer.read().peerId();
        String appliedPeer = UUID.randomUUID().toString();
        String stagedOnlyPeer = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO __anvil_apply_watermark (origin_peer_id, last_sequence) VALUES (?, ?)", appliedPeer, 7);
        jdbc.update("INSERT INTO __anvil_sync_watermark (origin_peer_id, last_sequence) VALUES (?, ?)", stagedOnlyPeer, 900);

        // This committed transaction remains unsent: uploaded_through_sequence is still zero.
        generated(outbox, mapper, "request-1");
        assertEquals(0L, sync.uploadedThroughSequence());
        generated(outbox, mapper, "request-2");

        String payload = jdbc.queryForObject("SELECT payload_json FROM __anvil_outbox ORDER BY peer_sequence DESC LIMIT 1", String.class);
        JsonNode body = mapper.readTree(payload);
        JsonNode context = body.get("causalContext");
        assertEquals(2, jdbc.queryForObject("SELECT payload_version FROM __anvil_outbox ORDER BY peer_sequence DESC LIMIT 1", Integer.class));
        assertEquals(1L, context.get(local).asLong());
        assertEquals(7L, context.get(appliedPeer).asLong());
        assertFalse(context.has(stagedOnlyPeer));

        String storedContext = jdbc.queryForObject("SELECT causal_context_json FROM __anvil_transactions ORDER BY first_sequence DESC LIMIT 1", String.class);
        assertEquals(context, mapper.readTree(storedContext));
    }

    private static void generated(OutboxTransactionService outbox, ObjectMapper mapper, String requestId) {
        String id = UUID.randomUUID().toString();
        outbox.recordGenerated(requestId, OutboxTransactionService.sha256(requestId),
                () -> new OutboxTransactionService.GeneratedBatch<>(null, List.of(
                        new OutboxEventDraft(id, 1, "{\"operation\":\"INSERT\"}"))));
    }
}
