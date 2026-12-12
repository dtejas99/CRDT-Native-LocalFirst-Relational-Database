package com.anvil.agent;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Locale;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@RestController
@RequestMapping("/local/api")
public class AgentController {
    private static final Logger log = LoggerFactory.getLogger(AgentController.class);
    public record SqlRequest(String sql, String requestId) { public SqlRequest(String sql) { this(sql, null); } }
    private final DataSource dataSource;
    private final PeerMetadataRepository metadataRepository;
    private final SqlChangeCaptureService changeCapture;

    public AgentController(DataSource dataSource, PeerMetadataRepository metadataRepository, SqlChangeCaptureService changeCapture) {
        this.dataSource = dataSource;
        this.metadataRepository = metadataRepository;
        this.changeCapture = changeCapture;
    }

    @GetMapping("/peer/status")
    public Map<String, Object> status() {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("SELECT 1");
            String metadataStatus = "READY";
            try {
                metadataRepository.ensureInitialized();
            } catch (Exception e) {
                log.warn("ANVIL metadata initialization unavailable: {}", safeMetadataFailure(e));
                metadataStatus = "UNAVAILABLE";
            }
            return Map.of("agent", "ANVIL Local Agent", "status", "UP", "database", "MySQL",
                    "databaseStatus", "CONNECTED", "metadataStatus", metadataStatus);
        } catch (SQLException e) {
            String state = e.getSQLState();
            String dbStatus = state != null && state.startsWith("28") ? "AUTHENTICATION_FAILED" : "UNAVAILABLE";
            return Map.of("agent", "ANVIL Local Agent", "status", "DEGRADED", "database", "MySQL", "databaseStatus", dbStatus);
        }
    }

    private static String safeMetadataFailure(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
        if (error instanceof MetadataInitializationException) return error.getMessage();
        return "unexpected " + cause.getClass().getSimpleName();
    }

    @GetMapping("/database/tables")
    public List<String> tables() {
        try (Connection connection = dataSource.getConnection();
             ResultSet rs = connection.getMetaData().getTables(connection.getCatalog(), connection.getSchema(), "%", new String[] {"TABLE"})) {
            List<String> names = new ArrayList<>();
            while (rs.next()) {
                String name = rs.getString("TABLE_NAME");
                if (name != null && !name.toLowerCase(Locale.ROOT).startsWith("__anvil_")) names.add(name);
            }
            names.sort(String.CASE_INSENSITIVE_ORDER);
            return names;
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Local MySQL is unavailable; table list could not be read");
        }
    }

    @PostMapping("/sql/execute")
    public Map<String, Object> execute(@RequestBody SqlRequest request) {
        if (request == null || request.sql() == null || request.sql().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "sql must not be empty");
        }
        String sql = request.sql().trim();
        if (sql.matches("(?is).*\\b(__anvil_[a-z0-9_]*|information_schema|mysql|performance_schema)\\b.*")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "ANVIL metadata and system schemas are reserved");
        }
        String normalized = sql.strip();
        try {
            if (normalized.matches("(?is)^SELECT\\b.*") && !normalized.contains(";")
                    && !normalized.matches("(?is).*\\b(INTO\\s+OUTFILE|INTO\\s+DUMPFILE|LOAD_FILE|FOR\\s+UPDATE|LOCK\\s+IN\\s+SHARE)\\b.*")) {
                return executeSelect(normalized);
            }
            var mutation = SynchronizableSqlParser.parse(normalized);
            String requestId = request.requestId() == null || request.requestId().isBlank()
                    ? UUID.randomUUID().toString() : request.requestId();
            var captured = changeCapture.execute(requestId, normalized, mutation);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("statementType", mutation instanceof SynchronizableSqlParser.Insert ? "INSERT"
                    : mutation instanceof SynchronizableSqlParser.Update ? "UPDATE" : "DELETE");
            result.put("rowsAffected", captured.rowsAffected());
            result.put("capturedEvents", captured.capturedEvents());
            result.put("transactionId", captured.transactionId());
            result.put("alreadyCommitted", captured.alreadyCommitted());
            result.put("columns", List.of());
            result.put("rows", List.of());
            return result;
        } catch (SynchronizableSqlParser.UnsupportedSqlException | SqlChangeCaptureService.UnsupportedSqlException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (org.springframework.dao.DataAccessException e) {
            Throwable root = org.springframework.core.NestedExceptionUtils.getMostSpecificCause(e);
            if (root instanceof SQLException sqlError) throw sqlFailure(sqlError);
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Local SQL operation was rejected");
        } catch (SqlChangeCaptureService.SqlCaptureException e) {
            Throwable root = org.springframework.core.NestedExceptionUtils.getMostSpecificCause(e);
            if (root instanceof SQLException sqlError) throw sqlFailure(sqlError);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "The local SQL operation failed");
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "The local SQL operation failed");
        }
    }

    private Map<String, Object> executeSelect(String sql) {
        if (sql.matches("(?is).*\\b(__anvil_[a-z0-9_]*|information_schema|mysql|performance_schema)\\b.*"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "ANVIL metadata and system schemas are reserved");
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(sql)) {
            ResultSetMetaData md = rs.getMetaData();
            List<String> columns = new ArrayList<>();
            for (int i = 1; i <= md.getColumnCount(); i++) columns.add(md.getColumnLabel(i));
            List<List<Object>> rows = new ArrayList<>();
            while (rs.next()) { List<Object> row = new ArrayList<>(); for (int i = 1; i <= md.getColumnCount(); i++) row.add(rs.getObject(i)); rows.add(row); }
            return Map.of("statementType", "SELECT", "columns", columns, "rows", rows, "rowsAffected", rows.size());
        } catch (SQLException e) { throw sqlFailure(e); }
    }

    private static ResponseStatusException sqlFailure(SQLException e) {
        String state = e.getSQLState();
        if (state != null && (state.startsWith("08") || state.startsWith("28")))
            return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Local MySQL is unavailable; the statement was not executed");
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "MySQL rejected the statement (SQLState " + (state == null ? "unknown" : state) + ")");
    }
}
