# Milestone 2 — MySQL change capture design

**Status: Phase 1 foundation implemented; change capture and synchronization remain unimplemented.** The implementation adds local metadata tables, persistent peer state, and a transactional outbox storage service. It does not connect raw SQL requests to the outbox, add an inbox, or exchange events. The remaining sections specify the intended capture design and invariants; unimplemented decisions remain design constraints.

## Current baseline

The Local Agent's `/local/api/sql/execute` still accepts raw SQL and executes it with JDBC `Statement.execute`. It is not connected to the new outbox service: no event is generated from those SQL writes. For each request it obtains a connection, calls `setAutoCommit(false)`, executes one statement, then calls `commit`; on an exception it attempts `rollback`. MySQL DDL can implicitly commit, and unrestricted caller SQL can contain transaction-control statements. Therefore this wrapper is not a general atomic transaction guarantee.

Phase 1 adds `__anvil_peer_state`, `__anvil_transactions`, and `__anvil_outbox`, created lazily by the status endpoint or outbox service in the configured database. It stores a persistent UUID peer identity, next peer sequence, HLC state, versioned JSON outbox records, request idempotency hashes, and transaction grouping. `OutboxTransactionService` uses Spring's `TransactionTemplate` and a locked peer-state row so its caller's local work, sequence/HLC update, transaction record, and event rows share one JDBC transaction. This is a foundation API only; there is no current production caller for user SQL mutations.

The existing ANVIL engine has a useful model to adapt: `SqlPlanner` expands supported INSERT/UPDATE/DELETE writes to row-level drafts (multi-row writes produce multiple drafts); `Peer` assigns each operation a per-peer contiguous sequence, HLC, and causal version-vector context; `OperationLog` uses `(peerId, seq)` identity and a G-Set-like union; `OperationApplier` replays INSERT/UPDATE/DELETE/CREATE_TABLE deterministically and validates PK/UNIQUE/FK/NOT NULL constraints. That engine is in-memory and has only a single-column PK and a narrower schema/SQL model than MySQL. Its operation IDs, HLCs, and replay behavior cannot be assumed to exist for MySQL writes until an adapter and durable local clock/log are designed.

## Recommendation

### Use a restricted, agent-managed write API with a transactional outbox as the canonical Milestone 2 path

For this academic project, make the Local Agent the only supported path for **synchronizable** writes. Replace raw mutating SQL with structured CRUD requests (or a deliberately parsed, allowlisted SQL subset that the agent converts to structured operations). The agent should use a single JDBC transaction to:

1. Validate and execute a supported row mutation on the local InnoDB table.
2. Read the resulting row image / affected primary keys.
3. Insert one durable event per affected row into an ANVIL outbox in the same transaction.
4. Commit both the user mutation and its outbox rows together.

On any failure before commit, roll back both. A background publisher may later deliver committed outbox entries; upload failure must leave the local rows and outbox entries intact. The receiver must persist inbox/applied-event identity before acknowledging and make event replay idempotent.

This fits the existing row-level operation model, gives the agent a well-defined transaction ID and origin, and avoids requiring each laptop's owner to change MySQL server-wide binlog configuration or grant replication privileges. It also makes the supported types, primary-key shape, and CRDT compatibility explicit. Keep SELECT separate. Restrict schema changes to a controlled agent migration path; initially support only schema operations that can be represented safely by ANVIL, and reject unsupported ALTERs rather than pretending they synchronize.

**Direct Workbench writes are outside this recommended capture boundary.** Workbench may inspect the database, but writes made outside the Local Agent will not get the agent-managed transaction/outbox guarantee. For the academic demo, document this and either make the database read-only for manual Workbench use or require all demo writes to go through the agent. If transparent capture of arbitrary Workbench/other-client writes is a hard requirement, prefer binlog CDC (described below) as a later design choice; triggers alone have important gaps.

## Approach comparison

| Concern | MySQL triggers + outbox | Binary log CDC | Structured Local Agent CRUD + outbox |
|---|---|---|---|
| INSERT / UPDATE / DELETE | `AFTER` row triggers can write OLD/NEW row images. Multi-row DML fires per row, naturally yielding row-level records. Trigger must be generated/maintained for each table and column. | With row-based logging, MySQL logs row effects; a CDC reader decodes write/update/delete row events. It can observe changes from the agent and direct SQL clients. | Agent knows the requested operation, affected rows, and normalized values. Multi-row requests expand to one event per row under one transaction ID. This is closest to `SqlPlanner`'s row drafts. |
| Transaction and rollback | Trigger inserts participate in the triggering InnoDB transaction. DML and outbox rows commit or roll back together. A trigger cannot directly identify a portable MySQL transaction ID for the application event; agent-set session variables can provide a transaction ID only for managed connections. | Binlog is emitted for committed transactions; the reader sees transaction boundaries and can checkpoint a GTID/binlog coordinate after durable processing. Need careful offset commit ordering and retention recovery. | Strongest explicit coupling: agent owns the JDBC transaction and inserts outbox rows before its commit. Do not allow arbitrary `COMMIT`, `ROLLBACK`, `SET autocommit`, or multi-statement SQL to escape that wrapper. MySQL DDL implicit commits remain a separate schema-migration case. |
| Foreign-key cascades | Important hole: MySQL documents that cascaded FK actions do not activate triggers by default. A parent-delete trigger can therefore miss child rows removed by InnoDB cascade. Reimplementing cascades in agent SQL is not equivalent for direct SQL clients. | Row-based CDC should report actual row changes, including the result of cascaded operations, but the exact MySQL version/table engine/configuration must be validated in an integration test before relying on it. | Agent can explicitly enumerate or rely on known relational policy and generate child events within the same transaction. Safer if the agent owns all writes and FK policies are controlled; external SQL cascades remain invisible. Avoid relying on implicit cascades until tested. |
| Direct MySQL Workbench writes | Ordinary SQL DML activates triggers, so most direct row changes are captured. But the transaction grouping/origin metadata issue and cascade-trigger gap still apply. DDL is not captured by row triggers. | Captures row changes regardless of which SQL client issued them, provided binary logging and CDC coverage are configured. DDL can also appear as query/schema events, but requires parser/schema history handling. | Not captured. This is an intentional boundary: Workbench writes bypass agent validation, transaction ID creation, schema policy, and outbox. |
| DDL (CREATE / ALTER) | DML triggers do not capture DDL. Trigger creation has to be performed per user table; schema changes may invalidate/generated trigger definitions. MySQL DDL implicit commit makes an ordinary trigger-based atomic DDL+outbox design unavailable. | Binary log contains database-change events and query/DDL events, but consumers must maintain schema history and map versions. DDL is not an ordinary row event and must be handled separately. | Limit DDL to explicit, versioned Local Agent migrations. Persist a schema event/checkpoint with a defined recovery protocol; do not claim arbitrary ALTER support until designed. Existing engine models CREATE_TABLE but not ALTER/DROP. |
| Ordering / duplicates | An `AUTO_INCREMENT` outbox key gives an order for inserted rows, not necessarily a complete transaction commit order across concurrent transactions. Add unique event IDs and transaction IDs; consumers must tolerate replay. Trigger-generated event IDs can be UUIDs. | Binlog order and GTID/position provide durable source ordering and restart cursor. Use a stable event key derived from source identity + GTID/transaction + row-event ordinal; do not mint a new random ID every time a transaction is re-read after restart. | Persist per-peer sequence and event ID in the same transaction as outbox rows. Use unique `(peer_id, seq)` / `event_id` constraints. All rows in one request share transaction ID and have deterministic ordinal/count. This aligns with existing ANVIL contiguous version vectors. |
| Performance / complexity | Low-to-medium reader complexity; per-row trigger cost, JSON/image construction, trigger lifecycle, and debugging increase with schema count. Trigger execution adds latency to every write. | Highest operational/integration complexity: row decoder, schema history, binlog position/GTID management, server configuration, retained-log recovery, and version compatibility. It adds little work to the foreground DML path but requires a continuously healthy consumer. | Medium. Requires replacing/bounding the raw write interface, implementing a transaction/service layer, row loading/validation, and durable outbox/inbox. Adds one local outbox write per changed row in the same transaction; no server-wide CDC infrastructure. |
| Privileges / security | Installer/admin must create triggers and outbox table; trigger owner needs adequate table privileges and the app needs DML access. Granting `TRIGGER` (and maintenance privileges) broadens setup beyond current grants. Treat trigger code as privileged executable DB code. | Requires binary logging enabled with row format and a CDC account with replication/log-reading and metadata privileges. This is broader and potentially more sensitive than the current database-scoped DML account; protect binlogs because they contain row data. Exact minimum grants depend on the selected reader/version. | Agent account needs only scoped SELECT/INSERT/UPDATE/DELETE plus outbox access, and schema-migration privileges only if migrations run as that account. Do not grant global replication privileges or let the dashboard connect to MySQL directly. Keep credentials in the agent. |

## Why not choose triggers as the primary design?

Triggers offer transactionally coupled outbox rows with simple deployment semantics, and can capture direct SQL DML. However, MySQL's default behavior omits triggers for FK-cascaded changes. They also cannot by themselves create a reliable transaction envelope / causal context, do not see DDL, and require per-table trigger generation and schema maintenance. Those limitations conflict with ANVIL's requirement to reason about cascades, multi-row atomicity, and schema versions.

## Why not choose binlog CDC as the first implementation?

CDC has the broadest observation surface, including direct Workbench DML, transaction boundaries, and row-level changes. It is the best fallback if out-of-agent writes must be observed. For the current local academic milestone, however, it requires MySQL server binlog configuration, a replication-capable reader identity, a durable position store, log retention/recovery behavior, schema-history logic, and a CDC connector/integration layer. That is a much larger deployment and failure-recovery surface than needed if ANVIL owns the write path. It also does not magically define ANVIL peer identity or causal context for external clients.

## Event envelope proposal

Use a versioned, typed event envelope. One event represents one row-level effect; all effects from one accepted SQL/CRUD transaction share a transaction envelope. Encode SQL types explicitly (including decimal, date/time, binary, and NULL) rather than converting every value through `String.valueOf`.

```json
{
  "eventId": "uuid-or-stable-source-derived-id",
  "eventVersion": 1,
  "clusterId": "cluster-uuid",
  "peerId": "persistent-peer-uuid",
  "peerSequence": 1042,
  "transactionId": "peer-uuid:transaction-uuid",
  "transactionOrdinal": 2,
  "transactionEventCount": 3,
  "table": { "schema": "anvil_db", "name": "student" },
  "primaryKey": {
    "columns": ["id"],
    "values": [{ "type": "INT", "value": 17 }]
  },
  "operation": "UPDATE",
  "before": { "name": { "type": "VARCHAR", "value": "Asha" } },
  "after": { "name": { "type": "VARCHAR", "value": "Asha K" } },
  "changedColumns": ["name"],
  "transactionHlc": { "physicalMillis": 1796900000123, "logical": 4, "nodeId": "peer-uuid" },
  "observedVersionVector": { "peer-a": 24, "peer-b": 19 },
  "schemaVersion": "sha256-of-canonical-schema-or-monotonic-version",
  "origin": "AGENT_API",
  "source": { "kind": "LOCAL_MYSQL_OUTBOX", "capturedAt": "2026-12-10T12:00:00Z" },
  "dependencies": ["peer-b:19"]
}
```

### Field semantics and constraints

- `eventId` is globally unique and stable across delivery retries. Enforce a local unique key and a receiver-side applied-events unique key. Reject reuse of an ID with a different payload hash.
- `peerId` is a persistent installation identity, not a hostname. `peerSequence` is contiguous and durable per peer; allocate it transactionally. Existing `<peer>-<seq>` can inspire compatibility but must be namespaced by cluster and peer UUID.
- `transactionId`, `transactionOrdinal`, and `transactionEventCount` group the row effects. Do not publish or apply a transaction as complete until all its expected row events are durably available. A failed commit produces no events; failed sync does not delete events.
- All row events in one transaction carry the same `transactionHlc` and `observedVersionVector`; `transactionOrdinal` defines their deterministic in-bundle order. The transaction-level replay comparator is independent of event arrival order.
- `primaryKey` supports a list of typed columns and values even though the current engine supports one-column keys. A table without a stable primary key should be rejected for synchronization or assigned a stable ANVIL row UUID.
- `before`/`after` are full row images for INSERT/DELETE and preferably both full images for UPDATE at first. Full images make deterministic replay and validation easier; later optimization can send changed columns plus a base/version hash. `DELETE` has `before` and null `after`; `INSERT` has null `before` and `after`.
- `transactionHlc` is generated once by the Local Agent after synchronizing its durable HLC with received events, then shared by every row event in that transaction. MySQL trigger SQL cannot call the Java `HybridClock`. In CDC mode, a reader-observation time is not the original commit time; use GTID/binlog order as source sequence and document how/when HLC is assigned.
- `observedVersionVector` carries the causal context already present in existing `Operation.context`. Wall-clock/HLC order alone does not distinguish causality from concurrency.
- `schemaVersion` identifies the exact schema expected by the event. Keep schema evolution separate from row events and reject/hold events if the receiver cannot interpret that version.
- `origin` describes the actor/path (`AGENT_API`, `WORKBENCH`, `OTHER_CLIENT`, `CASCADE`, or `UNKNOWN`). Agent-managed writes can set this exactly. A plain binlog row event does not inherently reveal the SQL client/user or whether a row effect came from a cascade; use `UNKNOWN`/source metadata unless an independently validated mechanism supplies it.
- `dependencies` may identify parent/child or transaction dependencies. This needs a defined vocabulary; do not infer referential dependency solely from table names.

## Transaction and capture rules to settle before implementation

1. Only InnoDB tables are in the supported capture scope; nontransactional storage engines cannot provide atomic row/outbox commit semantics.
2. First version supports agent-managed INSERT/UPDATE/DELETE and a documented schema-creation path. Reject unsupported SQL constructs (stored procedures, multi-statements, arbitrary transaction commands, bulk loaders, key mutation) unless they are explicitly captured and tested.
3. Expand multi-row writes to row events, preserve one transaction ID, and validate the entire transaction before commit. Replaying those rows remotely must also preserve transaction grouping and relational validity; the current in-memory engine's `trial` check is not a substitute for a MySQL receiver transaction.
4. Decide FK action ownership. For the first version, prefer explicit agent-managed deletes with generated child-row effects under a single transaction or reject cascaded actions until tested. Do not depend on trigger firing for MySQL cascades.
5. DDL is not silently synchronized. Use an explicit schema migration/event protocol, require compatible schema version at apply time, and define what happens when peers have different schema versions.
6. Retain outbox rows until durable server/peer acknowledgement policy says they can be pruned. Acknowledgement and compaction are future protocol decisions; local commit must never depend on the central server.
7. Persist HLC state and per-peer sequence locally, and update HLC on receipt using the existing `HybridClock.update` semantics. Define a durable transaction for allocating the sequence and writing its outbox record so crashes cannot create sequence gaps.

## Scope boundary

Phase 1 implemented the local outbox storage foundation and duplicate-ID constraint. A first Phase 2 local-capture slice now routes only a restricted INSERT/UPDATE/DELETE grammar through the Local Agent's transaction service. It records one versioned row event per changed row in the same transaction as the business mutation and persists before/after images, request idempotency, peer sequence, and transaction HLC. The endpoint rejects unsupported raw SQL, transaction-control commands, DDL, composite primary keys, trigger-bearing tables, and writes with unsupported FK effects. The current schema fingerprint is local metadata, not a registered migration/schema protocol.

Automated Local Agent tests (including mutation capture and rollback) use H2 in MySQL compatibility mode. This implementation run has not been executed against the user's real MySQL server, so MySQL-specific SQL, metadata permissions, trigger/FK introspection, and end-to-end crash recovery remain to be manually verified. The Phase 1 manual MySQL connectivity results in `MILESTONE_1_REVIEW.md` do not constitute Phase 2 capture verification. No inbox, remote event push/pull, peer registration, conflict-resolution integration, DDL synchronization, offline network synchronization, or multi-laptop convergence is implemented. The existing dashboard/simulator remains separate.

## References

- MySQL documents row-based binary logging as recording individual row effects and notes row-based logging is the default when binary logging is enabled: [Binary Logging Formats](https://dev.mysql.com/doc/refman/8.0/en/binary-log-formats.html), [Setting the Binary Log Format](https://dev.mysql.com/doc/refman/8.0/en/binary-log-setting.html).
- MySQL documents that triggers run for SQL row changes and, by default, cascaded foreign-key actions do not activate triggers: [Using Triggers](https://dev.mysql.com/doc/refman/8.0/en/triggers.html), [Foreign Key Constraints](https://dev.mysql.com/doc/refman/8.0/en/create-table-foreign-keys.html).
- MySQL privilege descriptions include table-level `TRIGGER` and the replication/log access privileges: [Privileges Provided by MySQL](https://dev.mysql.com/doc/refman/8.0/en/privileges-provided.html), [Replication Privilege Checks](https://dev.mysql.com/doc/refman/8.0/en/replication-privilege-checks.html).

## Implementation Decisions and Invariants

The following decisions narrow the recommendation into an implementable first version. They are still design decisions; none is implemented yet.

**Phase 1 status:** peer identity, transactional sequence/HLC storage, transaction records, versioned outbox rows, and local H2 rollback/idempotency tests are implemented. The 11 Local Agent automated tests pass, including successful commit, rollback, duplicate event ID, idempotent request retry, persistent identity, and concurrent contiguous sequence allocation. Tests run against H2 in MySQL compatibility mode, not MySQL Server. This environment has no MySQL listener at `127.0.0.1:3306` and no configured `ANVIL_MYSQL_USER` / `ANVIL_MYSQL_PASSWORD`, so compatibility against the user's existing MySQL database could not be verified in this implementation run. SQL/CRUD integration, remote application, and real-MySQL schema verification are not. The rules below concerning bundle application, composite keys, cascade policy, supported SQL, and schema compatibility remain design only.

### 1. Contiguous peer sequence allocation across rollback and crashes

- Store one durable peer metadata row in the local InnoDB metadata schema, including the persistent `peerId`, `nextPeerSequence`, HLC state, and schema epoch. Do not use `AUTO_INCREMENT` as the ANVIL sequence: MySQL may consume auto-increment values on rollback, which can create gaps.
- For a write transaction affecting N rows, acquire a row lock on the peer metadata record (`SELECT ... FOR UPDATE`), reserve the range `nextPeerSequence .. nextPeerSequence + N - 1`, and update the counter to `nextPeerSequence + N` **inside that same transaction**. Insert all N outbox rows and change user rows before committing.
- Assign one HLC timestamp to the transaction bundle, and copy it to its row events; use `transactionOrdinal` for order within the bundle. Capture one causal version-vector snapshot at transaction start. The receiver's canonical replay order must be transaction-level `(transactionHlc, peerId, transactionId)`, then ordinal within the bundle, so rows from separate transactions never interleave. This is an adapter rule; the current engine sorts individual operations and must be extended for transaction bundles.
- If validation or any SQL/outbox step fails, roll back user data, outbox rows, and the sequence-counter update together. The next successful transaction reuses the uncommitted range, so the committed per-peer stream remains contiguous. Serialize sequence allocation per peer by this metadata-row lock.
- Require InnoDB for all participating user and metadata tables. A process crash before commit relies on InnoDB recovery to roll back the transaction. A crash after commit leaves both outbox events and the advanced sequence durable.
- The HTTP response can be lost after a successful commit. Require a caller-supplied idempotency/request ID with a unique metadata-table constraint. On retry, return the already committed transaction result instead of executing the mutation again. This handles the uncertain-commit window; event IDs must not be regenerated.
- Avoid reserving sequence values outside the write transaction. If an implementation later chooses independent durable reservations, it must use explicit gap/tombstone events and change the current contiguous-prefix/version-vector assumption. The first version will not do that.

### 2. Atomic multi-row transaction publication and application

- One accepted API write request is one transaction envelope. Every affected row produces one row event with the same `transactionId`, a `transactionOrdinal` from `0` to `N-1`, `transactionEventCount=N`, and one contiguous peer-sequence range. A zero-row UPDATE/DELETE commits no row events and consumes no sequence values.
- Source commit order: begin transaction → lock/allocate peer sequence range → validate/apply all local row changes → write all outbox events and request-id result → commit once. No outbox publisher can see uncommitted rows. Publisher sends only complete committed transaction envelopes.
- Receiver stages all event rows for a transaction in a durable inbox. It validates event count, ordinals, IDs, schema version, and payload hash before application. It applies the transaction's full logical operation bundle and records every `eventId`, transaction completion, and updated causal watermark in one receiver-side InnoDB transaction. Acknowledge only after that commit. Duplicate delivery returns the prior result; a partial bundle is retained as incomplete and is not applied or acknowledged.
- The CRDT materializer must process transactions as units, not independently commit the row events one by one. It should stage the transaction on a copy/candidate state, run deterministic conflict handling and integrity checks, then commit the resulting complete candidate state atomically. If a transaction cannot be kept valid under the deterministic conflict policy, the first version rejects/quarantines the **whole transaction** with a durable transaction-level conflict record; it must not expose a partial subset. This policy needs tests with overlapping multi-row writes and FKs before implementation.
- This requires adapting the current in-memory engine: `Peer.receive` unions operations then rematerializes individual operations, and `OperationApplier` applies one operation at a time. Those APIs alone do not provide durable transaction-bundle atomicity. Do not claim remote transaction atomicity by merely wrapping each SQL statement in a JDBC transaction.
- For atomic replacement of a local MySQL materialized state, use a tested receiver transaction that applies the complete accepted bundle and its inbox/applied IDs together. If re-materializing a whole database would require non-atomic DDL or table swaps, define and test an alternative before coding; never acknowledge before durable local application.

### 3. Composite primary keys

- Event keys are ordered typed tuples, not a concatenated string. `primaryKey.columns` follows the canonical schema's declared primary-key column order; `primaryKey.values` has one typed value for each corresponding column. Example: `columns=["tenant_id","item_id"]`, `values=[{"type":"INT","value":7},{"type":"VARCHAR","value":"x"}]`.
- For event identity and lookup, derive a canonical key encoding from the schema version plus length-delimited column names, type tags, null markers, and canonical value bytes. Do not use ambiguous forms such as `"7:x"`, raw JSON text, or locale-dependent formatting.
- The existing ANVIL engine and `SqlPlanner` support one primary-key value and cannot currently apply composite-key events. For the first integration, schema registration must reject composite-primary-key tables from the synchronizable set (or require a stable single-column ANVIL row ID). Keep the event wire shape composite-capable so a later engine revision can add support without redesigning the envelope. Plain MySQL use outside the synchronizable scope can remain available only if clearly marked unsynchronized.

### 4. Explicit first-version foreign-key cascade behavior

- Do not rely on implicit MySQL `ON DELETE CASCADE` for synchronizable tables. The first version uses **agent-managed CASCADE_DELETE** to match the existing ANVIL default policy.
- At schema registration, require synchronizable FKs to be declared `ON DELETE RESTRICT` (or equivalent `NO ACTION`) and `ON UPDATE RESTRICT`; reject cascade and `SET NULL` actions until separately specified. This ensures the database cannot silently remove or mutate child rows behind the event generator.
- For an agent-managed parent DELETE, inspect declared FK metadata, lock the parent and dependent rows in a deterministic table/key order, recursively collect descendants, then explicitly issue child DELETEs before parent DELETE in the same InnoDB transaction. Generate one DELETE event for every explicitly deleted row, all under the same transaction envelope. Validate that each FK belongs to the supported schema version; abort the entire transaction on any unexpected dependent relation or lock/constraint failure.
- This behavior captures the exact child-row effects and keeps the MySQL foreign-key constraint in force. Direct SQL deletes through Workbench bypass this policy and are outside the supported capture boundary. For a synchronized receiver, apply the same event bundle and deterministic FK policy atomically.
- Initially reject UPDATE of primary keys and referenced unique-key columns, consistent with the current engine's primary-key-update limit. Other FK actions are unsupported rather than guessed.

### 5. Distinguishing synchronizable SQL from unsupported raw SQL

- Separate read SQL from synchronized writes. Keep `/local/api/sql/execute` read-only for SELECT queries in the first design; it must reject all mutation and transaction-control statements. Add structured Local Agent write endpoints for INSERT, UPDATE, DELETE (including an explicit batch/transaction request), and a separate schema-migration endpoint.
- Validate writes from typed request DTOs and schema metadata, not by checking the first SQL keyword with a regular expression. If a SQL-compatible write facade is retained, parse it into a real statement representation, allow only the documented grammar, then convert it to the same structured operation service. Do not send raw SQL strings as replication events.
- Explicitly reject multi-statements, `BEGIN`/`START TRANSACTION`, `COMMIT`, `ROLLBACK`, `SAVEPOINT`, `SET autocommit`, `CALL`, stored routines, triggers, `LOAD DATA`, `REPLACE`, `INSERT ... SELECT`, `ON DUPLICATE KEY UPDATE`, arbitrary DDL, and any syntax whose affected rows/images or transaction boundary cannot be represented. Do not let user-supplied transaction commands alter the connection owned by the outbox service.
- The agent owns JDBC transaction begin/commit/rollback and uses parameterized SQL for values. It derives changed rows and before/after values itself; client-supplied before images, peer IDs, sequences, HLCs, or event IDs are not trusted.
- Workbench is read-only for synchronized data in the first version. If administrators need direct writes, they must go through a later CDC-backed mode; there is no claim that bypass writes will be detected.

### 6. Schema creation and compatibility

- Define a canonical schema descriptor for each synchronizable table: qualified table name, ordered typed columns, nullability/default rules, primary and unique keys, FK targets/actions, and supported collation/engine. Normalize this descriptor and compute a cryptographic schema hash. The event's `schemaVersion` is that hash; a monotonically increasing cluster schema epoch identifies the ordered migration history. A hash identifies exact shape; epoch identifies migration order.
- First release supports agent-managed `CREATE TABLE` for supported InnoDB schemas and no arbitrary `ALTER`/`DROP`. Validate all column types, indexes, defaults, key shapes, and FK actions against the subset ANVIL can represent before executing DDL. Avoid assuming MySQL metadata maps one-to-one to the smaller ANVIL `TableDef`.
- MySQL DDL implicitly commits, so do not pretend schema DDL plus an outbox row share one atomic SQL transaction. Use a durable migration journal with a migration ID and states such as `PREPARED`, `DDL_APPLIED`, and `PUBLISHED`; execute one DDL migration at a time and reconcile actual MySQL metadata to the expected canonical schema after restart. Publish the schema event only after DDL verification; safely retry using migration ID and schema hash.
- A row event is applicable only when the receiver has the event's exact schema hash, or an explicitly registered compatible migration mapping. Otherwise retain it as `SCHEMA_INCOMPATIBLE`, do not mark it applied, and do not acknowledge it as applied. The sender/server may store/relay it, but the receiver must wait for the required schema event/migration.
- Order schema migration events before dependent row transactions using causal dependencies. In the first version, serialize schema changes through one authorized schema writer/migration lock; concurrent incompatible DDL is a durable schema conflict requiring resolution, not last-writer-wins. Do not accept offline schema writes until their conflict and compatibility policy is designed.

### Exact invariants the implementation must preserve

1. A committed peer sequence is contiguous from 1 through the peer's committed high-water mark; no rolled-back transaction leaves a sequence gap.
2. User-row changes, all row events for that write transaction, idempotency result, and sequence-counter advancement commit or roll back together.
3. Every committed synchronizable row effect has exactly one stable event ID; every retry preserves the same event and payload identity.
4. No receiver exposes or acknowledges a partially received or partially applied source transaction.
5. Receiver row changes, applied-event deduplication records, transaction completion, and causal watermark advancement commit atomically.
6. Re-delivery of an already applied event/transaction is idempotent; reuse of an ID with a different payload is rejected and surfaced as corruption.
7. A row event is applied only against its declared compatible schema version; incompatible events remain pending and visible.
8. Primary-key values are represented and compared as canonical, typed, ordered tuples. The first engine adapter rejects composite keys it cannot correctly materialize.
9. All first-version synchronized tables use InnoDB and only the declared supported schema/SQL/constraint subset.
10. First-version parent deletion enumerates and explicitly deletes dependent rows in deterministic order within the same transaction; MySQL implicit cascades are not used for synchronized tables.
11. All Local Agent write paths use the agent-owned transaction service. Unsupported raw SQL, transaction-control statements, and out-of-agent writes cannot silently produce a claim of synchronization.
12. Conflict handling and integrity validation operate on the transaction bundle deterministically; a failed bundle is quarantined/rejected as a whole, never partially accepted.
13. HLC state, peer sequence, and causal version vector are durable and updated consistently with accepted local/remote transactions; every row event in a transaction shares one transaction HLC and one causal-context snapshot; HLC time alone is never treated as causal proof.
14. Local user operations remain available when the central server is unavailable; no local commit depends on network success.
15. A schema migration is journaled and reconciled across crashes; dependent row events are not applied before compatible schema is installed.
16. MySQL credentials remain in the Local Agent configuration and the dashboard/central coordinator never receives them.
