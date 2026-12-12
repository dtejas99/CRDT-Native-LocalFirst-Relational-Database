# Phase 3B — Local Agent push/pull transport

**Status: implemented; remote events are staged only.** The Local Agent sends committed outbox transaction bundles to the Phase 3A relay, records the relay upload acknowledgement, downloads other peers' complete bundles, stores them in local inbox tables, and advances per-origin staging watermarks. It does not apply downloaded row images to user tables. Phase 3C has not started.

## Configuration

Set these environment variables before starting the Local Agent:

```powershell
$env:ANVIL_RELAY_URL = 'http://127.0.0.1:8080' # localhost demo; remote laptops must use https://
$env:ANVIL_RELAY_PEER_TOKEN = '<token returned by peer registration>'
cd local-agent
mvn spring-boot:run
```

To enroll an Agent, first read its persistent ID from its local database (`SELECT peer_id FROM __anvil_peer_state WHERE singleton_id = 1;`) and register that ID using the Phase 3A admin-gated API documented in [PHASE_3_RELAY_MVP.md](PHASE_3_RELAY_MVP.md). Store the returned one-time peer token in `ANVIL_RELAY_PEER_TOKEN` for this Agent. Do not reuse one peer's token on another laptop.

Both values default to unset. The peer token is not returned by any Local Agent endpoint and is not written to logs or MySQL. Remote HTTP URLs are rejected by the agent; HTTPS is required except for loopback URLs. The Local Agent continues to bind to `127.0.0.1` by default. Use `ANVIL_RELAY_URL=https://<relay-host>:8080` for another laptop and configure a trusted certificate in the Java trust store. Do not put the token in source control or query parameters.

The Agent creates these additional database-scoped metadata tables using `CREATE TABLE IF NOT EXISTS`:

- `__anvil_sync_state`: upload acknowledgement and last push/pull status/error.
- `__anvil_sync_watermark`: last durably staged sequence for each origin peer.
- `__anvil_inbox_transactions` and `__anvil_inbox_events`: immutable received bundles awaiting Phase 3C.

The original outbox rows are retained after successful upload. The local MySQL user needs the same database-scoped metadata table creation and DML privileges already required by the existing metadata/outbox feature; no global privileges or business-table changes are added. Automated tests use H2 in MySQL compatibility mode. Apply startup/status once against the actual MySQL database to create the new metadata tables before relying on the transport.

## Manual API

All endpoints are on the existing loopback Local Agent port (default 8091). They are local controls; peer bearer authentication is used only from Agent to central relay.

### Inspect sync state and last safe errors

`GET /local/api/sync/status`

Example shape:

```json
{
  "relayConfigured": true,
  "peerId": "<local-peer-uuid>",
  "uploadedThroughSequence": 12,
  "pendingTransactions": 0,
  "stagedTransactions": 4,
  "downloadWatermarks": { "<origin-peer-uuid>": 8 },
  "lastPushStatus": "OK",
  "lastPushError": null,
  "lastPushAt": "<timestamp>",
  "lastPullStatus": "OK",
  "lastPullError": null,
  "lastPullAt": "<timestamp>"
}
```

The status response never includes the relay URL or peer token. Errors contain safe local summaries or relay HTTP status codes, not response bodies, SQL credentials, or authentication headers.
If MySQL cannot be reached, the endpoint returns `status: "LOCAL_DATABASE_UNAVAILABLE"` with a generic message because the durable sync state itself is stored in MySQL.

### Push committed local transactions

`POST /local/api/sync/push` (no request body)

The Agent reads complete rows from `__anvil_transactions` and `__anvil_outbox`, ordered by the local peer sequence after `uploadedThroughSequence`. It sends the Phase 3A shape to `POST /sync/v1/upload` with `Authorization: Bearer <peer-token>`:

```json
{
  "transactions": [{
    "transactionId": "<uuid>",
    "peerId": "<local-peer-uuid>",
    "firstSequence": 13,
    "eventCount": 1,
    "hlcPhysical": 1770000000000,
    "hlcLogical": 0,
    "events": [{
      "eventId": "<uuid>",
      "peerSequence": 13,
      "transactionOrdinal": 0,
      "transactionEventCount": 1,
      "payloadVersion": 1,
      "payloadJson": "{\"operation\":\"INSERT\", ...}"
    }]
  }]
}
```

The existing payload string is forwarded unchanged; it is not embedded as a JSON object. On a successful and internally consistent relay response, the Agent atomically persists `acceptedThroughSequence` locally. If the HTTP response is lost, the same transaction/event IDs are uploaded again; the relay's duplicate response is accepted and the local acknowledgement then advances. Outbox rows are never removed. A gap or incomplete local outbox is reported and is not acknowledged. Relay outage leaves pending transactions unchanged.

Successful response:

```json
{
  "status": "OK",
  "acceptedTransactions": 1,
  "duplicateTransactions": 0,
  "uploadedThroughSequence": 13,
  "morePending": false
}
```

If there is nothing pending, response status is `UP_TO_DATE`. A relay/configuration/sequence error returns HTTP `503`; inspect `GET /local/api/sync/status` for the persisted last push error. Push uses one relay-sized page per request: at most 100 transactions, 5,000 events, 5 MB payload text, 500 events per transaction, and 256 KB per event. A complete transaction larger than 5 MB cannot be split and is rejected locally.

### Pull and durably stage remote transactions

`POST /local/api/sync/pull` (no request body)

The Agent sends its persisted per-origin cursor map to `POST /sync/v1/download`:

```json
{ "afterSequences": { "<origin-peer-uuid>": 8 } }
```

Relay response uses the Phase 3A contract:

```json
{
  "transactions": [{ "transactionId": "...", "peerId": "...", "firstSequence": 9,
    "eventCount": 1, "hlcPhysical": 1770000000000, "hlcLogical": 0,
    "events": [{ "eventId": "...", "peerSequence": 9, "transactionOrdinal": 0,
      "transactionEventCount": 1, "payloadVersion": 1, "payloadJson": "{...}" }] }],
  "nextSequences": { "<origin-peer-uuid>": 9 },
  "hasMore": false
}
```

The Agent validates complete transaction counts, ordinals, versions, origin sequence continuity, and duplicate content. It writes every bundle and the returned watermarks in one MySQL transaction. An identical repeated bundle is a no-op; a conflicting transaction/event/sequence or a gap rolls back the whole page. Success returns `{"status":"OK","stagedTransactions":1,"nextSequences":{"...":9},"hasMore":false,"appliedTransactions":0}`. The relay returns at most 10 complete transactions per page. Call pull again when `hasMore` is true. Pull errors return HTTP `503`; inspect status for the persisted last pull error.

The inbox has no `APPLIED` state in this phase. The status counts staged transaction envelopes only. Downloaded before/after values remain pending and **no remote business-row changes occur**. Persisting the cursor means the complete event bundle is safely staged locally, not that it has been applied. Phase 3C must apply staged transactions atomically and idempotently before this cursor can be treated as an applied watermark.

## Verification

`mvn test` in `local-agent/` passes all 25 tests. Phase 3B tests use H2 (in-memory or a temporary file) plus a local fake HTTP relay; they verify exact relay JSON field mapping, retry and duplicate acknowledgement, local/remote sequence-gap rejection, inbox idempotency, relay unavailability, manual endpoint status/error behavior, and persistence across a Local Agent application-state restart. They are not real-MySQL or two-laptop network verification.

For manual real-MySQL verification, with the relay and agent configured as above:

1. Call `GET http://127.0.0.1:8091/local/api/peer/status` and confirm `metadataStatus` is `READY`; inspect that the four new metadata tables exist in `anvil_db`.
2. Create a supported local row through `POST /local/api/sql/execute`, including a stable `requestId`, and confirm one transaction and its row event exist in the outbox.
3. Call `POST http://127.0.0.1:8091/local/api/sync/push`; confirm `uploadedThroughSequence` advances and the outbox row remains.
4. With a second peer registered at the relay and its own database, create/upload a supported event from that peer, then call this agent's `/local/api/sync/pull`.
5. Confirm the received transaction/event are in `__anvil_inbox_transactions` / `__anvil_inbox_events`, the origin watermark advances, and the corresponding local business table has not changed.
6. Retry push/pull and restart the Agent; confirm no duplicate outbox/inbox rows and all cursors/status persist.

Phase 3B does not implement remote MySQL application, inbox applied-event deduplication, transaction conflict resolution, schema synchronization, DDL synchronization, binlog CDC, arbitrary SQL capture, event pruning/peer acknowledgements, general CRDT convergence, or multi-laptop convergence guarantees. The central relay continues to retain event payloads as readable H2 data and is not an authoritative business database.
