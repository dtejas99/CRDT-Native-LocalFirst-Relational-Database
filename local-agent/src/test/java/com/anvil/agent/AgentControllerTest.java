package com.anvil.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;

class AgentControllerTest {
    private AgentController controller;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp(org.junit.jupiter.api.TestInfo testInfo) {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:anvil_" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(source);
        var metadata = new PeerMetadataRepository(jdbc);
        var outbox = new OutboxTransactionService(jdbc, metadata, new org.springframework.jdbc.datasource.DataSourceTransactionManager(source), new com.fasterxml.jackson.databind.ObjectMapper());
        controller = new AgentController(source, metadata, new SqlChangeCaptureService(jdbc, outbox,
                new com.fasterxml.jackson.databind.ObjectMapper(), "students,student_rows"));
    }

    @Test
    void executesPersistentRelationalSqlAndReturnsRows() {
        jdbc.execute("CREATE TABLE students (id INT PRIMARY KEY, name VARCHAR(80) NOT NULL) ENGINE=InnoDB");
        Map<String, Object> inserted = controller.execute(new AgentController.SqlRequest("INSERT INTO students (id, name) VALUES (1, 'Asha')"));
        Map<String, Object> selected = controller.execute(new AgentController.SqlRequest("SELECT id, name FROM students"));

        assertEquals(1, inserted.get("rowsAffected"));
        assertEquals(List.of("ID", "NAME"), selected.get("columns"));
        assertEquals(List.of(List.of(1, "Asha")), selected.get("rows"));
    }

    @Test
    void excludesReservedMetadataTablesFromUserTableList() {
        jdbc.execute("CREATE TABLE students (id INT PRIMARY KEY)");
        jdbc.execute("CREATE TABLE __anvil_internal (id INT PRIMARY KEY)");
        assertEquals(List.of("STUDENTS"), controller.tables());
    }

    @Test
    void capturesMultiRowInsertUpdateAndDeleteWithBeforeAndAfterImages() throws Exception {
        jdbc.execute("CREATE TABLE student_rows (id INT PRIMARY KEY, name VARCHAR(80) NOT NULL) ENGINE=InnoDB");
        var insert = controller.execute(new AgentController.SqlRequest("INSERT INTO student_rows (id, name) VALUES (1, 'A'), (2, 'B')"));
        assertEquals(2, insert.get("capturedEvents"));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_outbox", Integer.class));
        var payload = new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                jdbc.queryForObject("SELECT payload_json FROM __anvil_outbox ORDER BY peer_sequence LIMIT 1", String.class));
        assertEquals("INSERT", payload.get("operation").asText());
        assertEquals("A", payload.get("after").get("name").asText());
        assertEquals("LOCAL_AGENT_SQL", payload.get("origin").asText());
        assertEquals(1, payload.get("peerSequence").asLong());
        assertTrue(payload.hasNonNull("transactionHlcPhysical"));

    }

    @Test
    void rejectsNonAllowlistedWriteBeforeBusinessMutation() {
        jdbc.execute("CREATE TABLE private_rows (id INT PRIMARY KEY, name VARCHAR(80) NOT NULL) ENGINE=InnoDB");
        jdbc.update("INSERT INTO private_rows (id, name) VALUES (1, 'keep')");

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> controller.execute(new AgentController.SqlRequest(
                        "INSERT INTO private_rows (id, name) VALUES (2, 'reject')")));

        assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
        assertTrue(error.getReason().contains("ANVIL_SYNC_TABLES"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM private_rows", Integer.class));
        assertEquals("keep", jdbc.queryForObject("SELECT name FROM private_rows WHERE id = 1", String.class));
    }

    @Test
    void capturesMultipleUpdatedAndDeletedRows() throws Exception {
        jdbc.execute("CREATE TABLE student_rows (id INT PRIMARY KEY, name VARCHAR(80) NOT NULL, group_name VARCHAR(20) NOT NULL) ENGINE=InnoDB");
        jdbc.update("INSERT INTO student_rows VALUES (1, 'A', 'active'), (2, 'B', 'active')");
        var update = controller.execute(new AgentController.SqlRequest("UPDATE student_rows SET group_name = 'done' WHERE group_name = 'active'"));
        assertEquals(2, update.get("capturedEvents"));
        var delete = controller.execute(new AgentController.SqlRequest("DELETE FROM student_rows WHERE group_name = 'done'"));
        assertEquals(2, delete.get("capturedEvents"));
        var events = jdbc.queryForList("SELECT payload_json FROM __anvil_outbox ORDER BY peer_sequence", String.class);
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        assertEquals("UPDATE", mapper.readTree(events.get(0)).get("operation").asText());
        assertEquals("active", mapper.readTree(events.get(0)).get("before").get("group_name").asText());
        assertEquals("done", mapper.readTree(events.get(0)).get("after").get("group_name").asText());
        assertEquals(4, events.size());
        assertEquals("UPDATE", mapper.readTree(events.get(0)).get("operation").asText());
        assertEquals("UPDATE", mapper.readTree(events.get(1)).get("operation").asText());
        assertEquals("DELETE", mapper.readTree(events.get(2)).get("operation").asText());
        assertEquals("DELETE", mapper.readTree(events.get(3)).get("operation").asText());
    }

    @Test
    void rollbackAndDuplicateRequestDoNotDuplicateDataOrOutbox() {
        jdbc.execute("CREATE TABLE student_rows (id INT PRIMARY KEY, name VARCHAR(80) NOT NULL) ENGINE=InnoDB");
        controller.execute(new AgentController.SqlRequest("INSERT INTO student_rows (id, name) VALUES (1, 'A')"));
        long beforeSequence = new PeerMetadataRepository(jdbc).read().nextSequence();
        String requestId = java.util.UUID.randomUUID().toString();
        assertThrows(ResponseStatusException.class, () -> controller.execute(new AgentController.SqlRequest(
                "INSERT INTO student_rows (id, name) VALUES (2, 'B'), (1, 'duplicate')", requestId)));
        assertEquals(beforeSequence, new PeerMetadataRepository(jdbc).read().nextSequence());
        int eventCount = jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_outbox", Integer.class);
        var first = controller.execute(new AgentController.SqlRequest("INSERT INTO student_rows (id, name) VALUES (3, 'C')", requestId + "-ok"));
        var replay = controller.execute(new AgentController.SqlRequest("INSERT INTO student_rows (id, name) VALUES (3, 'C')", requestId + "-ok"));
        assertEquals(false, first.get("alreadyCommitted"));
        assertEquals(true, replay.get("alreadyCommitted"));
        assertEquals(eventCount + 1, jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_outbox", Integer.class));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM student_rows", Integer.class));
    }

    @Test
    void rejectsTransactionControlAndUnsupportedMultiStatements() {
        ResponseStatusException transaction = assertThrows(ResponseStatusException.class,
                () -> controller.execute(new AgentController.SqlRequest("BEGIN")));
        ResponseStatusException multi = assertThrows(ResponseStatusException.class,
                () -> controller.execute(new AgentController.SqlRequest("DELETE FROM students WHERE id = 1; DELETE FROM students WHERE id = 2")));
        assertEquals(HttpStatus.BAD_REQUEST, transaction.getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, multi.getStatusCode());
    }

    @Test
    void connectedStatusLazilyInitializesPersistentAnvilMetadata() {
        Map<String, Object> status = controller.status();
        assertEquals("UP", status.get("status"));
        assertEquals("CONNECTED", status.get("databaseStatus"));
        assertEquals("READY", status.get("metadataStatus"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_peer_state", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_outbox", Integer.class));
    }

    @Test
    void partialMetadataInitializationIsReportedAndRetriedOnNextStatusCheck() {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:partial_" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        JdbcTemplate reader = new JdbcTemplate(source);
        FailOnceJdbcTemplate flakyJdbc = new FailOnceJdbcTemplate(source);
        var flakyMetadata = new PeerMetadataRepository(flakyJdbc);
        AgentController flakyController = new AgentController(source, flakyMetadata, new SqlChangeCaptureService(flakyJdbc,
                new OutboxTransactionService(flakyJdbc, flakyMetadata, new org.springframework.jdbc.datasource.DataSourceTransactionManager(source), new com.fasterxml.jackson.databind.ObjectMapper()),
                new com.fasterxml.jackson.databind.ObjectMapper(), "students,student_rows"));

        Map<String, Object> first = flakyController.status();
        assertEquals("UP", first.get("status"));
        assertEquals("CONNECTED", first.get("databaseStatus"));
        assertEquals("UNAVAILABLE", first.get("metadataStatus"));
        assertEquals(1, reader.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE LOWER(table_name) = '__anvil_peer_state'", Integer.class));
        assertEquals(0, reader.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE LOWER(table_name) = '__anvil_transactions'", Integer.class));

        Map<String, Object> retry = flakyController.status();
        assertEquals("READY", retry.get("metadataStatus"));
        assertEquals(1, reader.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE LOWER(table_name) = '__anvil_transactions'", Integer.class));
        assertEquals(1, reader.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE LOWER(table_name) = '__anvil_outbox'", Integer.class));
    }

    @Test
    void metadataBootstrapDoesNotRequireReferencesPrivilege() {
        List<String> statements = new java.util.ArrayList<>();
        JdbcTemplate ddlCapture = new JdbcTemplate() {
            @Override public void execute(String sql) { statements.add(sql); }
        };
        AnvilMetadataSchema.ensure(ddlCapture);
        assertEquals(8, statements.size());
        assertTrue(statements.stream().anyMatch(sql -> sql.contains("__anvil_apply_watermark")));
        assertFalse(statements.stream().anyMatch(sql -> sql.toUpperCase(Locale.ROOT).contains("REFERENCES")));
    }

    @Test
    void statusChecksDatabaseAndDoesNotReturnConfiguredSecrets() {
        DataSource unavailable = new org.springframework.jdbc.datasource.AbstractDataSource() {
            @Override public java.sql.Connection getConnection() throws SQLException { throw new SQLException("password=do-not-return", "28000"); }
            @Override public java.sql.Connection getConnection(String username, String password) throws SQLException { return getConnection(); }
        };
        Map<String, Object> status = new AgentController(unavailable, new PeerMetadataRepository(new JdbcTemplate()), null).status();
        assertEquals("DEGRADED", status.get("status"));
        assertEquals("AUTHENTICATION_FAILED", status.get("databaseStatus"));
        assertFalse(status.toString().contains("do-not-return"));
    }

    @Test
    void invalidSqlHasNoDatabaseOrConnectionDetailsInResponse() {
        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> controller.execute(new AgentController.SqlRequest("SELECT FROM students")));
        assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
        assertFalse(error.getReason().contains("password"));
        assertFalse(error.getReason().contains("jdbc:"));
    }

    private static final class FailOnceJdbcTemplate extends JdbcTemplate {
        private boolean fail = true;

        private FailOnceJdbcTemplate(DataSource dataSource) {
            super(dataSource);
        }

        @Override
        public void execute(String sql) throws DataAccessException {
            if (fail && sql.contains("CREATE TABLE IF NOT EXISTS __anvil_transactions")) {
                fail = false;
                throw new DataAccessResourceFailureException("simulated metadata DDL failure");
            }
            super.execute(sql);
        }
    }
}
