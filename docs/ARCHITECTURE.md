# ANVIL architecture

```
React Dashboard ──HTTP/JSON──► Spring Boot REST API (controller → SimulationService → ApiViews)
                                            │
                                         Cluster  (N simulated peers, sync orders, faults)
                                            │
        ┌───────────────────────────────────┴───────────────────────────────┐
      Peer  (Peer ID · HybridClock · OperationLog · ReplicaState)        SyncEngine (delta / full)
        │                                                                   │
   Parser → SqlPlanner → row-level Operations ──► OperationLog (G-Set CRDT) ◄┘ ships only missing ops
                                                        │
                                       canonical replay (HLC, Peer ID)
                                                        ▼
                                  OperationApplier ── ConflictResolver ── ConstraintValidator
                                                        ▼
                                   DatabaseState ──► IntegrityChecker + StateHasher
```

## 1. The central idea

A peer's database is **a pure function of the set of operations in its log**.

1. Every accepted local write becomes one or more **row-level operations** (`INSERT` full row, `UPDATE` changed columns,
   `DELETE` by key, `CREATE_TABLE`). Each has: `opId` (`<peer>-<seq>`), `peerId`, `seq`, **HLC**, table, key, affected fields,
   payload, and the **context** (what the origin had already seen).
2. The operation logs are merged by **set union** (a grow-only-set CRDT: commutative, associative, idempotent).
3. The database is obtained by **replaying the log in the canonical order (HLC, then Peer ID)** through `OperationApplier`,
   which applies the constraint rules and the conflict rules **deterministically**.

Two peers holding the same set of operations therefore compute the same state, regardless of the order in which the
operations arrived. That is the convergence argument; `ConvergenceTest` checks it empirically over every sync order.

## 2. Components

### Hybrid Logical Clock (`crdt/HybridClock`, `crdt/Hlc`)
`(physical, logical, peerId)`. `tick()` for local events: physical time if it advanced, otherwise `logical++`.
`update(remote)` on receive guarantees every later local timestamp is greater than anything received.
Ordering: physical → logical → **Peer ID** (so two different peers never tie). The time source is injectable
(`SimulatedTime`) so demos can freeze the clock and force an exact tie.

### LWW register (`crdt/LwwRegister`)
Every **cell** of every row is an LWW register `(value, hlc, tag)`. `merge` keeps the greater HLC (tag breaks exact ties).
Concurrent updates to *different* columns of a row both survive; to the *same* column the greater HLC wins.

### Operation log + watermark (`operationlog/OperationLog`)
Operations are stored per origin peer in sequence order, always a contiguous prefix `1..n`. The **version vector**
`{peerId → n}` is the synchronization watermark.

### Delta synchronization (`synchronization/SyncEngine`)
`pull(from, to)`: the receiver's version vector is compared with the sender's log; **only operations above the watermark**
are serialized and shipped. After `exchange(A,B)` both hold the union. A dropped connection that delivered a prefix is
resumed from the new watermark (shown in demo 6). `FULL` mode (ships the whole log every time) exists only as the
benchmark baseline.

### Materialization (`peer/ReplicaState`)
Replays operations through `OperationApplier`. New operations that sort **after** everything already applied are applied
incrementally (fast path); if one sorts before, the state is rebuilt by replaying the log. Both paths yield the same result.

### Constraint enforcement (`relational/OperationApplier`, `constraint/*`)
* **Local write (strict mode):** any PK / UNIQUE / NOT NULL / FK violation rejects the statement; nothing is logged.
  Multi-row statements are atomic (dry-run on a copy).
* **Replay mode:** a violation can only arise from operations that were concurrent on different peers, so the conflict rules decide.
* After **every merge** `IntegrityChecker` re-scans the whole database *without using the engine's indexes* and reports any
  PK / UNIQUE / FK / NOT NULL violation. `valid=false` would be a bug; the tests assert it never happens.

## 3. Deterministic conflict rules

| Situation (replay) | Rule | Outcome |
|---|---|---|
| `INSERT` collides with an existing row on PK or UNIQUE | greater HLC wins; equal HLC time → greater **Peer ID** wins | the later (winning) INSERT evicts the earlier row; the loser's op is marked `EVICTED` |
| `UPDATE` would break UNIQUE | `UPDATE_NEVER_EVICTS` | the UPDATE is rejected, existing row kept |
| concurrent `UPDATE`s, different columns | LWW per cell | both survive |
| concurrent `UPDATE`s, same column | LWW per cell | greater HLC wins |
| `UPDATE`/`DELETE` of a row that is gone | — | `SKIPPED` |
| Parent `DELETE` vs child row — policy **CASCADE_DELETE** (default) | parent delete always wins | child removed (if it came later: rejected). Same final state for either HLC order |
| Parent `DELETE` vs child row — policy **RESTRICT** | earlier HLC wins | if the child is earlier the delete is rejected; if the delete is earlier the child is rejected |

The FK policy is a cluster-wide setting; all peers must use the same one.
A conflict is only **reported** when the two operations were truly concurrent (checked with the context vectors),
so a peer that deliberately deletes a department *after* seeing its students does not produce a false conflict.

## 4. Why every sync order gives the same hash

1. Whatever the route, after enough exchanges every peer holds the same **set** of operations (set union).
2. The replay order is a total order that depends only on the operations themselves (HLC, Peer ID).
3. `OperationApplier` is deterministic: no randomness, no dependence on arrival order, ordered maps everywhere.
4. Hence the same state, hence the same SHA-256 hash.

`ConvergenceHarness` demonstrates it: fresh cluster per order, identical offline work (deterministic simulated time),
all permutations for 3 and 4 peers, random orders for 5, 40 random seeds × 2 FK policies × 6 orders, interleaved partial syncs.

## 5. N-peer simulation, faults, benchmarks

* `Cluster(n, policy)` creates peers `A…Z`; a *sync order* `[p0,p1,…,pk]` means a forward sweep `p0↔p1, p1↔p2, …` followed by
  a backward sweep, so every peer's information reaches every other peer along a *different path* for each order.
* Faults are simulated, not networked: `disconnect/reconnect` (offline peers work locally and are skipped by sync) and
  `NetworkFault.arm(failures, deliverBeforeFailure)` (a sync attempt that drops after delivering a prefix).
* `BenchmarkRunner` measures with `System.nanoTime` and real byte counts; the same scenario runs in `DELTA` and `FULL` mode;
  each point is the median of several repetitions after JIT warm-up. "Database bytes" is the size of the canonical serialized state.

## 6. Limitations (be honest in the viva)

* One-column PRIMARY KEY; UNIQUE and FOREIGN KEY are single-column; FK targets must be a PK or UNIQUE column.
* The primary key of a row cannot be updated. No joins, no OR, no subqueries, no ALTER/DROP.
* Concurrent `CREATE TABLE` of the same name with different definitions: the first in canonical order wins.
* State is held in memory (rebuildable from the operation log); there is no disk persistence.
* Replay-from-the-log costs O(log size) when an operation arrives out of order. Fine for a demo, not for millions of rows.
* Peer IDs compare as strings (`"B" > "A"`); the simulator only generates `A…Z`.
* All peers run in one JVM; the network is simulated.
* `WHERE` predicates scan the whole table (no index lookup for `WHERE id = ...`): UPDATE/DELETE/SELECT latency grows linearly with table size (measured in `docs/benchmarks/phase2`). INSERT uses the PK/UNIQUE indexes and is flat.
* After every merge the engine re-audits all constraints in O(database size); this was 22–44 % of merge time in the measured runs.
* Tombstones for FK explanations and the log grow without garbage collection.

## 7. Likely viva questions

**Where is the CRDT?** The operation log is a G-Set; every cell is an LWW register; the HLC supplies the total order.
**Why replay instead of merging rows directly?** Constraints (UNIQUE, FK) span rows, so a per-row CRDT merge cannot guarantee
validity. A deterministic replay of a set CRDT lets constraint resolution be part of the merge.
**What if clocks are wrong?** HLC order is still a valid total order; a skewed clock only affects *who wins*, never convergence.
**Why are two peers' timestamps never equal?** The Peer ID is part of the HLC order.
**Does delta sync lose information?** No: contiguous per-origin sequences make the version vector exact; duplicates are idempotent.
