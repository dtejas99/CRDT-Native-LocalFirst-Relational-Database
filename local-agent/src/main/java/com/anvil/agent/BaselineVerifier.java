package com.anvil.agent;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Computes and compares business-table fingerprints without issuing DDL or DML. */
@Service
public class BaselineVerifier {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate readSnapshot;
    private final SynchronizedTableAllowlist allowlist;

    public BaselineVerifier(JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
                            @Value("${anvil.sync.synchronized-tables:}") String tableList) {
        this.jdbc = jdbc;
        this.allowlist = new SynchronizedTableAllowlist(tableList);
        this.readSnapshot = new TransactionTemplate(transactionManager);
        this.readSnapshot.setReadOnly(true);
        this.readSnapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.readSnapshot.setName("anvil-read-only-baseline-verification");
    }

    public BaselineManifest manifest() {
        return readSnapshot.execute(status -> {
            AgentState state = readAgentState();
            if (state.localSequence() > state.uploadedThroughSequence())
                throw new BaselineException("LOCAL_EVENTS_NOT_UPLOADED",
                        "Local committed events must be uploaded before using this state as a shared baseline");
            Fingerprint fingerprint = fingerprint(allowlist.names());
            CausalContext frontier = CausalContext.forTransaction(state.peerId(), state.localSequence(), state.applied());
            return BaselineManifest.create(fingerprint.tables(), fingerprint.schemaHash(), fingerprint.dataHash(),
                    frontier.frontier(), new BaselineManifest.HlcCheckpoint(state.hlcPhysical(), state.hlcLogical(), state.peerId()),
                    fingerprint.synchronizedRows(), fingerprint.otherBusinessRows());
        });
    }

    public VerificationResult verify(VerificationRequest request) {
        if (request == null || request.manifest() == null || !request.manifest().hasValidId())
            return VerificationResult.failure("INVALID_MANIFEST", null, null, null, false, false);
        return readSnapshot.execute(status -> {
            BaselineManifest expected = request.manifest();
            AgentState local = readAgentState();
            Fingerprint actual = fingerprint(allowlist.names());
            boolean tablesMatch = actual.tables().equals(expected.synchronizedTables());
            boolean schemaMatch = tablesMatch && actual.schemaHash().equals(expected.schemaHash());
            boolean dataMatch = tablesMatch && actual.dataHash().equals(expected.dataHash());
            boolean approvalAccepted = expected.baselineId().equals(request.operatorApprovedBaselineId());
            String stateError = localHistoryError(local, expected);
            long staged = jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_inbox_transactions", Long.class);
            String result;
            if (stateError != null) result = stateError;
            else if (staged > 0) result = "STAGED_TRANSACTIONS_PRESENT";
            else if (!tablesMatch || !schemaMatch || !dataMatch) result = "BASELINE_MISMATCH";
            else if ((actual.synchronizedRows() > 0 || actual.otherBusinessRows() > 0
                    || expected.synchronizedRowCount() > 0 || expected.otherBusinessRowCount() > 0) && !approvalAccepted)
                result = "OPERATOR_APPROVAL_REQUIRED";
            else result = "VERIFIED_READ_ONLY";
            return new VerificationResult(result, expected.baselineId(), actual.schemaHash(), actual.dataHash(),
                    tablesMatch, schemaMatch, dataMatch, approvalAccepted, false, local.peerId(),
                    actual.synchronizedRows(), actual.otherBusinessRows(), actual.synchronizedRows() == 0,
                    actual.otherBusinessRows() > 0,
                    actual.synchronizedRows() + actual.otherBusinessRows() > 0
                            || expected.synchronizedRowCount() + expected.otherBusinessRowCount() > 0);
        });
    }

    private AgentState readAgentState() {
        try {
            AgentState state = jdbc.queryForObject("SELECT peer_id, next_sequence, hlc_physical, hlc_logical "
                            + "FROM __anvil_peer_state WHERE singleton_id = 1",
                    (rs, row) -> new AgentState(rs.getString(1), rs.getLong(2) - 1,
                            rs.getLong(3), rs.getInt(4), Map.of(), 0));
            if (state == null || state.localSequence() < 0 || state.hlcPhysical() < 0 || state.hlcLogical() < 0)
                throw new BaselineException("METADATA_INVALID", "Persistent peer metadata is invalid");
            Map<String, Long> applied = new TreeMap<>();
            jdbc.query("SELECT origin_peer_id, last_sequence FROM __anvil_apply_watermark ORDER BY origin_peer_id",
                    (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
                        if (!state.peerId().equals(rs.getString(1))) applied.put(rs.getString(1), rs.getLong(2));
                    });
            long uploaded = jdbc.queryForObject("SELECT uploaded_through_sequence FROM __anvil_sync_state WHERE singleton_id = 1",
                    Long.class);
            return new AgentState(state.peerId(), state.localSequence(), state.hlcPhysical(), state.hlcLogical(),
                    Map.copyOf(applied), uploaded);
        } catch (BaselineException e) {
            throw e;
        } catch (Exception e) {
            throw new BaselineException("METADATA_NOT_READY",
                    "Baseline verification requires initialized ANVIL metadata; call the peer status endpoint first", e);
        }
    }

    private Fingerprint fingerprint(List<String> requestedTables) {
        if (requestedTables.isEmpty())
            throw new BaselineException("ALLOWLIST_REQUIRED", "Configure ANVIL_SYNC_TABLES with explicit business table names");
        try {
            return jdbc.execute((ConnectionCallback<Fingerprint>) connection -> fingerprint(connection, requestedTables));
        } catch (BaselineException e) {
            throw e;
        } catch (Exception e) {
            throw new BaselineException("BASELINE_READ_FAILED", "Could not read the configured business-table baseline", e);
        }
    }

    private Fingerprint fingerprint(Connection connection, List<String> requestedTables) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        String catalog = connection.getCatalog();
        String schema = connection.getSchema();
        String product = metadata.getDatabaseProductName();
        List<TableShape> shapes = new ArrayList<>();
        for (String requested : requestedTables) {
            String actual = findTable(metadata, catalog, schema, requested);
            if (actual == null || actual.toLowerCase(Locale.ROOT).startsWith("__anvil_"))
                throw new BaselineException("ALLOWLIST_TABLE_INVALID", "An allowlisted business table is missing or reserved");
            TableShape shape = tableShape(connection, metadata, catalog, schema, actual, product);
            shapes.add(shape);
        }
        shapes.sort(Comparator.comparing(shape -> shape.name().toLowerCase(Locale.ROOT)));

        MessageDigest schemaDigest = sha256Digest();
        MessageDigest dataDigest = sha256Digest();
        long totalRows = 0;
        for (TableShape table : shapes) {
            put(schemaDigest, table.descriptor());
            put(dataDigest, table.name());
            put(dataDigest, Integer.toString(table.columns().size()));
            String select = "SELECT " + String.join(", ", table.columns().stream().map(c -> quote(c.name())).toList())
                    + " FROM " + quote(table.name()) + " ORDER BY " + quote(table.primaryKey());
            long tableRows = 0;
            try (PreparedStatement statement = connection.prepareStatement(select);
                 ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    dataDigest.update((byte) 0x52);
                    for (int i = 0; i < table.columns().size(); i++) {
                        ColumnShape column = table.columns().get(i);
                        Object value = rows.getObject(i + 1);
                        if (value == null) {
                            dataDigest.update((byte) 0);
                        } else {
                            dataDigest.update((byte) 1);
                            put(dataDigest, column.typeName());
                            put(dataDigest, canonicalValue(value, column));
                        }
                    }
                    tableRows++;
                }
            }
            put(dataDigest, "rows=" + tableRows);
            totalRows = Math.addExact(totalRows, tableRows);
        }
        long otherRows = countOtherBusinessRows(connection, metadata, catalog, schema, requestedTables);
        return new Fingerprint(shapes.stream().map(TableShape::name).toList(),
                HexFormat.of().formatHex(schemaDigest.digest()), HexFormat.of().formatHex(dataDigest.digest()), totalRows, otherRows);
    }

    private long countOtherBusinessRows(Connection connection, DatabaseMetaData metadata, String catalog, String schema,
                                        List<String> synchronizedTables) throws SQLException {
        Set<String> synchronizedNames = new HashSet<>();
        synchronizedTables.forEach(name -> synchronizedNames.add(name.toLowerCase(Locale.ROOT)));
        long count = 0;
        try (ResultSet tables = metadata.getTables(catalog, schema, null, new String[] {"TABLE"})) {
            while (tables.next()) {
                String table = tables.getString("TABLE_NAME");
                if (table == null || table.toLowerCase(Locale.ROOT).startsWith("__anvil_")
                        || synchronizedNames.contains(table.toLowerCase(Locale.ROOT))) continue;
                try (PreparedStatement statement = connection.prepareStatement("SELECT COUNT(*) FROM " + quote(table));
                     ResultSet row = statement.executeQuery()) {
                    if (row.next()) count = Math.addExact(count, row.getLong(1));
                }
            }
        }
        return count;
    }

    private TableShape tableShape(Connection connection, DatabaseMetaData metadata, String catalog, String schema,
                                  String table, String product) throws SQLException {
        rejectTriggeredTable(connection, table, product);
        List<ColumnShape> columns = new ArrayList<>();
        try (ResultSet rs = metadata.getColumns(catalog, schema, table, null)) {
            while (rs.next()) {
                ColumnShape column = new ColumnShape(rs.getString("COLUMN_NAME"), rs.getInt("DATA_TYPE"),
                        rs.getString("TYPE_NAME"), rs.getInt("COLUMN_SIZE"), rs.getInt("DECIMAL_DIGITS"),
                        rs.getInt("NULLABLE"), rs.getString("COLUMN_DEF"), rs.getString("IS_AUTOINCREMENT"),
                        rs.getInt("ORDINAL_POSITION"), null, null, null);
                requireSupportedColumn(column);
                columns.add(column);
            }
        }
        columns.sort(Comparator.comparingInt(c -> c.ordinal()));

        List<KeyColumn> primary = new ArrayList<>();
        try (ResultSet rs = metadata.getPrimaryKeys(catalog, schema, table)) {
            while (rs.next()) primary.add(new KeyColumn(rs.getShort("KEY_SEQ"), rs.getString("COLUMN_NAME")));
        }
        primary.sort(Comparator.comparingInt(KeyColumn::sequence));
        if (primary.size() != 1) throw new BaselineException("UNSUPPORTED_PRIMARY_KEY", "Synchronized tables require one primary-key column");

        List<IndexShape> indexes = product != null && product.toLowerCase(Locale.ROOT).contains("mysql")
                ? readMySqlIndexes(connection, table) : readJdbcIndexes(metadata, catalog, schema, table);
        for (IndexShape index : indexes) if (index.unique() && index.columns().size() > 1)
            throw new BaselineException("UNSUPPORTED_UNIQUE_KEY", "Synchronized tables do not support composite unique keys");

        Map<String, List<String>> foreignKeys = new TreeMap<>();
        try (ResultSet rs = metadata.getImportedKeys(catalog, schema, table)) {
            while (rs.next()) {
                String key = rs.getString("FK_NAME");
                if (key == null) key = rs.getString("FKCOLUMN_NAME") + "->" + rs.getString("PKTABLE_NAME");
                foreignKeys.computeIfAbsent(key, ignored -> new ArrayList<>()).add(
                        rs.getString("FKCOLUMN_NAME") + ">" + rs.getString("PKTABLE_NAME") + "."
                                + rs.getString("PKCOLUMN_NAME") + ":" + rs.getShort("UPDATE_RULE") + ":" + rs.getShort("DELETE_RULE"));
            }
        }
        for (List<String> key : foreignKeys.values()) if (key.size() > 1)
            throw new BaselineException("UNSUPPORTED_FOREIGN_KEY", "Synchronized tables do not support composite foreign keys");

        String engine = "UNKNOWN";
        String collation = "UNKNOWN";
        String createOptions = "";
        List<CheckConstraint> checks;
        if (product != null && product.toLowerCase(Locale.ROOT).contains("mysql")) {
            try (PreparedStatement ps = connection.prepareStatement("SELECT ENGINE, TABLE_COLLATION, CREATE_OPTIONS FROM information_schema.TABLES "
                    + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?")) {
                ps.setString(1, table);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) throw new BaselineException("ALLOWLIST_TABLE_INVALID", "Could not inspect an allowlisted table");
                    engine = rs.getString(1);
                    collation = rs.getString(2);
                    createOptions = rs.getString(3);
                }
            }
            if (!"InnoDB".equalsIgnoreCase(engine))
                throw new BaselineException("UNSUPPORTED_STORAGE_ENGINE", "Synchronized tables must use InnoDB");
            Long partitions = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.PARTITIONS "
                    + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND PARTITION_NAME IS NOT NULL", Long.class, table);
            if (partitions != null && partitions > 0)
                throw new BaselineException("UNSUPPORTED_PARTITIONING", "Partitioned tables are not supported in this milestone");
            Map<String, ColumnDetails> details = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            try (PreparedStatement ps = connection.prepareStatement("SELECT COLUMN_NAME, COLLATION_NAME, EXTRA, GENERATION_EXPRESSION "
                    + "FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? ORDER BY ORDINAL_POSITION")) {
                ps.setString(1, table);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) details.put(rs.getString(1), new ColumnDetails(rs.getString(2), rs.getString(3), rs.getString(4)));
                }
            }
            for (int i = 0; i < columns.size(); i++) {
                ColumnShape c = columns.get(i);
                ColumnDetails d = details.get(c.name());
                if (d == null) throw new BaselineException("BASELINE_READ_FAILED", "Could not inspect an allowlisted column");
                String extra = d.extra() == null ? "" : d.extra();
                if (d.generationExpression() != null && !d.generationExpression().isBlank()
                        || extra.toLowerCase(Locale.ROOT).contains("generated")
                        || extra.toLowerCase(Locale.ROOT).contains("invisible"))
                    throw new BaselineException("UNSUPPORTED_COLUMN_FEATURE", "Generated or invisible columns are not supported");
                columns.set(i, new ColumnShape(c.name(), c.jdbcType(), c.typeName(), c.size(), c.scale(), c.nullable(),
                        c.defaultValue(), c.autoIncrement(), c.ordinal(), d.collation(), d.extra(), d.generationExpression()));
            }
            for (IndexShape index : indexes) if (index.type() != null
                    && !index.type().equalsIgnoreCase("BTREE") && !index.type().equalsIgnoreCase("HASH"))
                throw new BaselineException("UNSUPPORTED_INDEX_TYPE", "Only BTREE and HASH indexes are supported");
            checks = readMySqlCheckConstraints(connection, table);
        } else if (product != null && product.toLowerCase(Locale.ROOT).contains("h2")) {
            engine = "H2_TEST_ONLY";
            indexes = readJdbcIndexes(metadata, catalog, schema, table);
            checks = readH2CheckConstraints(connection, schema, table);
        } else {
            throw new BaselineException("UNSUPPORTED_DATABASE", "Baseline checks support MySQL and H2 tests only");
        }

        String descriptor = canonicalSchemaDescriptor(table, engine, collation, createOptions, primary.get(0).column(),
                columns, indexes, foreignKeys, checks);
        return new TableShape(table, primary.get(0).column(), List.copyOf(columns), descriptor);
    }

    private void rejectTriggeredTable(Connection connection, String table, String product) throws SQLException {
        String database = product == null ? "" : product.toLowerCase(Locale.ROOT);
        String sql;
        Object schema;
        if (database.contains("mysql")) {
            sql = "SELECT COUNT(*) FROM information_schema.TRIGGERS "
                    + "WHERE TRIGGER_SCHEMA = DATABASE() AND EVENT_OBJECT_TABLE = ?";
            Integer count = jdbc.queryForObject(sql, Integer.class, table);
            rejectIfTriggered(count);
            return;
        } else if (database.contains("h2")) {
            sql = "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TRIGGERS "
                    + "WHERE TRIGGER_SCHEMA = ? AND EVENT_OBJECT_TABLE = ?";
            schema = connection.getSchema() == null ? "PUBLIC" : connection.getSchema().toUpperCase(Locale.ROOT);
        } else {
            throw new BaselineException("UNSUPPORTED_DATABASE", "Baseline checks support MySQL and H2 tests only");
        }
        Integer count = jdbc.queryForObject(sql, Integer.class, schema, table);
        rejectIfTriggered(count);
    }

    private static void rejectIfTriggered(Integer count) {
        if (count != null && count > 0)
            throw new BaselineException("UNSUPPORTED_TRIGGER", "Allowlisted synchronized tables cannot have triggers");
    }

    private List<IndexShape> readJdbcIndexes(DatabaseMetaData metadata, String catalog, String schema, String table)
            throws SQLException {
        Map<String, IndexBuilder> indexes = new TreeMap<>();
        try (ResultSet rs = metadata.getIndexInfo(catalog, schema, table, false, false)) {
            while (rs.next()) {
                short type = rs.getShort("TYPE");
                if (type == DatabaseMetaData.tableIndexStatistic) continue;
                String name = rs.getString("INDEX_NAME");
                String column = rs.getString("COLUMN_NAME");
                if (name == null || column == null)
                    throw new BaselineException("UNSUPPORTED_INDEX", "Index metadata is incomplete or uses an expression");
                IndexBuilder index = indexes.computeIfAbsent(name, ignored -> new IndexBuilder(name,
                        !safeGetBoolean(rs, "NON_UNIQUE"), Integer.toString(type), "", "", "UNKNOWN"));
                index.columns().add(new IndexColumn(rs.getInt("ORDINAL_POSITION"), column,
                        rs.getString("ASC_OR_DESC"), -1, ""));
                String filter = rs.getString("FILTER_CONDITION");
                if (filter != null && !filter.isBlank()) index.filter(filter);
            }
        }
        return indexes.values().stream().map(IndexBuilder::build).toList();
    }

    private static boolean safeGetBoolean(ResultSet rs, String column) {
        try { return rs.getBoolean(column); }
        catch (SQLException e) { throw new BaselineException("BASELINE_READ_FAILED", "Could not read index uniqueness", e); }
    }

    private List<IndexShape> readMySqlIndexes(Connection connection, String table) throws SQLException {
        Map<String, IndexBuilder> indexes = new TreeMap<>();
        String sql = "SELECT INDEX_NAME, NON_UNIQUE, SEQ_IN_INDEX, COLUMN_NAME, COLLATION, SUB_PART, INDEX_TYPE, "
                + "COMMENT, INDEX_COMMENT, IS_VISIBLE, EXPRESSION FROM information_schema.STATISTICS "
                + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? ORDER BY INDEX_NAME, SEQ_IN_INDEX";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString("INDEX_NAME");
                    String column = rs.getString("COLUMN_NAME");
                    String expression = rs.getString("EXPRESSION");
                    if (name == null || column == null || (expression != null && !expression.isBlank()))
                        throw new BaselineException("UNSUPPORTED_INDEX", "Functional/expression indexes are not supported");
                IndexBuilder index = indexes.computeIfAbsent(name, ignored -> new IndexBuilder(name,
                        !rsUncheckedBoolean(rs, "NON_UNIQUE"), getUnchecked(rs, "INDEX_TYPE"),
                            getUnchecked(rs, "COMMENT"), getUnchecked(rs, "INDEX_COMMENT"), getUnchecked(rs, "IS_VISIBLE")));
                int prefix = rs.getInt("SUB_PART");
                if (rs.wasNull()) prefix = -1;
                    index.columns().add(new IndexColumn(rs.getInt("SEQ_IN_INDEX"), column, rs.getString("COLLATION"),
                        prefix, ""));
                }
            }
        }
        return indexes.values().stream().map(IndexBuilder::build).toList();
    }

    private static boolean rsUncheckedBoolean(ResultSet rs, String column) {
        try { return rs.getBoolean(column); }
        catch (SQLException e) { throw new BaselineException("BASELINE_READ_FAILED", "Could not read index metadata", e); }
    }

    private static String getUnchecked(ResultSet rs, String column) {
        try { return rs.getString(column); }
        catch (SQLException e) { throw new BaselineException("BASELINE_READ_FAILED", "Could not read index metadata", e); }
    }

    private List<CheckConstraint> readMySqlCheckConstraints(Connection connection, String table) throws SQLException {
        List<CheckConstraint> checks = new ArrayList<>();
        String sql = "SELECT tc.CONSTRAINT_NAME, cc.CHECK_CLAUSE, tc.ENFORCED "
                + "FROM information_schema.TABLE_CONSTRAINTS tc JOIN information_schema.CHECK_CONSTRAINTS cc "
                + "ON tc.CONSTRAINT_SCHEMA = cc.CONSTRAINT_SCHEMA AND tc.CONSTRAINT_NAME = cc.CONSTRAINT_NAME "
                + "WHERE tc.TABLE_SCHEMA = DATABASE() AND tc.TABLE_NAME = ? AND tc.CONSTRAINT_TYPE = 'CHECK' "
                + "ORDER BY tc.CONSTRAINT_NAME";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) checks.add(new CheckConstraint(rs.getString(1), rs.getString(2), rs.getString(3)));
            }
        }
        return List.copyOf(checks);
    }

    private List<CheckConstraint> readH2CheckConstraints(Connection connection, String schema, String table) throws SQLException {
        List<CheckConstraint> checks = new ArrayList<>();
        String sql = "SELECT tc.CONSTRAINT_NAME, cc.CHECK_CLAUSE FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS tc "
                + "JOIN INFORMATION_SCHEMA.CHECK_CONSTRAINTS cc ON tc.CONSTRAINT_CATALOG = cc.CONSTRAINT_CATALOG "
                + "AND tc.CONSTRAINT_SCHEMA = cc.CONSTRAINT_SCHEMA AND tc.CONSTRAINT_NAME = cc.CONSTRAINT_NAME "
                + "WHERE tc.TABLE_SCHEMA = ? AND tc.TABLE_NAME = ? AND tc.CONSTRAINT_TYPE = 'CHECK' ORDER BY tc.CONSTRAINT_NAME";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, schema == null ? "PUBLIC" : schema.toUpperCase(Locale.ROOT));
            ps.setString(2, table.toUpperCase(Locale.ROOT));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) checks.add(new CheckConstraint(rs.getString(1), rs.getString(2), "YES"));
            }
        }
        return List.copyOf(checks);
    }

    private String canonicalSchemaDescriptor(String table, String engine, String collation, String createOptions,
                                             String primaryKey, List<ColumnShape> columns, List<IndexShape> indexes,
                                             Map<String, List<String>> foreignKeys, List<CheckConstraint> checks) {
        List<String> fields = new ArrayList<>();
        fields.add("ANVIL-SCHEMA-DESCRIPTOR-V2");
        fields.add(table); fields.add(engine); fields.add(collation); fields.add(createOptions); fields.add(primaryKey);
        fields.add(Integer.toString(columns.size()));
        for (ColumnShape c : columns) {
            fields.add("COLUMN"); fields.add(c.name()); fields.add(c.typeName()); fields.add(Integer.toString(c.jdbcType()));
            fields.add(Integer.toString(c.size())); fields.add(Integer.toString(c.scale())); fields.add(Integer.toString(c.ordinal()));
            fields.add(Integer.toString(c.nullable())); fields.add(c.defaultValue()); fields.add(c.autoIncrement());
            fields.add(c.collation()); fields.add(c.extra()); fields.add(c.generationExpression());
        }
        fields.add(Integer.toString(indexes.size()));
        for (IndexShape index : indexes) {
            fields.add("INDEX"); fields.add(index.name()); fields.add(Boolean.toString(index.unique())); fields.add(index.type());
            fields.add(index.comment()); fields.add(index.indexComment()); fields.add(index.visible());
            fields.add(Integer.toString(index.columns().size()));
            for (IndexColumn c : index.columns()) {
                fields.add(Integer.toString(c.ordinal())); fields.add(c.name()); fields.add(c.direction());
                fields.add(Integer.toString(c.prefixLength())); fields.add(c.filter());
            }
        }
        fields.add(Integer.toString(foreignKeys.size()));
        foreignKeys.forEach((name, entries) -> { fields.add("FOREIGN_KEY"); fields.add(name); fields.add(Integer.toString(entries.size())); fields.addAll(entries); });
        fields.add(Integer.toString(checks.size()));
        for (CheckConstraint check : checks) {
            fields.add("CHECK"); fields.add(check.name()); fields.add(check.clause()); fields.add(check.enforced());
        }
        StringBuilder encoded = new StringBuilder();
        encoded.append(fields.size()).append('\n');
        for (String field : fields) {
            if (field == null) {
                encoded.append("-1:");
            } else {
                byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
                encoded.append(bytes.length).append(':').append(field);
            }
        }
        return encoded.toString();
    }

    private static String findTable(DatabaseMetaData metadata, String catalog, String schema, String requested) throws SQLException {
        try (ResultSet rs = metadata.getTables(catalog, schema, null, new String[] {"TABLE"})) {
            while (rs.next()) if (requested.equalsIgnoreCase(rs.getString("TABLE_NAME"))) return rs.getString("TABLE_NAME");
        }
        return null;
    }

    private static void requireSupportedColumn(ColumnShape column) {
        int type = column.jdbcType();
        boolean integer = type == Types.TINYINT || type == Types.SMALLINT || type == Types.INTEGER || type == Types.BIGINT;
        boolean text = type == Types.CHAR || type == Types.VARCHAR || type == Types.LONGVARCHAR
                || type == Types.NCHAR || type == Types.NVARCHAR || type == Types.LONGNVARCHAR;
        if (!integer && !text) throw new BaselineException("UNSUPPORTED_COLUMN_TYPE", "Synchronized tables require integer or text columns");
    }

    private static String canonicalValue(Object value, ColumnShape column) {
        if (value instanceof Number number) {
            try { return new BigDecimal(number.toString()).toBigIntegerExact().toString(); }
            catch (ArithmeticException | NumberFormatException e) {
                throw new BaselineException("UNSUPPORTED_COLUMN_VALUE", "Integer column contains a non-integer value", e);
            }
        }
        if (value instanceof String string) return string;
        if (value instanceof Character character) return character.toString();
        throw new BaselineException("UNSUPPORTED_COLUMN_VALUE", "A synchronized column value cannot be canonically encoded");
    }

    private String localHistoryError(AgentState local, BaselineManifest expected) {
        Long included = expected.frontier().get(local.peerId());
        if ((local.localSequence() == 0 && included != null && included > 0)
                || (local.localSequence() > 0 && (included == null || included != local.localSequence())))
            return "LOCAL_FRONTIER_IDENTITY_MISMATCH";
        for (Map.Entry<String, Long> applied : local.applied().entrySet()) {
            if (applied.getValue() > expected.frontier().getOrDefault(applied.getKey(), 0L))
                return "LOCAL_FRONTIER_AHEAD_OF_BASELINE";
        }
        return null;
    }

    private static void put(MessageDigest digest, String value) {
        byte[] bytes = (value == null ? "" : value).getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        digest.update(bytes);
    }

    private static MessageDigest sha256Digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException("SHA-256 is unavailable", e); }
    }

    private static String quote(String identifier) { return "`" + identifier.replace("`", "``") + "`"; }
    public record VerificationRequest(BaselineManifest manifest, String operatorApprovedBaselineId) {}
    public record VerificationResult(String status, String baselineId, String localSchemaHash, String localDataHash,
                                    boolean allowlistMatches, boolean schemaMatches, boolean dataMatches,
                                    boolean approvalAccepted, boolean installationImplemented, String localPeerId,
                                    long synchronizedScopeRows, long otherBusinessRows, boolean synchronizedScopeEmpty,
                                    boolean otherBusinessDataPresent, boolean anyBusinessDataPresent) {
        static VerificationResult failure(String status, String baselineId, String schemaHash, String dataHash,
                                          boolean tablesMatch, boolean approval) {
            return new VerificationResult(status, baselineId, schemaHash, dataHash, tablesMatch,
                    false, false, approval, false, null, 0, 0, true, false, false);
        }
    }
    private record AgentState(String peerId, long localSequence, long hlcPhysical, int hlcLogical,
                              Map<String, Long> applied, long uploadedThroughSequence) {}
    private record Fingerprint(List<String> tables, String schemaHash, String dataHash,
                               long synchronizedRows, long otherBusinessRows) {}
    private record TableShape(String name, String primaryKey, List<ColumnShape> columns, String descriptor) {}
    private record ColumnShape(String name, int jdbcType, String typeName, int size, int scale, int nullable,
                               String defaultValue, String autoIncrement, int ordinal, String collation,
                               String extra, String generationExpression) {
    }
    private record ColumnDetails(String collation, String extra, String generationExpression) {}
    private record KeyColumn(int sequence, String column) {}
    private record IndexColumn(int ordinal, String name, String direction, int prefixLength, String filter) {}
    private record IndexShape(String name, boolean unique, String type, String comment, String indexComment,
                             String visible, List<IndexColumn> columns) {}
    private record CheckConstraint(String name, String clause, String enforced) {}

    private static final class IndexBuilder {
        private final String name;
        private final boolean unique;
        private final String type;
        private final String comment;
        private final String indexComment;
        private final String visible;
        private final List<IndexColumn> columns = new ArrayList<>();
        private String filter = "";
        IndexBuilder(String name, boolean unique, String type, String comment, String indexComment, String visible) {
            this.name = name; this.unique = unique; this.type = type; this.comment = comment;
            this.indexComment = indexComment; this.visible = visible;
        }
        List<IndexColumn> columns() { return columns; }
        void filter(String value) { filter = value; }
        IndexShape build() {
            List<IndexColumn> ordered = columns.stream().sorted(Comparator.comparingInt(IndexColumn::ordinal))
                    .map(c -> new IndexColumn(c.ordinal(), c.name(), c.direction(), c.prefixLength(), filter)).toList();
            return new IndexShape(name, unique, type, comment, indexComment, visible, ordered);
        }
    }

    public static final class BaselineException extends RuntimeException {
        private final String code;
        BaselineException(String code, String message) { super(message); this.code = code; }
        BaselineException(String code, String message, Throwable cause) { super(message, cause); this.code = code; }
        public String code() { return code; }
    }
}
