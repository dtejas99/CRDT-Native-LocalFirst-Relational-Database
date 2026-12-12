package com.anvil.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

class OutboxTransactionServiceTest {
    private JdbcTemplate jdbc;
    private PeerMetadataRepository metadata;
    private OutboxTransactionService outbox;

    @BeforeEach
    void setUp() {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:outbox_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(source);
        metadata = new PeerMetadataRepository(jdbc);
        outbox = new OutboxTransactionService(jdbc, metadata, new DataSourceTransactionManager(source), new ObjectMapper());
        metadata.ensureInitialized();
        jdbc.execute("CREATE TABLE business_rows (id INT PRIMARY KEY, value_text VARCHAR(100) NOT NULL) ENGINE=InnoDB");
    }

    @Test
    void commitsSequenceClockBusinessWorkAndVersionedEventsTogether() {
        OutboxEventDraft event = event("{\"operation\":\"INSERT\",\"id\":1}");
        TransactionReceipt receipt = outbox.record(UUID.randomUUID().toString(), List.of(event),
                () -> jdbc.update("INSERT INTO business_rows (id, value_text) VALUES (1, 'kept')"));

        assertFalse(receipt.alreadyCommitted());
        assertEquals(1, receipt.firstSequence());
        assertEquals(1, receipt.lastSequence());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM business_rows", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_outbox WHERE payload_version = 1", Integer.class));
        assertEquals(receipt.transactionId(), jdbc.queryForObject("SELECT transaction_id FROM __anvil_outbox", String.class));
        assertEquals(2, metadata.read().nextSequence());
        assertEquals(receipt.hlcPhysical(), metadata.read().hlcPhysical());
    }

    @Test
    void rollbackDoesNotCommitBusinessDataOutboxSequenceOrHlc() {
        assertThrows(IllegalStateException.class, () -> outbox.record(UUID.randomUUID().toString(),
                List.of(event("{\"operation\":\"INSERT\",\"id\":2}")), () -> {
                    jdbc.update("INSERT INTO business_rows (id, value_text) VALUES (2, 'rolled back')");
                    throw new IllegalStateException("forced rollback");
                }));

        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM business_rows", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_outbox", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_transactions", Integer.class));
        assertEquals(1, metadata.read().nextSequence());
        assertEquals(0, metadata.read().hlcPhysical());
        assertEquals(0, metadata.read().hlcLogical());
    }

    @Test
    void duplicateEventIdRollsBackTheWholeSecondTransaction() {
        String id = UUID.randomUUID().toString();
        outbox.record(UUID.randomUUID().toString(), List.of(new OutboxEventDraft(id, 1, "{\"n\":1}")), () ->
                jdbc.update("INSERT INTO business_rows (id, value_text) VALUES (1, 'first')"));

        assertThrows(DuplicateKeyException.class, () -> outbox.record(UUID.randomUUID().toString(),
                List.of(new OutboxEventDraft(id, 1, "{\"n\":2}")), () ->
                        jdbc.update("INSERT INTO business_rows (id, value_text) VALUES (2, 'second')")));

        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM business_rows", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_outbox", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_transactions", Integer.class));
        assertEquals(2, metadata.read().nextSequence());
    }

    @Test
    void sequencesAreContiguousAcrossBatchesAndPeerIdentitySurvivesRepositoryRestart() {
        String peerId = metadata.read().peerId();
        TransactionReceipt first = outbox.record(UUID.randomUUID().toString(),
                List.of(event("{\"n\":1}"), event("{\"n\":2}")), () -> {});
        TransactionReceipt second = outbox.record(UUID.randomUUID().toString(), List.of(event("{\"n\":3}")), () -> {});

        assertEquals(1, first.firstSequence());
        assertEquals(2, first.lastSequence());
        assertEquals(3, second.firstSequence());
        assertEquals(3, second.lastSequence());
        assertEquals(List.of(1L, 2L, 3L), jdbc.queryForList("SELECT peer_sequence FROM __anvil_outbox ORDER BY peer_sequence", Long.class));
        assertEquals(peerId, new PeerMetadataRepository(jdbc).read().peerId());
        assertTrue(second.hlcPhysical() > 0 || second.hlcLogical() > first.hlcLogical());
    }

    @Test
    void requestRetryIsIdempotentAndDoesNotRunBusinessWorkTwice() {
        String requestId = UUID.randomUUID().toString();
        List<OutboxEventDraft> events = List.of(event("{\"n\":4}"));
        TransactionReceipt initial = outbox.record(requestId, events,
                () -> jdbc.update("INSERT INTO business_rows (id, value_text) VALUES (4, 'once')"));
        TransactionReceipt retry = outbox.record(requestId, events,
                () -> jdbc.update("INSERT INTO business_rows (id, value_text) VALUES (5, 'twice')"));

        assertTrue(retry.alreadyCommitted());
        assertEquals(initial.transactionId(), retry.transactionId());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM business_rows", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_outbox", Integer.class));
    }

    @Test
    void concurrentTransactionsReceiveNonOverlappingContiguousSequences() throws Exception {
        var executor = Executors.newFixedThreadPool(4);
        try {
            var futures = java.util.stream.IntStream.range(0, 12)
                    .mapToObj(i -> executor.submit(() -> outbox.record(UUID.randomUUID().toString(),
                            List.of(event("{\"n\":" + i + "}")), () -> {})))
                    .toList();
            for (var future : futures) future.get(10, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
        assertEquals(java.util.stream.LongStream.rangeClosed(1, 12).boxed().toList(),
                jdbc.queryForList("SELECT peer_sequence FROM __anvil_outbox ORDER BY peer_sequence", Long.class));
        assertEquals(13, metadata.read().nextSequence());
    }

    private static OutboxEventDraft event(String json) {
        return new OutboxEventDraft(UUID.randomUUID().toString(), 1, json);
    }
}
