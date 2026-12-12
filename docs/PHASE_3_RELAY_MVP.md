# Phase 3A — durable central event relay

The existing backend now includes a relay under `/sync/v1`. It is isolated from `SimulationService` and the simulator's `/api/**` routes. The relay stores peer records and immutable transaction/event envelopes in a file-backed H2 database; it does not materialize user tables or store Local Agent MySQL credentials. The default database file is `backend/data/anvil-relay.mv.db` when the backend is started with `backend/` as the working directory. Do not delete this file to restart the backend.

Relay events contain before/after row images. Relay operators and operating-system users who can read the H2 file can access those values; this MVP does not provide end-to-end confidentiality. HTTPS protects network traffic, not data at rest from the relay operator. Events are retained indefinitely in this MVP; there is no prune/delete API.

## Local startup and registration

From PowerShell:

```powershell
cd backend
$env:ANVIL_SERVER_ADDRESS = '127.0.0.1'
$env:ANVIL_RELAY_ADMIN_TOKEN = 'replace-with-a-long-random-admin-secret'
mvn spring-boot:run
```

The default bind address is loopback. The relay admin token is required for registration and is not stored in the database. Each registration returns a newly generated peer bearer token once; the relay stores only its SHA-256 hash. Register each Local Agent's persistent ID (read from its local `__anvil_peer_state` table):

```powershell
$peerId = 'the-agent-peer-uuid'
Invoke-RestMethod -Method Post 'http://127.0.0.1:8080/sync/v1/peers/register' `
  -Headers @{ 'X-ANVIL-RELAY-ADMIN' = $env:ANVIL_RELAY_ADMIN_TOKEN } `
  -ContentType 'application/json' -Body (@{ peerId = $peerId } | ConvertTo-Json)
```

The response contains `{ "peerId": "...", "token": "..." }`. Save that token securely for that Local Agent; a duplicate registration returns `409` and does not reveal or rotate the old token. Tokens and MySQL credentials must not be written to logs or committed to the project.

For agents on other laptops, bind to the relay host's private LAN address, restrict inbound firewall access to the intended network, configure a trusted PKCS12 TLS keystore, and use HTTPS. Remote plain-HTTP calls to `/sync/v1/**` are rejected with `426`; loopback HTTP is allowed for local development. Example environment settings:

```powershell
$env:ANVIL_SERVER_ADDRESS = '192.168.1.10' # relay host's private interface address
$env:ANVIL_SERVER_SSL_ENABLED = 'true'
$env:ANVIL_SERVER_SSL_KEY_STORE = 'file:C:/secure/anvil-relay.p12'
$env:ANVIL_SERVER_SSL_KEY_STORE_TYPE = 'PKCS12'
$env:ANVIL_SERVER_SSL_KEY_STORE_PASSWORD = 'load-this-from-a-secret-store'
```

Clients must trust the certificate and use `https://192.168.1.10:8080`. Do not expose the backend's relay port publicly. The `/sync/v1/**` API is intended for the Local Agent HTTP client, not browser JavaScript; it does not enable browser CORS.

## API contracts

### Register a peer

`POST /sync/v1/peers/register`

Header: `X-ANVIL-RELAY-ADMIN: <admin-token>`

Request:

```json
{ "peerId": "<persistent-local-peer-uuid>" }
```

Response: `{ "peerId": "...", "token": "<one-time-peer-bearer-token>" }`. This endpoint returns no event data. It returns `401` for a bad admin token, `409` for an already registered peer, and `503` when registration is disabled because the admin token is not configured.

### Rotate an existing peer token

`POST /sync/v1/peers/{peerId}/token/rotate`

Header: `X-ANVIL-RELAY-ADMIN: <admin-token>`

There is no request body. Example:

```powershell
$peerId = 'the-existing-peer-uuid'
$rotation = Invoke-RestMethod -Method Post "http://127.0.0.1:8080/sync/v1/peers/$peerId/token/rotate" `
  -Headers @{ 'X-ANVIL-RELAY-ADMIN' = $env:ANVIL_RELAY_ADMIN_TOKEN }
$rotation
```

Response (returned once):

```json
{ "peerId": "<existing-peer-uuid>", "token": "<new-one-time-peer-bearer-token>" }
```

The relay generates a fresh cryptographically secure 32-byte token, replaces the stored SHA-256 token hash, and immediately rejects the previous token. The plaintext is returned only by this successful rotation response; it is not stored or recoverable afterward. Only the peer's token hash changes: its peer ID, sequence high-water mark, transactions, and events are preserved. A bad admin token returns `401`, an unknown peer ID returns `404`, a malformed peer ID returns `400`, and an unconfigured admin token returns `503`. The same loopback/HTTPS requirement for `/sync/v1/**` applies.

### Upload complete transaction bundles

`POST /sync/v1/upload`

Header: `Authorization: Bearer <peer-token>`

Request:

```json
{
  "transactions": [{
    "transactionId": "<uuid>",
    "peerId": "<authenticated-peer-uuid>",
    "firstSequence": 1,
    "eventCount": 1,
    "hlcPhysical": 1770000000000,
    "hlcLogical": 0,
    "events": [{
      "eventId": "<uuid>",
      "peerSequence": 1,
      "transactionOrdinal": 0,
      "transactionEventCount": 1,
      "payloadVersion": 1,
      "payloadJson": "{\"operation\":\"INSERT\", ...}"
    }]
  }]
}
```

`payloadJson` is the serialized payload string from the Local Agent outbox. Its event/peer/sequence/transaction/HLC fields must agree with the envelope. The relay accepts payload version 1, INSERT/UPDATE/DELETE, one-column primary keys, complete bundles of up to 500 events, at most 100 transactions and 5,000 events per request, and at most 5 MB of payload text per upload. The relay checks contiguous per-peer sequences, ordinals, event counts, UUIDs, row-image shapes, and payload metadata before storage.

Response:

```json
{
  "peerId": "<authenticated-peer-uuid>",
  "acceptedTransactions": 1,
  "duplicateTransactions": 0,
  "acceptedThroughSequence": 1
}
```

An identical retry returns the transaction as a duplicate without adding rows. Reuse of a transaction/event ID or peer sequence with different content returns `409`. A gap returns `409`; an incomplete or unsupported bundle returns `400`. All transactions in one upload request commit atomically, so a later invalid bundle rolls back earlier bundles in that request. The relay never deletes an event after upload.

### Download complete transactions from other peers

`POST /sync/v1/download`

Header: `Authorization: Bearer <receiving-peer-token>`

Request (per-origin watermarks; omit unseen peers):

```json
{ "afterSequences": { "<origin-peer-uuid>": 12 } }
```

Response:

```json
{
  "transactions": [ /* complete transaction bundles in deterministic HLC/peer/sequence order */ ],
  "nextSequences": { "<origin-peer-uuid>": 14 },
  "hasMore": false
}
```

The response excludes events created by the authenticated requester and returns only whole transactions (at most 10 per page). If a requested cursor falls inside a transaction, the whole transaction is returned again. `nextSequences` advances only to the end of returned transactions; the Local Agent must persist it only after its Phase 3C apply transaction commits. Unknown peer IDs or cursors ahead of relay storage are rejected. Repeating a download is safe; the Local Agent inbox will provide apply idempotency in Phase 3C.

## Phase 3A boundaries

The server is a durable event relay, not the authoritative database and not the in-memory simulator. It stores event payloads, peer token hashes, transaction metadata and sequence high-water marks only. There is no registration/list API that exposes payloads or administrative payload dump route. Events are retained indefinitely; pruning is not implemented. All registered peers can download complete event history from every other registered peer. Phase 3B adds Agent-side upload/download transport, local acknowledgement cursors and inbox staging; see [PHASE_3B_LOCAL_TRANSPORT.md](PHASE_3B_LOCAL_TRANSPORT.md). Remote MySQL application and applied-event deduplication remain Phase 3C work.

The H2 file contains readable event payloads. Restrict filesystem access and back it up as sensitive application data. There is no end-to-end encryption and no general conflict-resolution guarantee in this MVP.

## Phase 3A verification

The full backend suite completed with 118 tests passing, 0 failures, and 0 errors. On the Windows verification host, Surefire needed Mockito's Byte Buddy agent passed at JVM startup (`-DargLine=-javaagent:<byte-buddy-agent-1.14.19.jar>`) because the host's dynamic JVM attach pipe failed. The restart integration test started and closed the Spring backend twice against the same temporary file-backed H2 database; the peer token, uploaded transaction, duplicate-upload result, and downloaded event remained available after restart. This uses a temporary database file and does not alter the default `backend/data/anvil-relay.mv.db` database.
