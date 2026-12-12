# Phase 3C Milestone 1 — Baseline and Protocol Gate

## Scope delivered

This milestone adds a read-only baseline manifest/verification API and a V2 causal-context protocol gate. It does not install a baseline, seed or overwrite a peer, apply remote business-row changes, or provide general CRDT convergence.

The synchronized business-table allowlist is configured per Local Agent with `ANVIL_SYNC_TABLES`, a comma-separated list of explicit table names. The same allowlist gates production INSERT/UPDATE/DELETE SQL before the mutation transaction begins. Empty configuration is fail-closed: baseline calls fail and mutation calls are rejected. ANVIL metadata tables and names beginning with `__anvil_` cannot be allowlisted. The initial fingerprint implementation supports MySQL InnoDB (and H2 only in tests), one-column primary keys, single-column unique keys, single-column foreign keys, and integer/text columns. It includes check constraints and the supported index attributes in the schema digest. Composite unique/FK keys, expression indexes, non-BTREE/HASH index types, generated or invisible columns, and partitioned tables fail closed.

## Baseline inspection

- `GET /local/api/baseline/manifest` computes a deterministic `baselineId`, schema SHA-256, data SHA-256, synchronized table list, causal frontier, and local HLC checkpoint. It requires peer/sync metadata to be initialized and refuses to describe local history whose events are not uploaded yet.
- `POST /local/api/baseline/verify` accepts `{ "manifest": <manifest>, "operatorApprovedBaselineId": "<baselineId>" }`. It verifies the manifest ID and compares local table list, schema, synchronized data, local committed history, applied remote frontier, and staged-transaction state. Manifest protocol version 2 also reports synchronized-scope row count separately from other business-table row count.
- A non-empty source or destination business database requires the operator to explicitly echo the baseline ID; otherwise verification returns `OPERATOR_APPROVAL_REQUIRED`. Non-allowlisted business tables are counted for this safety decision, but their schemas and values are not part of the synchronized data hash. Mismatches, contradictory local-peer frontier identity, local applied frontier ahead of the manifest, or staged inbox transactions fail safely.
- Both operations run a repeatable-read, read-only database transaction and execute SELECT/metadata inspection only. The response always reports `installationImplemented: false`. There is intentionally no baseline installation route.

The baseline frontier includes the local committed sequence and remote **applied** watermarks. Staging watermarks are not considered applied knowledge. A baseline manifest is a fingerprint and checkpoint, not a backup or a data-copy mechanism. Operators must independently compare/prepare matching schema and data; this code never copies them.

## Causal context and protocol versions

New Local Agent generated row-event transactions use payload version 2. After locking the persistent peer-state row, but before running the SQL mutation callback or allocating event sequences, the agent snapshots:

- the local peer's prior committed sequence (`next_sequence - 1`), including committed transactions not yet uploaded;
- every remote origin in `__anvil_apply_watermark`.

The same sorted UUID-to-nonnegative-sequence map is persisted in `__anvil_transactions.causal_context_json` and in every event's `causalContext`. `__anvil_sync_watermark` is the Phase 3B download/staging cursor and is never read for causal context. Because this milestone does not implement remote application, no remote applied watermark advances here; the new `__anvil_apply_watermark` is an additive table reserved for the later apply path.

Version-1 envelopes remain supported and are not rewritten. Version-2 events require a valid causal context containing the sender's immediately preceding committed sequence. A transaction cannot mix payload versions; the relay and Local Agent reject mixed or malformed bundles. The central relay stores and returns the submitted payload string unchanged.

## Metadata/setup

No destructive migration or manual SQL is required. Existing metadata initialization uses additive `CREATE TABLE IF NOT EXISTS` to create `__anvil_apply_watermark` alongside the existing local metadata tables. It does not update or delete existing transaction, outbox, inbox, or business rows. The existing relay H2 schema is unchanged; its payload-version column already accepts positive versions.

The MySQL fingerprint reads `information_schema` for check constraints, index definitions, visibility, prefix lengths, and column features. That query shape needs verification against the deployed MySQL/Connector-J versions; unsupported or unavailable metadata fails verification rather than being silently omitted. H2 automated tests do not prove live MySQL compatibility. V1 downloaded events are parsed and shape-checked locally before staging, then the original payload JSON string is stored unchanged.

Use a separate Local Agent configuration for each peer, for example:

```powershell
$env:ANVIL_SYNC_TABLES = "student,course"
```

Then start the Local Agent using the existing [Local Agent run guide](LOCAL_AGENT.md). Do not set an allowlist until the tables have been reviewed for the supported type/key/constraint subset.

## Verification and limits

Automated H2 tests cover allowlist rejection before mutation, read-only manifest and verification behavior, scope/other-table emptiness, approval/mismatch/frontier rejection, check/index schema fingerprint changes, version-1 payload validation and preservation, version-2 causal metadata, unsent local sequence context, staging-watermark exclusion, malformed/mixed protocol rejection, and existing push/pull regression paths. H2 is test-only and does not establish MySQL metadata-driver compatibility. No real-MySQL baseline verification, two-laptop baseline comparison, or live relay-data inspection was performed by these tests.

No remote business-row application, inbox apply ledger, conflict resolution, HLC merge-on-receipt, DDL synchronization, automatic baseline seeding, or general CRDT convergence is implemented. A future baseline installation must be a distinct operation requiring explicit operator approval and must never overwrite non-empty data silently.
