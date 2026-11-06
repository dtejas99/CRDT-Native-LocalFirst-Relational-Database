# Benchmarking and performance evaluation (Phase 2)

Everything lives in `backend/src/main/java/com/anvil/backend/benchmark/suite/` and is independent of Spring.
The older `benchmark/BenchmarkRunner` (Phase 1, used by the dashboard's Performance tab) is unchanged.

## Run it — one command

```bash
cd backend
mvn -q -Pbenchmark compile exec:exec                                   # standard profile (~2.5 min)
mvn -q -Pbenchmark compile exec:exec -Dbenchmark.args="--profile quick" # smoke run (~5 s)
```

Equivalent without the Maven exec plugin (after `mvn -q compile`):

```bash
java -Xms1g -Xmx2g -cp target/classes com.anvil.backend.benchmark.suite.BenchmarkMain --profile standard --seed 42 --out benchmark-results/phase2
```

Options: `--profile quick|standard`, `--seed N`, `--out DIR`, `--only latency,merge,sync,orders,memory`.
The process exits with code 1 if any correctness check fails. Needs a JDK on the PATH (the memory section starts child JVMs).
Allow ≥ 2 GB free RAM; do not run other heavy programs at the same time (timings are wall-clock).

## Outputs (`backend/benchmark-results/phase2/`)

| file | content |
|---|---|
| `REPORT.md` | environment, methodology, results tables, **generated findings**, validation table, limitations |
| `latency_throughput.csv` | per operation × dataset size: samples, mean/median/P95/min/max/stddev (µs), ops/s, run-to-run spread |
| `merge.csv` | isolated merge with 0–100 % conflicts: merge / apply / conflict-resolution / audit time |
| `sync_summary.csv`, `sync_runs.csv` | DELTA vs FULL for 2/4/8/16 peers × dataset sizes (summary = medians, runs = every repetition) |
| `sync_orders.csv` | forward, reverse and random sync orders on concurrent conflicting writes, with final hashes |
| `memory.csv` | retained heap per loaded row |
| `validation.csv` | every correctness check made during the run |
| `results.json`, `environment.json` | everything, machine-readable |
| `*.svg` | 9 graphs (latency median/P95, throughput, payload ×2, merge vs peers, sync time vs peers, merge vs conflicts, sync order) |

A real run made while developing is committed in `docs/benchmarks/phase2/` (1 CPU core, 4 GB RAM sandbox — see its `REPORT.md`).
**Absolute timings depend on your hardware; re-run to get your own numbers.** Operation counts, payload bytes,
conflict counts and state hashes are deterministic for a given seed (verified: two independent full runs matched on all
of them, while timings differed by 2–31 %).

## Tests

```bash
mvn test                      # ordinary tests; the benchmark-validation tests are excluded
mvn test -Pbenchmark-tests    # ONLY the tests tagged @Tag("benchmark") (runs the quick profile several times, ~1 min)
```

Benchmark-suite tests: `StatsTest`, `ResultTableAndChartsTest`, `ValidationTest` (default run);
`BenchmarkSuiteTest`, `OfflineWorkloadTest` (tagged `benchmark`). They check statistics, CSV/JSON/SVG validity,
DELTA/FULL final-state equivalence, order-independent hashes, constraint validity, that the workload produces PK, UNIQUE
and FK conflicts, seed reproducibility, and two regression cases (memory measurement, hot-key id collision).

## What is measured, in one paragraph

Single-peer statement latency/throughput (`Peer.execute`), the CRDT merge in isolation (with/without conflicts, incremental
vs rebuild), full synchronization rounds for 2/4/8/16 peers with DELTA-only versus a FULL-history baseline starting from
identical captured pre-sync states, different synchronization orders, and retained memory per row. Methodology,
metric definitions, the conflict workload and limitations are written out in each run's `REPORT.md` (§3, §7).
