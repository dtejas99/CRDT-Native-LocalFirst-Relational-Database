package com.anvil.agent;

import java.util.UUID;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class PeerMetadataRepository {
    private final JdbcTemplate jdbc;
    private volatile boolean initialized;

    public PeerMetadataRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Creates metadata lazily so the HTTP agent can still start while MySQL is down. */
    public synchronized void ensureInitialized() {
        if (initialized) return;
        AnvilMetadataSchema.ensure(jdbc);
        try {
            Integer rows = jdbc.queryForObject("SELECT COUNT(*) FROM __anvil_peer_state WHERE singleton_id = 1", Integer.class);
            if (rows == null || rows == 0) {
                jdbc.update("INSERT INTO __anvil_peer_state (singleton_id, peer_id, next_sequence, hlc_physical, hlc_logical, schema_epoch) VALUES (1, ?, 1, 0, 0, 0)",
                        UUID.randomUUID().toString());
            }
        } catch (DataAccessException e) {
            throw new MetadataInitializationException("Initialize __anvil_peer_state identity failed", e);
        }
        initialized = true;
    }

    public PersistentPeerState lockForUpdate() {
        return jdbc.queryForObject("SELECT peer_id, next_sequence, hlc_physical, hlc_logical, schema_epoch "
                        + "FROM __anvil_peer_state WHERE singleton_id = 1 FOR UPDATE",
                (rs, row) -> new PersistentPeerState(rs.getString("peer_id"), rs.getLong("next_sequence"),
                        rs.getLong("hlc_physical"), rs.getInt("hlc_logical"), rs.getLong("schema_epoch")));
    }

    public PersistentPeerState read() {
        ensureInitialized();
        return jdbc.queryForObject("SELECT peer_id, next_sequence, hlc_physical, hlc_logical, schema_epoch "
                        + "FROM __anvil_peer_state WHERE singleton_id = 1",
                (rs, row) -> new PersistentPeerState(rs.getString("peer_id"), rs.getLong("next_sequence"),
                        rs.getLong("hlc_physical"), rs.getInt("hlc_logical"), rs.getLong("schema_epoch")));
    }

    /** Returns knowledge accepted by the future inbound-apply path, never data merely staged from the relay. */
    public Map<String, Long> readAppliedWatermarks(String localPeerId) {
        ensureInitialized();
        Map<String, Long> result = new TreeMap<>();
        jdbc.query("SELECT origin_peer_id, last_sequence FROM __anvil_apply_watermark ORDER BY origin_peer_id",
                (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
                    String origin = rs.getString(1);
                    if (!origin.equals(localPeerId)) result.put(origin, rs.getLong(2));
                });
        return result;
    }

    public void update(PersistentPeerState state) {
        int changed = jdbc.update("UPDATE __anvil_peer_state SET next_sequence = ?, hlc_physical = ?, "
                        + "hlc_logical = ?, schema_epoch = ? WHERE singleton_id = 1",
                state.nextSequence(), state.hlcPhysical(), state.hlcLogical(), state.schemaEpoch());
        if (changed != 1) throw new IllegalStateException("ANVIL peer metadata row is missing");
    }

    public TransactionReceipt findByRequestId(String requestId, String requestHash) {
        try {
            TransactionReceipt stored = jdbc.queryForObject("SELECT transaction_id, peer_id, first_sequence, "
                            + "event_count, hlc_physical, hlc_logical, request_hash FROM __anvil_transactions WHERE request_id = ?",
                    (rs, row) -> new TransactionReceipt(rs.getString("transaction_id"), rs.getString("peer_id"),
                            rs.getLong("first_sequence"), rs.getInt("event_count"), rs.getLong("hlc_physical"),
                            rs.getInt("hlc_logical"), true, rs.getString("request_hash")), requestId);
            if (!stored.requestHash().equals(requestHash)) {
                throw new IllegalArgumentException("requestId was already committed with a different event payload");
            }
            return stored;
        } catch (EmptyResultDataAccessException e) {
            return null;
        }
    }
}
