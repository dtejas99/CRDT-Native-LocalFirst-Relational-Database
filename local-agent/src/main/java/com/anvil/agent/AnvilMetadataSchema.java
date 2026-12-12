package com.anvil.agent;

import java.sql.SQLException;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/** Idempotent bootstrap for ANVIL's private, database-scoped metadata tables. */
final class AnvilMetadataSchema {
    private AnvilMetadataSchema() {}

    static void ensure(JdbcTemplate jdbc) {
        create(jdbc, "__anvil_peer_state", """
                CREATE TABLE IF NOT EXISTS __anvil_peer_state (
                  singleton_id SMALLINT NOT NULL PRIMARY KEY,
                  peer_id VARCHAR(36) NOT NULL,
                  next_sequence BIGINT NOT NULL,
                  hlc_physical BIGINT NOT NULL,
                  hlc_logical INTEGER NOT NULL,
                  schema_epoch BIGINT NOT NULL,
                  CONSTRAINT uq_anvil_peer_id UNIQUE (peer_id),
                  CONSTRAINT ck_anvil_peer_singleton CHECK (singleton_id = 1),
                  CONSTRAINT ck_anvil_next_sequence CHECK (next_sequence >= 1),
                  CONSTRAINT ck_anvil_hlc_logical CHECK (hlc_logical >= 0)
                ) ENGINE=InnoDB
                """);
        create(jdbc, "__anvil_transactions", """
                CREATE TABLE IF NOT EXISTS __anvil_transactions (
                  transaction_id VARCHAR(36) NOT NULL PRIMARY KEY,
                  request_id VARCHAR(128) NOT NULL,
                  request_hash CHAR(64) NOT NULL,
                  peer_id VARCHAR(36) NOT NULL,
                  first_sequence BIGINT NOT NULL,
                  event_count INTEGER NOT NULL,
                  hlc_physical BIGINT NOT NULL,
                  hlc_logical INTEGER NOT NULL,
                  causal_context_json LONGTEXT NOT NULL,
                  CONSTRAINT uq_anvil_request_id UNIQUE (request_id),
                  CONSTRAINT ck_anvil_event_count CHECK (event_count > 0)
                ) ENGINE=InnoDB
                """);
        create(jdbc, "__anvil_outbox", """
                CREATE TABLE IF NOT EXISTS __anvil_outbox (
                  event_id VARCHAR(36) NOT NULL PRIMARY KEY,
                  transaction_id VARCHAR(36) NOT NULL,
                  peer_id VARCHAR(36) NOT NULL,
                  peer_sequence BIGINT NOT NULL,
                  transaction_ordinal INTEGER NOT NULL,
                  transaction_event_count INTEGER NOT NULL,
                  payload_version SMALLINT NOT NULL,
                  payload_json LONGTEXT NOT NULL,
                  created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
                  CONSTRAINT uq_anvil_peer_sequence UNIQUE (peer_id, peer_sequence),
                  CONSTRAINT uq_anvil_tx_ordinal UNIQUE (transaction_id, transaction_ordinal),
                  CONSTRAINT ck_anvil_tx_ordinal CHECK (transaction_ordinal >= 0),
                  CONSTRAINT ck_anvil_tx_count CHECK (transaction_event_count > 0),
                  CONSTRAINT ck_anvil_payload_version CHECK (payload_version > 0),
                  INDEX idx_anvil_outbox_peer_created (peer_id, created_at)
                ) ENGINE=InnoDB
                """);
        create(jdbc, "__anvil_sync_state", """
                CREATE TABLE IF NOT EXISTS __anvil_sync_state (
                  singleton_id SMALLINT NOT NULL PRIMARY KEY,
                  uploaded_through_sequence BIGINT NOT NULL DEFAULT 0,
                  last_push_at TIMESTAMP(6) NULL,
                  last_push_status VARCHAR(24) NOT NULL DEFAULT 'NEVER',
                  last_push_error VARCHAR(512) NULL,
                  last_pull_at TIMESTAMP(6) NULL,
                  last_pull_status VARCHAR(24) NOT NULL DEFAULT 'NEVER',
                  last_pull_error VARCHAR(512) NULL,
                  CONSTRAINT ck_anvil_sync_singleton CHECK (singleton_id = 1),
                  CONSTRAINT ck_anvil_uploaded_sequence CHECK (uploaded_through_sequence >= 0)
                ) ENGINE=InnoDB
                """);
        create(jdbc, "__anvil_sync_watermark", """
                CREATE TABLE IF NOT EXISTS __anvil_sync_watermark (
                  origin_peer_id VARCHAR(36) NOT NULL PRIMARY KEY,
                  last_sequence BIGINT NOT NULL DEFAULT 0,
                  updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
                  CONSTRAINT ck_anvil_watermark_sequence CHECK (last_sequence >= 0)
                ) ENGINE=InnoDB
                """);
        create(jdbc, "__anvil_apply_watermark", """
                CREATE TABLE IF NOT EXISTS __anvil_apply_watermark (
                  origin_peer_id VARCHAR(36) NOT NULL PRIMARY KEY,
                  last_sequence BIGINT NOT NULL DEFAULT 0,
                  updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
                  CONSTRAINT ck_anvil_apply_watermark_sequence CHECK (last_sequence >= 0)
                ) ENGINE=InnoDB
                """);
        create(jdbc, "__anvil_inbox_transactions", """
                CREATE TABLE IF NOT EXISTS __anvil_inbox_transactions (
                  transaction_id VARCHAR(36) NOT NULL PRIMARY KEY,
                  peer_id VARCHAR(36) NOT NULL,
                  first_sequence BIGINT NOT NULL,
                  event_count INTEGER NOT NULL,
                  hlc_physical BIGINT NOT NULL,
                  hlc_logical INTEGER NOT NULL,
                  payload_hash CHAR(64) NOT NULL,
                  received_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
                  CONSTRAINT uq_anvil_inbox_tx_first_seq UNIQUE (peer_id, first_sequence),
                  CONSTRAINT ck_anvil_inbox_tx_count CHECK (event_count > 0)
                ) ENGINE=InnoDB
                """);
        create(jdbc, "__anvil_inbox_events", """
                CREATE TABLE IF NOT EXISTS __anvil_inbox_events (
                  event_id VARCHAR(36) NOT NULL PRIMARY KEY,
                  peer_id VARCHAR(36) NOT NULL,
                  peer_sequence BIGINT NOT NULL,
                  transaction_id VARCHAR(36) NOT NULL,
                  transaction_ordinal INTEGER NOT NULL,
                  transaction_event_count INTEGER NOT NULL,
                  payload_version SMALLINT NOT NULL,
                  payload_json LONGTEXT NOT NULL,
                  CONSTRAINT uq_anvil_inbox_peer_sequence UNIQUE (peer_id, peer_sequence),
                  CONSTRAINT uq_anvil_inbox_tx_ordinal UNIQUE (transaction_id, transaction_ordinal),
                  CONSTRAINT ck_anvil_inbox_event_ordinal CHECK (transaction_ordinal >= 0),
                  CONSTRAINT ck_anvil_inbox_event_count CHECK (transaction_event_count > 0)
                ) ENGINE=InnoDB
                """);
    }

    private static void create(JdbcTemplate jdbc, String table, String ddl) {
        try {
            jdbc.execute(ddl);
        } catch (DataAccessException e) {
            Throwable root = NestedExceptionUtils.getMostSpecificCause(e);
            if (root instanceof SQLException sql) {
                throw new MetadataInitializationException("CREATE TABLE " + table + " failed (SQLState="
                        + sql.getSQLState() + ", vendorCode=" + sql.getErrorCode() + ")", e);
            }
            throw new MetadataInitializationException("CREATE TABLE " + table + " failed ("
                    + root.getClass().getSimpleName() + ")", e);
        }
    }
}
