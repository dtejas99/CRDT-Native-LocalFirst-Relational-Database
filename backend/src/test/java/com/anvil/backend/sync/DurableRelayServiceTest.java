package com.anvil.backend.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.anvil.backend.sync.RelayDtos.DownloadRequest;
import com.anvil.backend.sync.RelayDtos.RelayEvent;
import com.anvil.backend.sync.RelayDtos.TransactionBundle;
import com.anvil.backend.sync.RelayDtos.UploadRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.web.server.ResponseStatusException;

class DurableRelayServiceTest {
    private JdbcDataSource source;
    private JdbcTemplate jdbc;
    private DurableRelayService relay;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        source = memorySource("relay_service");
        jdbc = new JdbcTemplate(source);
        RelaySchemaInitializer.ensure(jdbc);
        relay = service(source, jdbc);
    }

    @Test
    void storesAndDownloadsWholeTransactionsAndTreatsExactUploadRetryAsDuplicate() throws Exception {
        String sender = register();
        String receiver = register();
        TransactionBundle bundle = bundle(sender, 1, 2, 1000, 0);

        var first = relay.upload(sender, new UploadRequest(List.of(bundle)));
        var retry = relay.upload(sender, new UploadRequest(List.of(bundle)));
        var download = relay.download(receiver, new DownloadRequest(Map.of(sender, 1L)));

        assertEquals(1, first.acceptedTransactions());
        assertEquals(0, first.duplicateTransactions());
        assertEquals(0, retry.acceptedTransactions());
        assertEquals(1, retry.duplicateTransactions());
        assertEquals(2, retry.acceptedThroughSequence());
        assertEquals(1, download.transactions().size());
        assertEquals(2, download.transactions().get(0).events().size());
        assertEquals(2L, download.nextSequences().get(sender));
        assertFalse(download.hasMore());
        assertEquals("INSERT", mapper.readTree(download.transactions().get(0).events().get(0).payloadJson())
                .get("operation").asText());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM relay_event", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM relay_txn", Integer.class));
        assertTrue(jdbc.queryForObject("SELECT payload_json FROM relay_event WHERE peer_id = ? ORDER BY peer_sequence FETCH FIRST 1 ROW ONLY",
                String.class, sender).contains("demo-row-1"));
    }

    @Test
    void acceptsVersionTwoCausalPayloadWithoutRewritingItAndKeepsVersionOneHistoryCompatible() throws Exception {
        String sender = register();
        String receiver = register();
        TransactionBundle legacy = bundle(sender, 1, 1, 1000, 0);
        relay.upload(sender, new UploadRequest(List.of(legacy)));

        TransactionBundle versionTwo = versionTwoBundle(sender, 2);
        relay.upload(sender, new UploadRequest(List.of(versionTwo)));
        var downloaded = relay.download(receiver, new DownloadRequest(Map.of(sender, 0L)));

        assertEquals(1, jdbc.queryForObject("SELECT payload_version FROM relay_event WHERE peer_sequence = 1", Integer.class));
        assertEquals(2, jdbc.queryForObject("SELECT payload_version FROM relay_event WHERE peer_sequence = 2", Integer.class));
        assertEquals(legacy.events().get(0).payloadJson(), jdbc.queryForObject(
                "SELECT payload_json FROM relay_event WHERE peer_sequence = 1", String.class));
        assertEquals(versionTwo.events().get(0).payloadJson(), jdbc.queryForObject(
                "SELECT payload_json FROM relay_event WHERE peer_sequence = 2", String.class));
        assertEquals(2, downloaded.transactions().size());
        assertEquals(1, downloaded.transactions().get(0).events().get(0).payloadVersion());
        assertEquals(2, downloaded.transactions().get(1).events().get(0).payloadVersion());
    }

    @Test
    void rejectsTransactionsThatMixPayloadVersions() throws Exception {
        String peer = register();
        TransactionBundle mixed = mixedVersionBundle(peer);

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> relay.upload(peer, new UploadRequest(List.of(mixed))));

        assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM relay_event", Integer.class));
    }

    @Test
    void rejectsSequenceGapsIncompleteBundlesAndConflictingDuplicatePayloads() throws Exception {
        String peer = register();
        TransactionBundle gap = bundle(peer, 2, 1, 1000, 0);
        ResponseStatusException gapError = assertThrows(ResponseStatusException.class,
                () -> relay.upload(peer, new UploadRequest(List.of(gap))));
        assertEquals(HttpStatus.CONFLICT, gapError.getStatusCode());

        TransactionBundle original = bundle(peer, 1, 1, 1000, 0);
        TransactionBundle incomplete = new TransactionBundle(original.transactionId(), peer, 1, 2, 1000, 0,
                original.events());
        ResponseStatusException incompleteError = assertThrows(ResponseStatusException.class,
                () -> relay.upload(peer, new UploadRequest(List.of(incomplete))));
        assertEquals(HttpStatus.BAD_REQUEST, incompleteError.getStatusCode());

        relay.upload(peer, new UploadRequest(List.of(original)));
        RelayEvent old = original.events().get(0);
        ObjectNode changedPayload = (ObjectNode) mapper.readTree(eventJson(old.eventId(), peer, original.transactionId(),
                1, 0, 1, 1000, 0, "different-business-value"));
        RelayEvent changed = new RelayEvent(old.eventId(), old.peerSequence(), old.transactionOrdinal(), old.transactionEventCount(),
                old.payloadVersion(), changedPayload.toString());
        TransactionBundle conflict = new TransactionBundle(original.transactionId(), peer, 1, 1, 1000, 0, List.of(changed));
        ResponseStatusException duplicateError = assertThrows(ResponseStatusException.class,
                () -> relay.upload(peer, new UploadRequest(List.of(conflict))));
        assertEquals(HttpStatus.CONFLICT, duplicateError.getStatusCode());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM relay_event", Integer.class));
    }

    @Test
    void rollsBackEarlierBundlesAndPeerWatermarkWhenLaterBundleHasSequenceGap() {
        String peer = register();
        TransactionBundle first = bundle(peer, 1, 1, 1000, 0);
        TransactionBundle laterGap = bundle(peer, 3, 1, 1001, 0);

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> relay.upload(peer, new UploadRequest(List.of(first, laterGap))));

        assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
        assertEquals(0L, jdbc.queryForObject("SELECT last_sequence FROM relay_peer WHERE peer_id = ?", Long.class, peer));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM relay_txn", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM relay_event", Integer.class));
    }

    @Test
    void durableEventsSurviveFileDatabaseShutdownAndReopen(@TempDir Path directory) throws Exception {
        String url = "jdbc:h2:file:" + directory.resolve("relay-store").toAbsolutePath().toString().replace('\\', '/')
                + ";DB_CLOSE_ON_EXIT=FALSE";
        JdbcDataSource firstSource = new JdbcDataSource();
        firstSource.setURL(url);
        JdbcTemplate firstJdbc = new JdbcTemplate(firstSource);
        RelaySchemaInitializer.ensure(firstJdbc);
        DurableRelayService firstRelay = service(firstSource, firstJdbc);
        RelayPeerAuthService firstAuth = new RelayPeerAuthService(firstJdbc, "admin");
        String sender = UUID.randomUUID().toString();
        String receiver = UUID.randomUUID().toString();
        String senderToken = firstAuth.register("admin", sender);
        firstAuth.register("admin", receiver);
        TransactionBundle bundle = bundle(sender, 1, 2, 4321, 1);
        firstRelay.upload(sender, new UploadRequest(List.of(bundle)));

        try (Connection connection = firstSource.getConnection()) {
            connection.createStatement().execute("SHUTDOWN");
        }

        JdbcDataSource restartedSource = new JdbcDataSource();
        restartedSource.setURL(url);
        JdbcTemplate restartedJdbc = new JdbcTemplate(restartedSource);
        RelaySchemaInitializer.ensure(restartedJdbc);
        RelayPeerAuthService restartedAuth = new RelayPeerAuthService(restartedJdbc, "admin");
        DurableRelayService restartedRelay = service(restartedSource, restartedJdbc);
        assertEquals(sender, restartedAuth.authenticate("Bearer " + senderToken));
        var retry = restartedRelay.upload(sender, new UploadRequest(List.of(bundle)));
        var downloaded = restartedRelay.download(receiver, new DownloadRequest(Map.of()));

        assertEquals(1, retry.duplicateTransactions());
        assertEquals(0, retry.acceptedTransactions());
        assertEquals(1, downloaded.transactions().size());
        assertEquals(2, downloaded.transactions().get(0).events().size());
        assertEquals(2, restartedJdbc.queryForObject("SELECT COUNT(*) FROM relay_event", Integer.class));
    }

    @Test
    void integrityFailureDuringAnEventInsertRollsBackTheWholeTransaction() {
        String peer = register();
        String rejectedId = UUID.randomUUID().toString();
        jdbc.execute("ALTER TABLE relay_event ADD CONSTRAINT ck_test_relay_event_id CHECK (event_id <> '" + rejectedId + "')");
        TransactionBundle tx = bundleWithSecondId(peer, rejectedId);

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> relay.upload(peer, new UploadRequest(List.of(tx))));
        assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
        assertEquals(0L, jdbc.queryForObject("SELECT last_sequence FROM relay_peer WHERE peer_id = ?", Long.class, peer));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM relay_txn", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM relay_event", Integer.class));
    }

    private String register() {
        RelayPeerAuthService auth = new RelayPeerAuthService(jdbc, "admin");
        String peer = UUID.randomUUID().toString();
        return auth.authenticate("Bearer " + auth.register("admin", peer));
    }

    private DurableRelayService service(JdbcDataSource ds, JdbcTemplate template) {
        return new DurableRelayService(template, new DataSourceTransactionManager(ds), mapper);
    }

    private static JdbcDataSource memorySource(String label) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + label + "_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        return ds;
    }

    private TransactionBundle bundle(String peerId, long firstSequence, int count, long physical, int logical) {
        String txId = UUID.randomUUID().toString();
        List<RelayEvent> events = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String eventId = UUID.randomUUID().toString();
            events.add(new RelayEvent(eventId, firstSequence + i, i, count, 1,
                    eventJson(eventId, peerId, txId, firstSequence + i, i, count, physical, logical, "demo-row-" + (i + 1))));
        }
        return new TransactionBundle(txId, peerId, firstSequence, count, physical, logical, events);
    }

    private TransactionBundle bundleWithSecondId(String peerId, String secondId) {
        String txId = UUID.randomUUID().toString();
        String firstEventId = UUID.randomUUID().toString();
        List<RelayEvent> events = List.of(
                new RelayEvent(firstEventId, 1, 0, 2, 1, eventJson(firstEventId, peerId, txId, 1, 0, 2, 1000, 0, "first")),
                new RelayEvent(secondId, 2, 1, 2, 1, eventJson(secondId, peerId, txId, 2, 1, 2, 1000, 0, "second")));
        return new TransactionBundle(txId, peerId, 1, 2, 1000, 0, events);
    }

    private TransactionBundle versionTwoBundle(String peerId, long sequence) throws Exception {
        String txId = UUID.randomUUID().toString();
        String eventId = UUID.randomUUID().toString();
        ObjectNode payload = mapper.readTree(eventJson(eventId, peerId, txId, sequence, 0, 1,
                1001, 0, "version-two" )).deepCopy();
        payload.putObject("causalContext").put(peerId, sequence - 1);
        return new TransactionBundle(txId, peerId, sequence, 1, 1001, 0,
                List.of(new RelayEvent(eventId, sequence, 0, 1, 2, mapper.writeValueAsString(payload))));
    }

    private TransactionBundle mixedVersionBundle(String peerId) throws Exception {
        String txId = UUID.randomUUID().toString();
        String firstId = UUID.randomUUID().toString();
        String secondId = UUID.randomUUID().toString();
        ObjectNode secondPayload = mapper.readTree(eventJson(secondId, peerId, txId, 2, 1, 2,
                1000, 0, "second" )).deepCopy();
        secondPayload.putObject("causalContext").put(peerId, 0);
        return new TransactionBundle(txId, peerId, 1, 2, 1000, 0, List.of(
                new RelayEvent(firstId, 1, 0, 2, 1, eventJson(firstId, peerId, txId, 1, 0, 2, 1000, 0, "first")),
                new RelayEvent(secondId, 2, 1, 2, 2, mapper.writeValueAsString(secondPayload))));
    }

    private String eventJson(String eventId, String peer, String tx, long sequence, int ordinal, int count,
                             long physical, int logical, String value) {
        ObjectNode payload = mapper.createObjectNode();
        payload.put("eventId", eventId);
        payload.put("peerId", peer);
        payload.put("peerSequence", sequence);
        payload.put("transactionId", tx);
        payload.put("transactionOrdinal", ordinal);
        payload.put("transactionEventCount", count);
        payload.put("transactionHlcPhysical", physical);
        payload.put("transactionHlcLogical", logical);
        payload.put("operation", "INSERT");
        payload.put("table", "notes");
        payload.put("schemaVersion", "test-schema-v1");
        payload.put("origin", "LOCAL_AGENT_SQL");
        payload.putNull("before");
        ObjectNode after = payload.putObject("after");
        after.put("id", sequence);
        after.put("body", value);
        ObjectNode key = payload.putObject("primaryKey");
        key.putArray("columns").add("id");
        key.putArray("values").add(sequence);
        try { return mapper.writeValueAsString(payload); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
}
