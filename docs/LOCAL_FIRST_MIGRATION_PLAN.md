# ANVIL local-first migration assessment

## Inspection report

### Existing architecture

- The frontend is a React 18/Vite dashboard. Its API wrapper calls `/api`; Vite proxies that path to port 8080. The pages cover peer simulation, SQL, operations, synchronization, conflicts, convergence, benchmarks, and demos.
- `backend` is one Java 17 / Spring Boot 3.3.5 application. REST controllers call `SimulationService`, which owns one in-memory `Cluster` for the entire process.
- Each simulated `Peer` owns an in-memory `HybridClock`, grow-only operation log, and `ReplicaState`. SQL is parsed by ANVIL's own lexer/parser and planned into row-level operations. State is rebuilt or incrementally materialized by `OperationApplier`.
- Synchronization is an in-process call between peer objects. There is no durable event store, MySQL connection, network peer registration, authentication, WebSocket, or local agent.
- `docs/API.md`, `docs/ARCHITECTURE.md`, demos, convergence harness, and benchmarks accurately document the simulation boundary and its SQL limitations.

### Implemented versus simulated

| Area | Current status |
|---|---|
| SQL | Genuine parser and in-memory relational engine. Supports the documented subset, not a MySQL server or arbitrary SQL. |
| Relational rules | Genuine in-memory PK, UNIQUE, NOT NULL and FK validation; FK policy and replay conflict handling are implemented. |
| CRDT mechanisms | Genuine application-level G-Set operation log, per-cell LWW registers, HLC ordering, deterministic replay and duplicate idempotence within one process. These are not persisted or exchanged over a network. |
| Offline work | Simulated by marking a peer offline while it remains a live Java object. There is no laptop-local durable database/queue or restart recovery. |
| Synchronization | Genuine delta selection and retry/fault logic in memory, but no REST event exchange between machines. |
| Dashboard peer/status/conflict/convergence data | Real responses from the simulator, not real laptop peers. |
| Performance | Measurements execute real simulator workloads; they do not measure MySQL or network performance. |
| Storage/security/deployment | No MySQL dependency/configuration, durable central relay, peer authentication, TLS setup, or deployment guide. |

### Compatibility and migration risks

- Current endpoints expose simulator-specific peer IDs and controls (`reset`, `resize`, offline toggles, fault injection, demos). Real peers need different identity and authorization semantics; preserve these endpoints for demo mode during migration.
- The ANVIL SQL grammar is much narrower than MySQL. Synchronizing arbitrary SQL text is unsafe and not equivalent to structured row changes. A supported write grammar or row-change capture layer is required.
- Existing events are single-row operations. Multi-row SQL statements can expand into multiple operations, but there is no durable transaction envelope or atomic multi-event replay yet.
- A MySQL transaction and outbox row need one local transaction boundary. MySQL triggers/binlog or a restricted SQL interface must be selected before claiming write capture coverage.
- Existing uniqueness/FK conflict policies prove convergence for the in-memory model, but cannot simply be assumed to preserve every MySQL type/index/collation/transaction behavior.
- CORS, browser local-network restrictions, local-agent authentication and secure dashboard-to-local-agent discovery need explicit deployment design.
- The working tree already contains user changes to benchmark outputs and `.idea/vcs.xml` plus an untracked root `package-lock.json`. Those are unrelated and must be preserved.

## Migration plan

1. **Milestone 1 — local agent and MySQL:** add a separately runnable local-agent process with environment-based MySQL connection settings, health/read APIs, local SQL execution, and internal schema isolation. Keep the simulator as a backward-compatible demo. Decide and document the supported SQL/write-capture boundary before enabling synchronization claims.
2. **Milestone 2 — real peer registration:** add a separately deployable coordination server with peer identity, authentication, heartbeats and durable registry/event-relay storage. Keep user SQL execution on the agent.
3. **Milestone 3 — durable change exchange:** integrate the Milestone 2 local outbox foundation with structured writes, then add inbox/applied-event deduplication and versioned transaction exchange. Add resumable REST push/pull/ack and retry/backoff.
4. **Milestone 4 — offline/reconnect:** persist HLC and pending events locally; test agent/server restarts and network loss with independent MySQL instances.
5. **Milestone 5 — CRDT integration:** adapt existing operation semantics and HLC to durable wire events. Make causal context and transaction boundaries explicit; preserve conflicts for dashboard review.
6. **Milestone 6 — relational integrity:** define deterministic PK/UNIQUE/FK conflict policies against MySQL behavior, including multi-row transactions and referential actions; reject unsupported schema/SQL features explicitly.
7. **Milestone 7 — dashboard/deployment:** retain the existing visual system, add local-agent connection and actual peer status, clarify the coordination server role, and document TLS, credentials, browser-origin, install and recovery steps.

### First implementation boundary

The inspection is complete. The safest first code increment is the standalone MySQL-backed Local Agent and its documented local API. It must not alter the simulator's execution path. Durable outbox and network synchronization belong to later milestones; the API must label that boundary clearly until those are implemented.

### Milestone 2 Phase 1 progress

The Local Agent now has lazy, database-scoped metadata bootstrap (`__anvil_peer_state`, `__anvil_transactions`, `__anvil_outbox`), persistent peer identity, transactionally allocated sequence/HLC state, versioned payload storage, and an outbox transaction service with request retry and event-ID uniqueness. Automated H2 compatibility-mode tests pass. The raw SQL endpoint is not wired to this service, and no MySQL write capture or remote synchronization is implemented. The new metadata schema has not yet been verified against the user's actual MySQL database in this environment.
