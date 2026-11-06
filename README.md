# ANVIL — A CRDT-Native Local-First Relational Database

ANVIL lets several **peers** (devices) each keep a full relational database, work **completely offline**,
and later **synchronize by exchanging only the operations the other side is missing**. Every peer enforces
**PRIMARY KEY, UNIQUE, FOREIGN KEY (and NOT NULL)** locally. When peers reconnect, conflicts are resolved by
**deterministic rules** (Hybrid Logical Clock, then Peer ID), constraints are **re-validated**, and all peers end in
**exactly the same constraint-valid state — no matter in which order they synchronize.**

> ANVIL allows relational databases to operate independently while offline and deterministically converge to the
> same constraint-valid state after synchronization.

## What is in this repository

```
anvil/
├── backend/            Java 17 + Spring Boot 3 + Maven  (engine, REST API, tests)
├── frontend/           React + Vite dashboard
└── docs/
    ├── ARCHITECTURE.md    modules, algorithms, why convergence holds, limitations, viva Q&A
    ├── API.md             every REST endpoint with examples
    └── DEMO_GUIDE.md      the 15-step demonstration script
```

Backend packages (`backend/src/main/java/com/anvil/backend`):

| Package | Responsibility |
|---|---|
| `parser` | SQL lexer + recursive-descent parser (CREATE TABLE, INSERT, UPDATE, DELETE, SELECT) |
| `relational` | tables, rows (LWW-register cells), SQL planner, SELECT, **`OperationApplier`** (the merge core) |
| `constraint` | NOT NULL / PK / UNIQUE checks, FK policy, independent `IntegrityChecker` audit |
| `crdt` | `Hlc`, `HybridClock`, `LwwRegister` — implemented from scratch, no CRDT library |
| `operationlog` | `Operation`, `OperationLog` (a grow-only-set CRDT + version vector), JSON wire format |
| `conflict` | deterministic `ConflictResolver`, rules, human-readable explanations |
| `peer` | `Peer` (own ID, HLC, log, state), `ReplicaState` (log → database) |
| `synchronization` | delta/full `SyncEngine`, `SyncReport`, `NetworkFault` injection |
| `validation` | SHA-256 state hash |
| `simulation` | N-peer `Cluster`, `ConvergenceHarness`, `RandomWorkload`, the 8 demos |
| `benchmark` | `BenchmarkRunner` (real measurements) + SVG graph generator |
| `controller`, `service`, `api` | Spring REST layer, `SimulationService`, JSON views |

## Requirements

| Tool | Version | Check with |
|---|---|---|
| JDK | 17 or newer | `java -version` |
| Maven | 3.9 or newer | `mvn -version` |
| Node.js (dashboard only) | 18 or newer | `node -v` |

## Run the tests

```bash
cd backend
mvn test
```

Expected: `BUILD SUCCESS`, 0 failures (107 tests in the default run; 15 further benchmark-validation tests are tagged
`benchmark` and run with `mvn test -Pbenchmark-tests`). The important ones:
`ConvergenceTest` (all sync orders, random workloads), `ConflictResolutionTest` (UNIQUE, tie-break, FK after delete),
`SyncTest` (delta sync, N peers, disconnect/reconnect, network failure), `RelationalEngineTest` (all SQL + constraints),
`DemoRunnerTest`, `BenchmarkRunnerTest`, `ApiFlowTest` (REST end to end).

## Run the backend

```bash
cd backend
mvn spring-boot:run
```

Check it: http://localhost:8080/api/health → `{"application":"ANVIL","status":"UP",...}`

## Run the dashboard

In a second terminal:

```bash
cd frontend
npm install
npm run dev
```

Open http://localhost:5173 (the Vite dev server proxies `/api` to the backend on port 8080).

## Using the dashboard

* **Peer Simulator** – peer cards (online/offline, Peer ID, database valid + hash, operation count, last sync),
  SQL console, the selected peer's tables, synchronization panel, operation log.
* **Conflicts** – every conflict with both operations, HLCs, Peer IDs, the rule used, the winner, the final action,
  a plain-English explanation and the final database state.
* **Convergence** – replays the live cluster's operations in every sync order and shows `SYNC ORDER | FINAL HASH | VALID`.
* **Performance** – runs the benchmark and shows four generated graphs plus the raw measurements.
* **Demos** – eight "Run Demo" buttons (see `docs/DEMO_GUIDE.md`).

Try it by hand: in the simulator, press **Disconnect** on Peers A and B, run
`INSERT INTO student (id, name, email) VALUES (3, 'Rahul', 'rahul@gmail.com')` on A and
`INSERT INTO student (id, name, email) VALUES (3, 'Tejas', 'rahul@gmail.com')` on B, **Reconnect** both,
press **Sync All**, then open the **Conflicts** tab.

## Phase 2 — benchmark suite

```bash
cd backend
mvn -q -Pbenchmark compile exec:exec        # writes backend/benchmark-results/phase2/ (REPORT.md, CSV, JSON, SVG graphs)
```

See `docs/BENCHMARKING.md`. A real run (with its report, raw data and graphs) is committed in `docs/benchmarks/phase2/`.

## Benchmark output (dashboard)

Running a benchmark also writes `measurements.csv` and the four `.svg` graphs to `backend/benchmark-results/`.
Nothing is pre-computed or hard-coded: every number comes from actually running the workload on your machine.

## Supported SQL (summary)

```sql
CREATE TABLE student (id INT PRIMARY KEY, name TEXT NOT NULL, email TEXT UNIQUE,
                      department_id INT REFERENCES department(id));
INSERT INTO student VALUES (1, 'Asha', 'asha@x.com', 10), (2, 'Vikram', 'v@x.com', 20);
INSERT INTO student (id, name, email) VALUES (3, 'Rahul', 'rahul@gmail.com');
UPDATE student SET name = 'Asha K' WHERE id = 1 AND department_id = 10;
DELETE FROM department WHERE id = 30;
SELECT name, email FROM student WHERE department_id >= 10 ORDER BY name DESC LIMIT 5;
```

Types: `INT`, `TEXT`. WHERE supports `AND` of `= != < > <= >= IS [NOT] NULL`. See `docs/ARCHITECTURE.md` for limits.
