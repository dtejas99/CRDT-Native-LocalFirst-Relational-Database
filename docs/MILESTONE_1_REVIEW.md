# Milestone 1 Local Agent review

Review date: 2026-12-10

## Summary

The new `local-agent/` is a separate Spring Boot 3.3.5 / Java 17 application using Spring JDBC, HikariCP, and MySQL Connector/J. It is not wired into the dashboard or simulator. The existing simulator still owns its separate in-memory `Cluster` and remains on port 8080; the Local Agent is configured for port 8091 and loopback only.

Milestone 1 is a development foundation, not production-ready. Manual testing against the user's actual local MySQL Server has verified connection, basic SQL operations, and recovery after MySQL restart. This does not verify invalid credentials, all constraint/error cases, or production security.

## What is working

- The application compiles and starts without a MySQL server. I ran `mvn spring-boot:run`; Spring Boot reported Tomcat started on port 8091. This confirms startup does not require an initial successful connection.
- `server.address=127.0.0.1` pins the embedded web server to IPv4 loopback. It does not listen on a LAN/public interface by default.
- MySQL URL, username, password, agent port, and allowed dashboard origin are configurable with environment variables. No credential is included in response DTOs.
- SQL is executed against the configured `DataSource`, with a connection-local transaction attempt and rollback on a statement exception. MySQL implicitly commits some DDL, so this must not be understood as atomic rollback for every statement.
- The table-list endpoint uses JDBC metadata scoped to the active catalog/schema, sorts names, and hides the reserved `__anvil_` prefix.
- The CORS configuration allows one explicitly configured dashboard origin, GET/POST/OPTIONS, and the `Content-Type` header. Deployment documentation explains the origin setting and that CORS is not authentication.
- Changes made in this review: `/peer/status` now probes the database instead of always saying `UP`; it reports only generic `CONNECTED`, `AUTHENTICATION_FAILED`, or `UNAVAILABLE` database status. SQL and table-list errors no longer return raw JDBC exception text or connection details. The development GRANT example no longer gives `ALTER`/`DROP` privileges by default.

## Automated tests: H2 and mocks only

`mvn test` in `local-agent/` passes 4 tests:

- H2 in-memory tests execute CREATE TABLE, INSERT, SELECT and JDBC table listing, and verify the reserved table prefix is hidden. These tests validate controller/JDBC behavior against H2, **not MySQL compatibility**. UPDATE and DELETE have not been exercised by these tests.
- A mocked `DataSource` returns SQLState `28000` to verify generic authentication-failure status without exposing the mocked error string. This does **not** prove MySQL credential rejection behavior.
- H2 invalid SQL verifies a generic API error and no JDBC/credential details in its response reason.

These automated tests still run against H2 and mocks. They do not substitute for the manual MySQL tests below. They do not cover invalid MySQL credentials, MySQL constraint errors, MySQL rollback semantics, browser CORS, or a repeatable MySQL integration suite. During the earlier sandbox review, the process started without MySQL, but that sandbox denied its subsequent loopback HTTP request.

## Real MySQL results

The following were manually verified by the user against their actual local MySQL Server (not by the automated H2/mock suite):

- MySQL Server was running, and the `anvil_db` database was created.
- A restricted `anvil_user` was created with database-level permissions.
- Environment variables were configured and the Local Agent started on port 8091.
- The status endpoint reported database `CONNECTED`.
- `CREATE TABLE` and `INSERT` succeeded.
- `SELECT`, `UPDATE`, and `DELETE` succeeded.
- Stopping MySQL caused the running agent to report `UNAVAILABLE` and `DEGRADED`.
- Restarting MySQL restored `CONNECTED` and `UP` without restarting the agent.

The user's verification did not report testing invalid credentials, table listing, MySQL constraint errors, or exact SQL error redaction. Those remain unverified against MySQL. These results are manual verification; there is not yet an automated MySQL integration test suite.

## Bugs and security concerns

1. **Raw SQL is unrestricted within the configured database account.** `Statement.execute` accepts caller-provided SQL and there is no SQL verb allowlist or ANVIL parser validation. A caller can potentially issue additional DDL or administrative/read statements permitted by the MySQL account. This is intentionally an SQL console endpoint, but it must use a narrowly scoped account and must not be presented as a safe multi-user SQL gateway. The sample grant is scoped to `anvil_db` and omits ALTER/DROP, though the account can still create tables and execute its allowed DML.
2. **Loopback binding and CORS are not local API authentication.** Any local process can call the API. CORS only constrains browser-origin access; it does not constrain curl, malware, or other local applications. Before using the agent as a meaningful security boundary or connecting a deployed dashboard, add an authenticated local pairing/token design and CSRF/rebinding review. Do not expose the bind address or port outside the machine.
3. **MySQL TLS is disabled in the documented default URL.** That is appropriate only for a server on the same trusted laptop loopback. A remote MySQL URL must use verified TLS; do not reuse `useSSL=false` remotely.
4. **Transaction guarantees are limited by MySQL semantics and unrestricted SQL.** MySQL DDL commonly commits implicitly; statements such as transaction-control commands may alter the connection transaction. The current “transaction attempt” does not promise atomic multi-statement work or rollback of DDL. One API call should be one supported statement; the Connector/J default disallows multi-query mode, but this has not been verified against MySQL here.
5. **The Phase 1 metadata/outbox foundation is now present, but user writes are not captured.** The agent lazily creates `__anvil_peer_state`, `__anvil_transactions`, and `__anvil_outbox`; the new transaction service is not called by `/local/api/sql/execute`. The reserved-name filter itself remains only a name guard. Local SQL writes generate no CRDT events and are not synchronized.
6. **The table API lists table names only.** There is no table-row/detail endpoint yet. Database connectivity is checked on the status request rather than continuously monitored.
7. **Agent-level access control and rate/size limits are absent.** Large query results can consume memory, and SQL requests have no explicit maximum body or result size.

## Required fixes before Milestone 2

- Before Milestone 2, extend real-MySQL integration coverage for invalid credentials, table listing, constraint failures, and error redaction. The user has manually verified valid connection, stopped/restarted MySQL recovery, and CREATE/INSERT/SELECT/UPDATE/DELETE.
- Decide and implement the supported SQL boundary (restricted verbs/grammar or explicit raw SQL with documented privilege model) before dashboard integration. Do not claim arbitrary SQL synchronization.
- Implement and threat-review local API authentication/pairing before connecting a remotely hosted dashboard. Retain loopback binding and exact-origin CORS; do not treat CORS as authorization.
- Add bounded request/result sizes and an explicit API error DTO/status policy. Verify SQLState mapping and sanitization using MySQL Connector/J errors.
- Integrate the new outbox transaction service with a structured write path before claiming persistent event capture. Metadata table creation against the real MySQL database, DDL recovery, and outbox restart behavior still need verification.
- Validate the database URL policy: local-only default; require verified TLS if remote database endpoints are ever allowed.
- Add tests for UPDATE, DELETE, constraint violations, database unavailable, authentication rejected, table metadata and HTTP/CORS behavior against real MySQL (a disposable MySQL instance is suitable for automated integration tests).

The central service in the planned architecture must remain a coordination/relay service. Each laptop's Local Agent is the intended owner of SQL execution against that laptop's independent local MySQL. Nothing in this Milestone 1 implementation introduces a central database or changes the in-memory simulator into an authority.

## Exact local run commands

1. Install and start MySQL Server 8.x locally. In an administrator SQL session:

```sql
CREATE DATABASE anvil_db;
CREATE USER 'anvil_user'@'localhost' IDENTIFIED BY 'replace-with-a-strong-password';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, INDEX, REFERENCES ON anvil_db.* TO 'anvil_user'@'localhost';
```

2. In PowerShell, from the repository root:

```powershell
Set-Location .\local-agent
$env:ANVIL_MYSQL_URL = 'jdbc:mysql://127.0.0.1:3306/anvil_db?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC'
$env:ANVIL_MYSQL_USER = 'anvil_user'
$env:ANVIL_MYSQL_PASSWORD = 'your-local-password'
$env:ANVIL_AGENT_PORT = '8091'
$env:ANVIL_DASHBOARD_ORIGIN = 'http://localhost:5173'
mvn test
mvn spring-boot:run
```

3. In a second PowerShell window, check status and execute a query:

```powershell
Invoke-RestMethod http://127.0.0.1:8091/local/api/peer/status
Invoke-RestMethod -Method Post -Uri http://127.0.0.1:8091/local/api/sql/execute -ContentType 'application/json' -Body '{"sql":"SELECT 1"}'
Invoke-RestMethod http://127.0.0.1:8091/local/api/database/tables
```

For a deployed dashboard, set `ANVIL_DASHBOARD_ORIGIN` to its exact HTTPS origin. The agent still runs on each user's laptop and listens only on that laptop's loopback interface; a remote dashboard must call that laptop's localhost agent in the user's browser.
