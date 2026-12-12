package com.anvil.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.web.client.RestClient;

class LocalSyncServiceTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void uploadRetryWithDuplicateAcknowledgementPersistsOnlySuccessfulAck() throws Exception {
        Harness h = new Harness(memoryUrl());
        h.createLocalEvent();
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<RelayWireDtos.Transaction> firstSent = new AtomicReference<>();
        try (FakeRelay server = new FakeRelay(exchange -> {
            assertEquals("POST", exchange.getRequestMethod());
            assertEquals("Bearer peer-secret", exchange.getRequestHeaders().getFirst("Authorization"));
            RelayWireDtos.UploadRequest request = mapper.readValue(exchange.getRequestBody(), RelayWireDtos.UploadRequest.class);
            assertEquals("/sync/v1/upload", exchange.getRequestURI().getPath());
            assertEquals(1, request.transactions().size());
            firstSent.compareAndSet(null, request.transactions().get(0));
            assertEquals(firstSent.get(), request.transactions().get(0));
            if (calls.getAndIncrement() == 0) return new Reply(503, "temporary outage");
            return json(200, new RelayWireDtos.UploadResponse(request.transactions().get(0).peerId(), 0, 1, 1));
        })) {
            LocalSyncService service = h.service(server.url(), "peer-secret");
            LocalSyncService.SyncOperationException firstFailure = assertThrows(LocalSyncService.SyncOperationException.class, service::push);
            assertTrue(firstFailure.getMessage().contains("HTTP 503"));
            assertEquals(0, h.repository.uploadedThroughSequence());
            assertEquals("ERROR", h.repository.status(true).get("lastPushStatus"));

            Map<String, Object> retry = service.push();
            assertEquals("OK", retry.get("status"));
            assertEquals(1L, retry.get("uploadedThroughSequence"));
            assertEquals(1, retry.get("duplicateTransactions"));
            assertEquals(1, h.repository.uploadedThroughSequence());
            assertEquals(1, h.jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_outbox", Integer.class));
            assertEquals(2, calls.get());
        }
    }

    @Test
    void rejectsLocalOutboxSequenceGapBeforeUploading() {
        Harness h = new Harness(memoryUrl());
        h.createLocalEvent();
        h.createLocalEvent();
        String firstTx = h.jdbc.queryForObject("SELECT transaction_id FROM __anvil_transactions ORDER BY first_sequence LIMIT 1", String.class);
        h.jdbc.update("DELETE FROM __anvil_outbox WHERE transaction_id = ?", firstTx);
        h.jdbc.update("DELETE FROM __anvil_transactions WHERE transaction_id = ?", firstTx);

        LocalSyncRepository.LocalSyncException error = assertThrows(LocalSyncRepository.LocalSyncException.class,
                h.repository::pendingTransactions);
        assertTrue(error.getMessage().contains("sequence is incomplete"));
        assertEquals(0, h.repository.uploadedThroughSequence());
    }

    @Test
    void relayConnectionFailureLeavesOutboxAndAcknowledgementUntouched() throws Exception {
        Harness h = new Harness(memoryUrl());
        h.createLocalEvent();
        FakeRelay stopped = new FakeRelay(exchange -> json(200, Map.of()));
        String url = stopped.url();
        stopped.close();

        LocalSyncService.SyncOperationException error = assertThrows(LocalSyncService.SyncOperationException.class,
                () -> h.service(url, "peer-secret").push());
        assertTrue(error.getMessage().contains("Relay is unavailable"));
        assertEquals(0, h.repository.uploadedThroughSequence());
        assertEquals(1, h.jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_outbox", Integer.class));
        assertEquals("ERROR", h.repository.status(true).get("lastPushStatus"));
    }

    @Test
    void downloadsStageWholeTransactionsIdempotentlyWithoutApplyingBusinessRows() throws Exception {
        Harness h = new Harness(memoryUrl());
        String origin = UUID.randomUUID().toString();
        RelayWireDtos.Transaction tx = remoteTransaction(origin, 1);
        AtomicInteger calls = new AtomicInteger();
        try (FakeRelay server = new FakeRelay(exchange -> {
            assertEquals("POST", exchange.getRequestMethod());
            assertEquals("/sync/v1/download", exchange.getRequestURI().getPath());
            assertEquals("Bearer peer-secret", exchange.getRequestHeaders().getFirst("Authorization"));
            RelayWireDtos.DownloadRequest request = mapper.readValue(exchange.getRequestBody(), RelayWireDtos.DownloadRequest.class);
            if (calls.getAndIncrement() == 0) assertFalse(request.afterSequences().containsKey(origin));
            else assertEquals(1L, request.afterSequences().get(origin));
            return json(200, new RelayWireDtos.DownloadResponse(List.of(tx), Map.of(origin, 1L), false));
        })) {
            LocalSyncService service = h.service(server.url(), "peer-secret");
            Map<String, Object> first;
            try { first = service.pull(); }
            catch (RuntimeException e) { throw new AssertionError("Fake relay failure: " + server.failure(), e); }
            assertEquals(1, first.get("stagedTransactions"));
            assertEquals(0, first.get("appliedTransactions"));
            assertEquals(1, h.jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_inbox_transactions", Integer.class));
            assertEquals(1, h.jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_inbox_events", Integer.class));
            assertEquals(tx.events().get(0).payloadJson(), h.jdbc.queryForObject(
                    "SELECT payload_json FROM __anvil_inbox_events WHERE event_id = ?", String.class,
                    tx.events().get(0).eventId()));
            assertEquals(0, h.jdbc.queryForObject("SELECT COUNT(*) FROM user_rows", Integer.class));
            assertEquals(1L, h.repository.downloadWatermarks().get(origin));

            Map<String, Object> retry = service.pull();
            assertEquals(0, retry.get("stagedTransactions"));
            assertEquals(1, h.jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_inbox_transactions", Integer.class));
            assertEquals(1, h.jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_inbox_events", Integer.class));
            assertEquals(2, calls.get());
        }
    }

    @Test
    void downloadSequenceGapRollsBackInboxAndWatermark() throws Exception {
        Harness h = new Harness(memoryUrl());
        String origin = UUID.randomUUID().toString();
        RelayWireDtos.Transaction valid = remoteTransaction(origin, 1);
        RelayWireDtos.Transaction gap = remoteTransaction(origin, 3);
        try (FakeRelay server = new FakeRelay(exchange -> json(200,
                new RelayWireDtos.DownloadResponse(List.of(valid, gap), Map.of(origin, 3L), false)))) {
            LocalSyncService service = h.service(server.url(), "peer-secret");
            LocalSyncService.SyncOperationException error = assertThrows(LocalSyncService.SyncOperationException.class, service::pull);
            assertTrue(error.getMessage().contains("sequence gap"));
            assertEquals(0, h.jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_inbox_transactions", Integer.class));
            assertFalse(h.repository.downloadWatermarks().containsKey(origin));
            assertEquals("ERROR", h.repository.status(true).get("lastPullStatus"));
        }
    }

    @Test
    void independentlyRejectsMalformedVersionOnePayloadBeforeStaging() throws Exception {
        Harness h = new Harness(memoryUrl());
        String origin = UUID.randomUUID().toString();
        RelayWireDtos.Transaction valid = remoteTransaction(origin, 1);
        ObjectNode malformedPayload = (ObjectNode) mapper.readTree(valid.events().get(0).payloadJson());
        malformedPayload.put("operation", "UPDATE"); // UPDATE requires both row images.
        RelayWireDtos.Event old = valid.events().get(0);
        RelayWireDtos.Event malformed = new RelayWireDtos.Event(old.eventId(), old.peerSequence(), old.transactionOrdinal(),
                old.transactionEventCount(), 1, mapper.writeValueAsString(malformedPayload));
        RelayWireDtos.Transaction tx = new RelayWireDtos.Transaction(valid.transactionId(), valid.peerId(),
                valid.firstSequence(), valid.eventCount(), valid.hlcPhysical(), valid.hlcLogical(), List.of(malformed));

        try (FakeRelay server = new FakeRelay(exchange -> json(200,
                new RelayWireDtos.DownloadResponse(List.of(tx), Map.of(origin, 1L), false)))) {
            LocalSyncService.SyncOperationException error = assertThrows(LocalSyncService.SyncOperationException.class,
                    () -> h.service(server.url(), "peer-secret").pull());
            assertTrue(error.getMessage().contains("Version-1 downloaded event payload"));
            assertEquals(0, h.jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_inbox_transactions", Integer.class));
            assertEquals(0, h.jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_inbox_events", Integer.class));
            assertFalse(h.repository.downloadWatermarks().containsKey(origin));
        }
    }

    @Test
    void peerAcknowledgementsInboxAndWatermarksSurviveAgentRestart(@TempDir Path dir) throws Exception {
        String url = "jdbc:h2:file:" + dir.resolve("agent-sync").toAbsolutePath().toString().replace('\\', '/')
                + ";MODE=MySQL;DB_CLOSE_ON_EXIT=FALSE";
        Harness first = new Harness(url);
        first.createLocalEvent();
        String origin = UUID.randomUUID().toString();
        RelayWireDtos.Transaction remote = remoteTransaction(origin, 1);
        try (FakeRelay server = new FakeRelay(exchange -> {
            if (exchange.getRequestURI().getPath().equals("/sync/v1/upload")) {
                RelayWireDtos.UploadRequest request = mapper.readValue(exchange.getRequestBody(), RelayWireDtos.UploadRequest.class);
                return json(200, new RelayWireDtos.UploadResponse(request.transactions().get(0).peerId(), 1, 0, 1));
            }
            return json(200, new RelayWireDtos.DownloadResponse(List.of(remote), Map.of(origin, 1L), false));
        })) {
            first.service(server.url(), "peer-secret").push();
            first.service(server.url(), "peer-secret").pull();

            Harness restarted = new Harness(url);
            assertEquals(1, restarted.repository.uploadedThroughSequence());
            assertEquals(1L, restarted.repository.downloadWatermarks().get(origin));
            assertEquals(1, restarted.jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_inbox_transactions", Integer.class));
            assertEquals("OK", restarted.repository.status(true).get("lastPushStatus"));
            assertEquals("OK", restarted.repository.status(true).get("lastPullStatus"));
        }
    }

    private RelayWireDtos.Transaction remoteTransaction(String peerId, long sequence) throws Exception {
        String txId = UUID.randomUUID().toString();
        String eventId = UUID.randomUUID().toString();
        ObjectNode payload = mapper.createObjectNode();
        payload.put("eventId", eventId);
        payload.put("peerId", peerId);
        payload.put("peerSequence", sequence);
        payload.put("transactionId", txId);
        payload.put("transactionOrdinal", 0);
        payload.put("transactionEventCount", 1);
        payload.put("transactionHlcPhysical", 100);
        payload.put("transactionHlcLogical", 0);
        payload.put("operation", "INSERT");
        payload.put("table", "user_rows");
        payload.put("schemaVersion", "schema-v1");
        payload.put("origin", "LOCAL_AGENT_SQL");
        payload.putNull("before");
        payload.putObject("after").put("id", 42);
        ObjectNode key = payload.putObject("primaryKey");
        key.putArray("columns").add("id");
        key.putArray("values").add(42);
        return new RelayWireDtos.Transaction(txId, peerId, sequence, 1, 100, 0,
                List.of(new RelayWireDtos.Event(eventId, sequence, 0, 1, 1, mapper.writeValueAsString(payload))));
    }

    private static String memoryUrl() { return "jdbc:h2:mem:sync_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1"; }

    private static Reply json(int status, Object value) throws IOException {
        return new Reply(status, new ObjectMapper().writeValueAsString(value));
    }

    private record Reply(int status, String body) {}

    @FunctionalInterface private interface RequestHandler { Reply handle(com.sun.net.httpserver.HttpExchange exchange) throws Exception; }

    private static final class FakeRelay implements AutoCloseable {
        private final HttpServer server;
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private FakeRelay(RequestHandler handler) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/sync/v1", exchange -> {
                try {
                    Reply reply = handler.handle(exchange);
                    byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(reply.status(), bytes.length);
                    exchange.getResponseBody().write(bytes);
                } catch (Throwable e) {
                    failure.set(e);
                    byte[] bytes = ("test relay error: " + e.getMessage()).getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(500, bytes.length);
                    exchange.getResponseBody().write(bytes);
                } finally { exchange.close(); }
            });
            server.start();
        }
        private String url() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
        private Throwable failure() { return failure.get(); }
        @Override public void close() { server.stop(0); }
    }

    private static final class Harness {
        private final JdbcDataSource source = new JdbcDataSource();
        private final JdbcTemplate jdbc;
        private final PeerMetadataRepository peerMetadata;
        private final LocalSyncRepository repository;
        private final OutboxTransactionService outbox;
        private Harness(String url) {
            source.setURL(url);
            source.setUser("sa");
            source.setPassword("");
            jdbc = new JdbcTemplate(source);
            peerMetadata = new PeerMetadataRepository(jdbc);
            var transactionManager = new DataSourceTransactionManager(source);
            outbox = new OutboxTransactionService(jdbc, peerMetadata, transactionManager, new ObjectMapper());
            repository = new LocalSyncRepository(jdbc, peerMetadata, new ObjectMapper(), transactionManager);
            peerMetadata.ensureInitialized();
            jdbc.execute("CREATE TABLE IF NOT EXISTS user_rows (id INT PRIMARY KEY) ENGINE=InnoDB");
            repository.status(false);
        }
        private LocalSyncService service(String url, String token) {
            return new LocalSyncService(repository, peerMetadata,
                    new RelayHttpClient(RestClient.builder(), url, token));
        }
        private void createLocalEvent() {
            outbox.record(UUID.randomUUID().toString(), List.of(
                    new OutboxEventDraft(UUID.randomUUID().toString(), 1, "{\"operation\":\"INSERT\"}")), () -> {});
        }
    }
}
