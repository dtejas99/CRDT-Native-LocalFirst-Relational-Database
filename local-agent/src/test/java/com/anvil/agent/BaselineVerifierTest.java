package com.anvil.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

class BaselineVerifierTest {
    @Test
    void baselineVerificationRejectsAllowlistedTableWithTriggerAndAcceptsOneWithout() {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:baseline_trigger_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        JdbcTemplate jdbc = new JdbcTemplate(source);
        PeerMetadataRepository peer = new PeerMetadataRepository(jdbc);
        var txManager = new DataSourceTransactionManager(source);
        peer.ensureInitialized();
        new LocalSyncRepository(jdbc, peer, new ObjectMapper(), txManager).status(false);
        jdbc.execute("CREATE TABLE demo (id INT PRIMARY KEY, name VARCHAR(80)) ENGINE=InnoDB");
        BaselineVerifier verifier = new BaselineVerifier(jdbc, txManager, "demo");

        assertTrue(verifier.manifest().hasValidId());
        jdbc.execute("CREATE TRIGGER demo_before_insert BEFORE INSERT ON demo FOR EACH ROW CALL \""
                + NoOpTrigger.class.getName() + "\"");

        BaselineVerifier.BaselineException failure = assertThrows(BaselineVerifier.BaselineException.class,
                verifier::manifest);
        assertEquals("UNSUPPORTED_TRIGGER", failure.code());
    }

    public static final class NoOpTrigger implements org.h2.api.Trigger {
        @Override public void init(java.sql.Connection conn, String schemaName, String triggerName, String tableName,
                                   boolean before, int type) {}
        @Override public void fire(java.sql.Connection conn, Object[] oldRow, Object[] newRow) {}
        @Override public void close() {}
        @Override public void remove() {}
    }

    @Test
    void manifestAndVerificationAreReadOnlyAndRequireExplicitApprovalForNonEmptyData() {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:baseline_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        JdbcTemplate jdbc = new JdbcTemplate(source);
        PeerMetadataRepository peer = new PeerMetadataRepository(jdbc);
        var txManager = new DataSourceTransactionManager(source);
        peer.ensureInitialized();
        new LocalSyncRepository(jdbc, peer, new ObjectMapper(), txManager).status(false);
        jdbc.execute("CREATE TABLE demo (id INT PRIMARY KEY, name VARCHAR(80)) ENGINE=InnoDB");
        jdbc.update("INSERT INTO demo (id, name) VALUES (?, ?)", 1, "unchanged");
        BaselineVerifier verifier = new BaselineVerifier(jdbc, txManager, "demo");

        long before = jdbc.queryForObject("SELECT COUNT(*) FROM demo", Long.class);
        String original = jdbc.queryForObject("SELECT name FROM demo WHERE id = 1", String.class);
        long outboxBefore = jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_outbox", Long.class);
        var peerStateBefore = jdbc.queryForMap("SELECT * FROM __anvil_peer_state WHERE singleton_id = 1");
        var syncStateBefore = jdbc.queryForMap("SELECT * FROM __anvil_sync_state WHERE singleton_id = 1");
        long stagedWatermarkBefore = jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_sync_watermark", Long.class);
        long appliedWatermarkBefore = jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_apply_watermark", Long.class);
        BaselineManifest manifest = verifier.manifest();
        assertTrue(manifest.hasValidId());
        assertEquals(0L, manifest.frontier().get(peer.read().peerId()));
        var unapproved = verifier.verify(new BaselineVerifier.VerificationRequest(manifest, null));
        assertEquals("OPERATOR_APPROVAL_REQUIRED", unapproved.status());
        assertFalse(unapproved.installationImplemented());
        var approved = verifier.verify(new BaselineVerifier.VerificationRequest(manifest, manifest.baselineId()));
        assertEquals("VERIFIED_READ_ONLY", approved.status());
        assertFalse(approved.installationImplemented());

        assertEquals(before, jdbc.queryForObject("SELECT COUNT(*) FROM demo", Long.class));
        assertEquals(original, jdbc.queryForObject("SELECT name FROM demo WHERE id = 1", String.class));
        assertEquals(outboxBefore, jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_outbox", Long.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_transactions", Integer.class));
        assertEquals(peerStateBefore, jdbc.queryForMap("SELECT * FROM __anvil_peer_state WHERE singleton_id = 1"));
        assertEquals(syncStateBefore, jdbc.queryForMap("SELECT * FROM __anvil_sync_state WHERE singleton_id = 1"));
        assertEquals(stagedWatermarkBefore, jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_sync_watermark", Long.class));
        assertEquals(appliedWatermarkBefore, jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_apply_watermark", Long.class));
    }

    @Test
    void mismatchedBaselineFailsWithoutModifyingBusinessRows() {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:baseline_mismatch_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        JdbcTemplate jdbc = new JdbcTemplate(source);
        PeerMetadataRepository peer = new PeerMetadataRepository(jdbc);
        var txManager = new DataSourceTransactionManager(source);
        peer.ensureInitialized();
        new LocalSyncRepository(jdbc, peer, new ObjectMapper(), txManager).status(false);
        jdbc.execute("CREATE TABLE demo (id INT PRIMARY KEY, name VARCHAR(80)) ENGINE=InnoDB");
        jdbc.update("INSERT INTO demo (id, name) VALUES (1, 'local')");
        BaselineVerifier verifier = new BaselineVerifier(jdbc, txManager, "demo");
        BaselineManifest local = verifier.manifest();
        BaselineManifest different = BaselineManifest.create(List.of("demo"), local.schemaHash(), "0".repeat(64),
                local.frontier(), local.hlcCheckpoint());

        var result = verifier.verify(new BaselineVerifier.VerificationRequest(different, different.baselineId()));

        assertEquals("BASELINE_MISMATCH", result.status());
        assertEquals("local", jdbc.queryForObject("SELECT name FROM demo WHERE id = 1", String.class));
    }

    @Test
    void nonAllowlistedBusinessRowsAreReportedAndRequireApprovalEvenWhenSynchronizedScopeIsEmpty() {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:baseline_other_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        JdbcTemplate jdbc = new JdbcTemplate(source);
        PeerMetadataRepository peer = new PeerMetadataRepository(jdbc);
        var txManager = new DataSourceTransactionManager(source);
        peer.ensureInitialized();
        new LocalSyncRepository(jdbc, peer, new ObjectMapper(), txManager).status(false);
        jdbc.execute("CREATE TABLE demo (id INT PRIMARY KEY, name VARCHAR(80)) ENGINE=InnoDB");
        jdbc.execute("CREATE TABLE local_notes (id INT PRIMARY KEY, note VARCHAR(80)) ENGINE=InnoDB");
        jdbc.update("INSERT INTO local_notes (id, note) VALUES (1, 'out of scope')");
        BaselineVerifier verifier = new BaselineVerifier(jdbc, txManager, "demo");

        BaselineManifest manifest = verifier.manifest();
        assertEquals(0L, manifest.synchronizedRowCount());
        assertEquals(1L, manifest.otherBusinessRowCount());
        var unapproved = verifier.verify(new BaselineVerifier.VerificationRequest(manifest, null));
        assertEquals("OPERATOR_APPROVAL_REQUIRED", unapproved.status());
        assertTrue(unapproved.synchronizedScopeEmpty());
        assertTrue(unapproved.otherBusinessDataPresent());
        assertTrue(unapproved.anyBusinessDataPresent());
        var approved = verifier.verify(new BaselineVerifier.VerificationRequest(manifest, manifest.baselineId()));
        assertEquals("VERIFIED_READ_ONLY", approved.status());
        assertEquals("out of scope", jdbc.queryForObject("SELECT note FROM local_notes WHERE id = 1", String.class));
    }

    @Test
    void schemaFingerprintIncludesCheckConstraintsAndIndexAttributes() {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:baseline_schema_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        JdbcTemplate jdbc = new JdbcTemplate(source);
        PeerMetadataRepository peer = new PeerMetadataRepository(jdbc);
        var txManager = new DataSourceTransactionManager(source);
        peer.ensureInitialized();
        new LocalSyncRepository(jdbc, peer, new ObjectMapper(), txManager).status(false);
        jdbc.execute("CREATE TABLE demo (id INT PRIMARY KEY, name VARCHAR(80)) ENGINE=InnoDB");
        BaselineVerifier verifier = new BaselineVerifier(jdbc, txManager, "demo");

        String originalHash = verifier.manifest().schemaHash();
        jdbc.execute("ALTER TABLE demo ADD CONSTRAINT ck_demo_id CHECK (id > 0)");
        String checkHash = verifier.manifest().schemaHash();
        jdbc.execute("CREATE INDEX ix_demo_name ON demo(name)");
        String indexHash = verifier.manifest().schemaHash();

        assertFalse(originalHash.equals(checkHash));
        assertFalse(checkHash.equals(indexHash));
    }

    @Test
    void rejectsManifestFrontierThatClaimsLocalHistoryForAnEmptyPeerIdentity() {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:baseline_frontier_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        JdbcTemplate jdbc = new JdbcTemplate(source);
        PeerMetadataRepository peer = new PeerMetadataRepository(jdbc);
        var txManager = new DataSourceTransactionManager(source);
        peer.ensureInitialized();
        new LocalSyncRepository(jdbc, peer, new ObjectMapper(), txManager).status(false);
        jdbc.execute("CREATE TABLE demo (id INT PRIMARY KEY, name VARCHAR(80)) ENGINE=InnoDB");
        BaselineVerifier verifier = new BaselineVerifier(jdbc, txManager, "demo");
        BaselineManifest local = verifier.manifest();
        BaselineManifest contradictory = BaselineManifest.create(List.of("demo"), local.schemaHash(), local.dataHash(),
                Map.of(peer.read().peerId(), 1L), local.hlcCheckpoint());

        var result = verifier.verify(new BaselineVerifier.VerificationRequest(contradictory, contradictory.baselineId()));

        assertEquals("LOCAL_FRONTIER_IDENTITY_MISMATCH", result.status());
    }
}
