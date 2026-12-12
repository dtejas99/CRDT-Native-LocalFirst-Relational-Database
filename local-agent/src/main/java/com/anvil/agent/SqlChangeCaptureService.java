package com.anvil.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Value;

/** Captures only the deliberately restricted SQL mutation grammar into the local transactional outbox. */
@Service
public class SqlChangeCaptureService {
    private static final int MAX_ROWS = 500;
    private final JdbcTemplate jdbc;
    private final OutboxTransactionService outbox;
    private final ObjectMapper mapper;
    private final SynchronizedTableAllowlist allowlist;

    public SqlChangeCaptureService(JdbcTemplate jdbc, OutboxTransactionService outbox, ObjectMapper mapper,
                                   @Value("${anvil.sync.synchronized-tables:}") String synchronizedTables) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.mapper = mapper;
        this.allowlist = new SynchronizedTableAllowlist(synchronizedTables);
    }

    public Result execute(String requestId, String sql, SynchronizableSqlParser.Mutation mutation) {
        if (mutation == null) throw unsupported("A supported SQL mutation is required");
        if (!allowlist.allows(mutation.table()))
            throw unsupported("Table is not in the ANVIL_SYNC_TABLES synchronized-table allowlist");
        String hash = OutboxTransactionService.sha256(sql);
        var recorded = outbox.recordGenerated(requestId, hash, () -> {
            Captured captured = jdbc.execute((ConnectionCallback<Captured>) connection -> apply(connection, mutation));
            return new OutboxTransactionService.GeneratedBatch<>(captured, captured.events());
        });
        if (recorded.receipt() != null && recorded.receipt().alreadyCommitted()) {
            return new Result(recorded.receipt().eventCount(), recorded.receipt().transactionId(), true,
                    recorded.receipt().eventCount());
        }
        Captured captured = recorded.result();
        return new Result(captured == null ? 0 : captured.rowsAffected(),
                recorded.receipt() == null ? null : recorded.receipt().transactionId(), false,
                recorded.receipt() == null ? 0 : recorded.receipt().eventCount());
    }

    private Captured apply(Connection connection, SynchronizableSqlParser.Mutation mutation) throws SQLException {
        Table table = table(connection, mutation.table());
        ensureSafeSideEffects(connection, table, mutation);
        if (mutation instanceof SynchronizableSqlParser.Insert insert) return insert(connection, table, insert);
        if (mutation instanceof SynchronizableSqlParser.Update update) return update(connection, table, update);
        return delete(connection, table, (SynchronizableSqlParser.Delete) mutation);
    }

    private Captured insert(Connection connection, Table table, SynchronizableSqlParser.Insert insert) throws SQLException {
        List<OutboxEventDraft> events = new ArrayList<>();
        for (List<Object> values : insert.rows()) {
            Map<String, Object> provided = new LinkedHashMap<>();
            for (int i = 0; i < insert.columns().size(); i++) {
                Column column = table.column(insert.columns().get(i));
                provided.put(column.name(), values.get(i));
            }
            if (!provided.containsKey(table.primaryKey())) throw unsupported("INSERT must provide the table's single primary key");
            String sql = "INSERT INTO " + quote(table.name()) + " (" + String.join(", ", provided.keySet().stream().map(SqlChangeCaptureService::quote).toList())
                    + ") VALUES (" + String.join(", ", java.util.Collections.nCopies(provided.size(), "?")) + ")";
            jdbc.update(sql, provided.values().toArray());
            Object key = provided.get(table.primaryKey());
            Map<String, Object> after = selectByKey(table, key, false);
            events.add(event("INSERT", table, key, null, after));
        }
        return new Captured(insert.rows().size(), events);
    }

    private Captured update(Connection connection, Table table, SynchronizableSqlParser.Update update) throws SQLException {
        for (String name : update.assignments().keySet()) {
            Column column = table.column(name);
            if (column.name().equalsIgnoreCase(table.primaryKey())) throw unsupported("Updating primary keys is not supported");
            try (ResultSet rs = connection.getMetaData().getExportedKeys(connection.getCatalog(), null, table.name())) {
                while (rs.next()) if (column.name().equalsIgnoreCase(rs.getString("PKCOLUMN_NAME")))
                    throw unsupported("Updating columns referenced by foreign keys is not supported in this phase");
            }
        }
        List<Map<String, Object>> before = selectMatching(table, update.where());
        if (before.size() > MAX_ROWS) throw unsupported("A write may affect at most " + MAX_ROWS + " rows");
        if (before.isEmpty()) return new Captured(0, List.of());
        List<Object> keys = before.stream().map(row -> row.get(table.primaryKey().toLowerCase(Locale.ROOT))).toList();
        String keyPredicate = keyPredicate(table, keys.size());
        String set = String.join(", ", update.assignments().keySet().stream()
                .map(name -> quote(table.column(name).name()) + " = ?").toList());
        List<Object> args = new ArrayList<>(update.assignments().values());
        args.addAll(keys);
        jdbc.update("UPDATE " + quote(table.name()) + " SET " + set + " WHERE " + keyPredicate, args.toArray());
        List<OutboxEventDraft> events = new ArrayList<>();
        for (Map<String, Object> row : before) {
            Object key = row.get(table.primaryKey().toLowerCase(Locale.ROOT));
            Map<String, Object> after = selectByKey(table, key, false);
            if (!row.equals(after)) events.add(event("UPDATE", table, key, row, after));
        }
        return new Captured(events.size(), events);
    }

    private Captured delete(Connection connection, Table table, SynchronizableSqlParser.Delete delete) throws SQLException {
        List<Map<String, Object>> before = selectMatching(table, delete.where());
        if (before.size() > MAX_ROWS) throw unsupported("A write may affect at most " + MAX_ROWS + " rows");
        if (before.isEmpty()) return new Captured(0, List.of());
        List<Object> keys = before.stream().map(row -> row.get(table.primaryKey().toLowerCase(Locale.ROOT))).toList();
        jdbc.update("DELETE FROM " + quote(table.name()) + " WHERE " + keyPredicate(table, keys.size()), keys.toArray());
        List<OutboxEventDraft> events = new ArrayList<>();
        for (Map<String, Object> row : before) {
            events.add(event("DELETE", table, row.get(table.primaryKey().toLowerCase(Locale.ROOT)), row, null));
        }
        return new Captured(events.size(), events);
    }

    private List<Map<String, Object>> selectMatching(Table table, List<SynchronizableSqlParser.Condition> conditions) {
        SqlWhere where = where(table, conditions);
        return jdbc.query("SELECT * FROM " + quote(table.name()) + " WHERE " + where.sql() + " FOR UPDATE",
                ps -> bind(ps, where.args()), (rs, rowNum) -> normalize(rs));
    }

    private Map<String, Object> selectByKey(Table table, Object key, boolean lock) {
        String sql = "SELECT * FROM " + quote(table.name()) + " WHERE " + quote(table.primaryKey()) + " = ?" + (lock ? " FOR UPDATE" : "");
        List<Map<String, Object>> rows = jdbc.query(sql, ps -> ps.setObject(1, key), (rs, rowNum) -> normalize(rs));
        if (rows.size() != 1) throw unsupported("The affected row could not be read back by its primary key");
        return rows.get(0);
    }

    private Table table(Connection connection, String requested) throws SQLException {
        DatabaseMetaData meta = connection.getMetaData();
        String catalog = connection.getCatalog();
        String actual = null;
        try (ResultSet rs = meta.getTables(catalog, null, null, new String[] {"TABLE"})) {
            while (rs.next()) if (requested.equalsIgnoreCase(rs.getString("TABLE_NAME"))) actual = rs.getString("TABLE_NAME");
        }
        if (actual == null || actual.toLowerCase(Locale.ROOT).startsWith("__anvil_")) throw unsupported("Unknown or reserved table");
        Map<String, Column> columns = new LinkedHashMap<>();
        try (ResultSet rs = meta.getColumns(catalog, null, actual, null)) {
            while (rs.next()) {
                String name = rs.getString("COLUMN_NAME");
                columns.put(name.toLowerCase(Locale.ROOT), new Column(name, rs.getInt("DATA_TYPE")));
            }
        }
        List<String> keys = new ArrayList<>();
        try (ResultSet rs = meta.getPrimaryKeys(catalog, null, actual)) {
            while (rs.next()) keys.add(rs.getString("COLUMN_NAME"));
        }
        if (keys.size() != 1) throw unsupported("Synchronizable tables must have exactly one primary-key column");
        return new Table(actual, columns, keys.get(0));
    }

    private void ensureSafeSideEffects(Connection connection, Table table, SynchronizableSqlParser.Mutation mutation) throws SQLException {
        DatabaseMetaData meta = connection.getMetaData();
        if (mutation instanceof SynchronizableSqlParser.Delete) {
            try (ResultSet rs = meta.getExportedKeys(connection.getCatalog(), null, table.name())) {
                if (rs.next()) throw unsupported("DELETE from tables referenced by foreign keys is not supported in this phase");
            }
        }
        String product = meta.getDatabaseProductName();
        if (product != null && product.toLowerCase(Locale.ROOT).contains("mysql")) {
            String engine = jdbc.query("SELECT ENGINE FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?",
                    rs -> rs.next() ? rs.getString(1) : null, table.name());
            if (!"InnoDB".equalsIgnoreCase(engine)) throw unsupported("Synchronizable tables must use InnoDB");
            Integer triggers = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA = DATABASE() AND EVENT_OBJECT_TABLE = ?", Integer.class, table.name());
            if (triggers != null && triggers > 0) throw unsupported("Writes to tables with triggers are not supported in this phase");
        }
    }

    private SqlWhere where(Table table, List<SynchronizableSqlParser.Condition> conditions) {
        if (conditions.isEmpty()) throw unsupported("A WHERE condition is required");
        List<String> clauses = new ArrayList<>();
        List<Object> args = new ArrayList<>();
        for (var condition : conditions) {
            Column column = table.column(condition.column());
            if (condition.operator().equals("IS NULL") || condition.operator().equals("IS NOT NULL")) clauses.add(quote(column.name()) + " " + condition.operator());
            else { clauses.add(quote(column.name()) + " = ?"); args.add(condition.value()); }
        }
        return new SqlWhere(String.join(" AND ", clauses), args);
    }

    private static String keyPredicate(Table table, int count) {
        return quote(table.primaryKey()) + " IN (" + String.join(", ", java.util.Collections.nCopies(count, "?")) + ")";
    }

    private OutboxEventDraft event(String operation, Table table, Object key, Map<String, Object> before, Map<String, Object> after) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("operation", operation);
            payload.put("table", table.name());
            payload.put("primaryKey", Map.of("columns", List.of(table.primaryKey()), "values", List.of(jsonValue(key))));
            payload.put("before", before == null ? null : jsonRow(before));
            payload.put("after", after == null ? null : jsonRow(after));
            payload.put("schemaVersion", table.schemaVersion());
            payload.put("origin", "LOCAL_AGENT_SQL");
            return new OutboxEventDraft(UUID.randomUUID().toString(), 1, mapper.writeValueAsString(payload));
        } catch (Exception e) { throw new IllegalArgumentException("Could not encode captured row", e); }
    }

    private Map<String, Object> jsonRow(Map<String, Object> row) {
        Map<String, Object> result = new LinkedHashMap<>();
        row.forEach((key, value) -> result.put(key, jsonValue(value)));
        return result;
    }
    private Object jsonValue(Object value) {
        if (value instanceof byte[] bytes) return Base64.getEncoder().encodeToString(bytes);
        if (value instanceof java.sql.Timestamp || value instanceof java.sql.Date || value instanceof java.sql.Time) return value.toString();
        return value;
    }
    private static Map<String, Object> normalize(java.sql.ResultSet rs) throws SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        var md = rs.getMetaData();
        for (int i = 1; i <= md.getColumnCount(); i++) row.put(md.getColumnLabel(i).toLowerCase(Locale.ROOT), rs.getObject(i));
        return row;
    }
    private static void bind(java.sql.PreparedStatement statement, List<Object> args) throws SQLException {
        for (int i = 0; i < args.size(); i++) statement.setObject(i + 1, args.get(i));
    }
    private static String quote(String identifier) { return "`" + identifier.replace("`", "``") + "`"; }
    private static UnsupportedSqlException unsupported(String message) { return new UnsupportedSqlException(message); }

    private record Column(String name, int type) {}
    private record Table(String name, Map<String, Column> columns, String primaryKey) {
        Column column(String name) { Column c = columns.get(name.toLowerCase(Locale.ROOT)); if (c == null) throw unsupported("Unknown column"); return c; }
        String schemaVersion() {
            String descriptor = name + "|" + primaryKey + "|" + columns.values().stream()
                    .map(c -> c.name() + ":" + c.type()).collect(java.util.stream.Collectors.joining("|"));
            return OutboxTransactionService.sha256(descriptor);
        }
    }
    private record SqlWhere(String sql, List<Object> args) {}
    private record Captured(int rowsAffected, List<OutboxEventDraft> events) {}
    public record Result(int rowsAffected, String transactionId, boolean alreadyCommitted, int capturedEvents) {}
    public static final class SqlCaptureException extends RuntimeException { SqlCaptureException(String message, Throwable cause) { super(message, cause); } }
    public static final class UnsupportedSqlException extends RuntimeException { UnsupportedSqlException(String message) { super(message); } }
}
