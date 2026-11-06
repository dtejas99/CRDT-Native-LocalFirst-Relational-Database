# REST API

Base URL `http://localhost:8080/api`. All bodies are JSON. Errors have the shape
`{"timestamp","status","error","message","path"}`: `400` bad SQL/parameter, `404` unknown peer/demo,
`409` constraint violation or offline peer.

| Method & path | Body | Description |
|---|---|---|
| `GET /health` | – | `{"application":"ANVIL","status":"UP",...}` |
| `GET /cluster` | – | all peers (id, online, operationCount, lastSync, hash, valid, clock…), policy, syncMode, converged |
| `POST /cluster/reset` | `{"peers":3,"policy":"CASCADE_DELETE","bootstrap":true}` | new cluster (2–12 peers). `bootstrap` creates the student/department sample schema and syncs it |
| `POST /cluster/mode` | `{"mode":"DELTA"}` or `"FULL"` | synchronization strategy |
| `GET /peers/{id}` | – | peer summary + its tables |
| `POST /peers/{id}/sql` | `{"sql":"INSERT …"}` | run one statement locally (works offline). SELECT returns `columns` + `rows`; writes return the created `operations` |
| `GET /peers/{id}/operations` | – | operation log in canonical order with HLC, type, table, status |
| `GET /peers/{id}/conflicts` | – | conflicts with `opA`, `opB`, `rule`, `winnerPeer`, `finalAction`, `explanation` |
| `POST /peers/{id}/offline` / `online` | – | disconnect / reconnect |
| `POST /peers/{id}/sync` | – | that peer exchanges with every other online peer (409 if it is offline) |
| `POST /sync/all` | – | forward + backward sweep over all online peers |
| `POST /sync/random` | `{"seed":42}` (optional) | sync along a random order |
| `POST /sync/order` | `{"order":["C","A","B"]}` | sync along an explicit order |
| `POST /sync/exchange` | `{"a":"A","b":"B"}` | one pairwise exchange |
| `GET /sync/history` | – | recent transfer reports |
| `POST /faults/network` | `{"failures":1,"deliverBeforeFailure":1}` | the next sync attempt(s) drop after delivering N operations |
| `POST /convergence` | `{"maxOrders":24,"seed":1}` (optional) | replays the live cluster's operations in several sync orders; returns order / hash / valid rows |
| `GET /demos` | – | the 8 demos |
| `POST /demos/{1..8}/run` | – | run a demo; returns steps, peer states, conflicts, convergence/benchmark data |
| `POST /benchmark/run` | `{"size":"quick"}` or `"standard"` | run the benchmark; returns measurements and 4 SVG graphs, writes `benchmark-results/` |
| `GET /benchmark/latest` | – | last benchmark |

Sync responses contain, per transfer: `opsBefore`, `opsShipped`, `opsNew`, `opsAfter`, `payloadBytes`, `syncMs`, `mergeMs`,
`newConflicts`, `hashAfter`, `valid`, `status` (`OK`, `SKIPPED_OFFLINE`, `FAILED_NETWORK`).

Example with curl:

```bash
curl -X POST localhost:8080/api/peers/A/sql -H 'Content-Type: application/json' \
     -d '{"sql":"INSERT INTO student VALUES (3, '"'"'Neha'"'"', '"'"'neha@x.com'"'"', 10)"}'
curl -X POST localhost:8080/api/sync/all
curl localhost:8080/api/cluster
```
