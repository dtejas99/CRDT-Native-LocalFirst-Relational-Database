package com.anvil.backend.sync;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Creates only relay metadata tables in the central server's private H2 database. */
@Component
public class RelaySchemaInitializer implements InitializingBean {
    private final JdbcTemplate jdbc;

    public RelaySchemaInitializer(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Override
    public void afterPropertiesSet() {
        ensure(jdbc);
    }

    static void ensure(JdbcTemplate jdbc) {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS relay_peer (
                  peer_id VARCHAR(36) PRIMARY KEY,
                  token_hash CHAR(64) NOT NULL UNIQUE,
                  last_sequence BIGINT NOT NULL DEFAULT 0 CHECK (last_sequence >= 0),
                  registered_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS relay_txn (
                  transaction_id VARCHAR(36) PRIMARY KEY,
                  peer_id VARCHAR(36) NOT NULL,
                  first_sequence BIGINT NOT NULL,
                  event_count INTEGER NOT NULL CHECK (event_count > 0),
                  hlc_physical BIGINT NOT NULL,
                  hlc_logical INTEGER NOT NULL CHECK (hlc_logical >= 0),
                  payload_hash CHAR(64) NOT NULL,
                  received_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  CONSTRAINT uq_relay_tx_first_seq UNIQUE (peer_id, first_sequence),
                  CONSTRAINT fk_relay_tx_peer FOREIGN KEY (peer_id) REFERENCES relay_peer(peer_id)
                )
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS relay_event (
                  event_id VARCHAR(36) PRIMARY KEY,
                  peer_id VARCHAR(36) NOT NULL,
                  peer_sequence BIGINT NOT NULL,
                  transaction_id VARCHAR(36) NOT NULL,
                  transaction_ordinal INTEGER NOT NULL CHECK (transaction_ordinal >= 0),
                  transaction_event_count INTEGER NOT NULL CHECK (transaction_event_count > 0),
                  payload_version SMALLINT NOT NULL CHECK (payload_version > 0),
                  payload_json CLOB NOT NULL,
                  payload_hash CHAR(64) NOT NULL,
                  CONSTRAINT uq_relay_event_peer_seq UNIQUE (peer_id, peer_sequence),
                  CONSTRAINT uq_relay_event_ordinal UNIQUE (transaction_id, transaction_ordinal),
                  CONSTRAINT fk_relay_event_tx FOREIGN KEY (transaction_id) REFERENCES relay_txn(transaction_id)
                )
                """);
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_relay_tx_download ON relay_txn (hlc_physical, hlc_logical, peer_id, first_sequence)");
    }
}
