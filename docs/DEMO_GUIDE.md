# Demonstration script (≈10 minutes)

Start the backend and the dashboard (see the README). Use the **Demos** tab for the one-click versions.

## Live story in the Peer Simulator

1. **Reset cluster** with 4 peers → all peers show the same hash (same database).
2. **Disconnect** all peers (offline mode).
3. On **A** run `INSERT INTO student (id, name, email) VALUES (3, 'Rahul', 'rahul@gmail.com')`.
   On **B** run `INSERT INTO student (id, name, email) VALUES (3, 'Tejas', 'rahul@gmail.com')`.
   On **C** run `DELETE FROM department WHERE id = 30`; on **D** run `INSERT INTO student VALUES (4, 'Neha', 'neha@x.com', 30)`.
   Each peer accepts its own statement; hashes now differ.
4. **Reconnect** all peers.
5. Press **Sync All**: the Synchronization panel shows operations before / exchanged / after, the delta size in bytes, and the
   number of conflicts found. Only the missing operations were transferred.
6. Open **Conflicts**: both conflicts with operations, HLCs, Peer IDs, the rule, the winner and the final action.
7. Read the human-readable explanation, e.g. *"Peer B's operation won because its HLC timestamp was greater…"*
8. Note **VALID** on every peer card: constraints were re-validated after the merge.
9. All peers show the **same hash**.
10. Press **Run Convergence Test** → table of `SYNC ORDER | FINAL HASH | VALID`; all hashes identical.
11. Fault injection: **Disconnect** C, let A/B/D work, let C work, press **Simulate Network Failure**, **Reconnect**, **Sync All**
    twice: the first attempt delivers only one operation, the retry ships only the rest.
12. **Performance** tab → **Run Benchmark** → four graphs (operations vs sync time, peers vs sync time, operations vs delta
    size, conflicts vs merge time) and the measurement table.

Closing line: *ANVIL allows relational databases to operate independently while offline and deterministically converge to the
same constraint-valid state after synchronization.*

## One-click demos (Demos tab)

| # | Demo | What it shows |
|---|---|---|
| 1 | Normal offline synchronization | no conflicts, identical hashes |
| 2 | UNIQUE conflict | HLC rule, then the Peer-ID tie-breaker with a frozen clock |
| 3 | Foreign key after DELETE | both FK policies, different but deterministic outcomes |
| 4 | Three-peer synchronization | A → B → C |
| 5 | Four-peer random order | four random orders, one hash |
| 6 | Disconnect / reconnect | offline work, network failure, resumed delta |
| 7 | Convergence proof | all 6 (3 peers) and 24 (4 peers) orders |
| 8 | Performance benchmark | delta vs full, graphs from real measurements |
