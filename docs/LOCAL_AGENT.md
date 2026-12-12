# ANVIL Local Agent — Milestone 2 Phase 2 (Local Capture MVP)

The Local Agent is a separate Spring Boot process for the laptop's local MySQL database. It binds to `127.0.0.1` and keeps MySQL credentials in its environment. The existing simulator remains available on port 8080; the Local Agent listens on 8091.

## MySQL setup

Install and start MySQL Server 8.x on each laptop. In a MySQL administrator session, create an independent database and least-privilege agent account (choose a strong local password):

```sql
CREATE DATABASE anvil_local;
CREATE USER 'anvil'@'localhost' IDENTIFIED BY 'replace-with-a-strong-password';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, INDEX, REFERENCES ON anvil_local.* TO 'anvil'@'localhost';
```

This is a local development grant; production should grant only the privileges needed by the chosen schema and migration process.

## Run the agent

From `local-agent/`, configure environment variables and run:

```powershell
$env:ANVIL_MYSQL_URL = 'jdbc:mysql://127.0.0.1:3306/anvil_local?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC'
$env:ANVIL_MYSQL_USER = 'anvil'
$env:ANVIL_MYSQL_PASSWORD = 'your-local-password'
$env:ANVIL_AGENT_PORT = '8091'
$env:ANVIL_DASHBOARD_ORIGIN = 'http://localhost:5173'
mvn spring-boot:run
```

Check `http://127.0.0.1:8091/local/api/peer/status`. It reports MySQL connectivity and lazily initializes ANVIL's private metadata tables. Metadata initialization retries on the next status request after a failure. The metadata tables are database-scoped and do not require REFERENCES or global privileges.

The SQL endpoint now permits read-only `SELECT` and a restricted synchronizable DML grammar. Example PowerShell calls:

```powershell
Invoke-RestMethod -Method Post http://127.0.0.1:8091/local/api/sql/execute -ContentType 'application/json' -Body '{"sql":"INSERT INTO notes (id, body) VALUES (1, ''hello'')","requestId":"demo-insert-1"}'
Invoke-RestMethod -Method Post http://127.0.0.1:8091/local/api/sql/execute -ContentType 'application/json' -Body '{"sql":"UPDATE notes SET body = ''updated'' WHERE id = 1","requestId":"demo-update-1"}'
Invoke-RestMethod -Method Post http://127.0.0.1:8091/local/api/sql/execute -ContentType 'application/json' -Body '{"sql":"DELETE FROM notes WHERE id = 1","requestId":"demo-delete-1"}'
```

Write requests must use a caller-stable `requestId` to get idempotent replay behavior. Supported writes are one `INSERT ... (explicit columns) VALUES (...)` (including up to 500 value rows), one `UPDATE ... SET literal assignments WHERE equality/IS NULL conditions joined by AND`, or one `DELETE ... WHERE ...` in the same condition grammar. Tables need one primary-key column and must use InnoDB. Identifiers are unquoted simple names; values are literal strings, numbers, booleans, or NULL. A write may affect at most 500 rows. Unsupported SQL, transaction commands, DDL, composite keys, trigger-bearing tables, and deletes/updates that can affect referenced foreign-key keys are rejected. The endpoint does not support schema migration yet. Create supported tables directly in MySQL for now.

Each affected row produces an outbox payload with before/after images, operation, primary key, local schema fingerprint, origin, event ID, peer sequence, transaction envelope, and transaction HLC metadata. The SQL write, peer sequence/HLC change, transaction record, and row events use one Spring-managed JDBC transaction. Empty UPDATE/DELETE results create no event and consume no sequence. The Local Agent does not synchronize or apply these events remotely.

The dashboard is not switched to this agent in Milestone 1. The deployed dashboard must configure its own exact origin in `ANVIL_DASHBOARD_ORIGIN` for browser CORS. CORS is a browser policy, not authentication; any local process can call the loopback HTTP API. The agent binds only to loopback, so another laptop cannot reach it over the LAN. SQL is sent as raw SQL and runs with the configured MySQL account's privileges. Keep that account scoped to `anvil_local`; do not use a MySQL administrator account. SQL errors return a generic explanation and SQLState, not JDBC exception messages or credentials.

## Current boundary

Automated Local Agent tests use H2 in MySQL compatibility mode; they do not prove real-MySQL behavior for the new SQL capture path. Before relying on capture against the user's MySQL server, manually test multi-row INSERT/UPDATE/DELETE, outbox before/after JSON, duplicate `requestId`, a failing constraint rollback, and MySQL stop/restart. The existing Phase 1 manual connectivity verification is documented separately in `MILESTONE_1_REVIEW.md` and is not a Phase 2 MySQL test.

### Manual MySQL capture verification

Run these against the same database used by the Local Agent. Create this test table in Workbench (DDL through the agent is intentionally rejected):

```sql
CREATE TABLE capture_demo (
  id INT NOT NULL PRIMARY KEY,
  label VARCHAR(80) NOT NULL,
  state VARCHAR(20) NOT NULL
) ENGINE=InnoDB;
```

Then use the running agent (each distinct operation needs a unique stable request ID):

```powershell
$base = 'http://127.0.0.1:8091/local/api/sql/execute'
Invoke-RestMethod -Method Post $base -ContentType 'application/json' -Body '{"sql":"INSERT INTO capture_demo (id, label, state) VALUES (1, ''one'', ''new''), (2, ''two'', ''new'')","requestId":"capture-demo-insert-1"}'
# Repeat that exact request once: response should say alreadyCommitted=true and add no outbox rows.
Invoke-RestMethod -Method Post $base -ContentType 'application/json' -Body '{"sql":"UPDATE capture_demo SET state = ''ready'' WHERE state = ''new''","requestId":"capture-demo-update-1"}'
Invoke-RestMethod -Method Post $base -ContentType 'application/json' -Body '{"sql":"DELETE FROM capture_demo WHERE state = ''ready'' AND id = 2","requestId":"capture-demo-delete-1"}'
```

In Workbench, confirm the two INSERT, two UPDATE, and one DELETE outbox payloads and contiguous sequences:

```sql
SELECT peer_sequence, transaction_id, transaction_ordinal, transaction_event_count,
       payload_version, JSON_PRETTY(payload_json)
FROM __anvil_outbox ORDER BY peer_sequence;
```

To check rollback, record `next_sequence` and outbox count, then submit an INSERT VALUES batch containing one new ID followed by an already-used ID. It must fail; confirm the new row is absent and both metadata values are unchanged. Finally stop MySQL and check the status endpoint reports unavailable/degraded, restart MySQL, and verify it reconnects without restarting the agent. This checklist has not been run as part of the automated H2 test result.

This is local capture only: there is no binlog CDC, trigger capture, inbox, remote event exchange, peer registration, conflict resolution integration, schema migration protocol, or multi-laptop convergence. Workbench/direct SQL writes bypass capture. The dashboard and existing in-memory CRDT simulator remain separate and unchanged. CORS is not authentication; any local process can call the loopback HTTP API, so do not expose the agent beyond loopback or treat it as a production security boundary.
