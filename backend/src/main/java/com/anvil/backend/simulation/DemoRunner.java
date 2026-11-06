package com.anvil.backend.simulation;

import com.anvil.backend.benchmark.BenchmarkRunner;
import com.anvil.backend.conflict.Conflict;
import com.anvil.backend.constraint.FkPolicy;
import com.anvil.backend.exception.AnvilException;
import com.anvil.backend.exception.ResourceNotFoundException;
import com.anvil.backend.peer.Peer;
import com.anvil.backend.simulation.ConvergenceHarness.OrderResult;
import com.anvil.backend.simulation.ConvergenceHarness.Report;
import com.anvil.backend.synchronization.SyncReport;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** The eight predefined demonstration scenarios. Each is deterministic and self-contained. */
public final class DemoRunner {
    private DemoRunner() {
    }

    public static final String ANVIL_MESSAGE = "ANVIL allows relational databases to operate independently while offline "
            + "and deterministically converge to the same constraint-valid state after synchronization.";

    public record DemoInfo(int id, String title, String description) {
    }

    public static List<DemoInfo> catalog() {
        return List.of(
                new DemoInfo(1, "Normal offline synchronization", "Two peers work offline on different rows, then synchronize without conflicts."),
                new DemoInfo(2, "UNIQUE conflict", "Two peers insert the same key and email offline; HLC and the Peer-ID tie-breaker decide."),
                new DemoInfo(3, "Foreign key after DELETE", "A parent row is deleted on one peer while another peer inserts a child; both FK policies shown."),
                new DemoInfo(4, "Three-peer synchronization", "A, B and C make independent changes and synchronize along A → B → C."),
                new DemoInfo(5, "Four-peer random sync order", "Four peers with random workloads synchronize in different random orders."),
                new DemoInfo(6, "Peer disconnect / reconnect", "Peer C goes offline, everyone keeps working, C rejoins and the accumulated deltas are merged."),
                new DemoInfo(7, "Convergence proof", "The same offline work is synchronized in every possible order; all final hashes must be identical."),
                new DemoInfo(8, "Performance benchmark", "Delta-only synchronization versus full synchronization, measured for real, with graphs."));
    }

    public static DemoResult run(int id) {
        return switch (id) {
            case 1 -> demo1();
            case 2 -> demo2();
            case 3 -> demo3();
            case 4 -> demo4();
            case 5 -> demo5();
            case 6 -> demo6();
            case 7 -> demo7();
            case 8 -> demo8();
            default -> throw new ResourceNotFoundException("Unknown demo " + id);
        };
    }

    /** The conflicting offline work used by demo 7 and the tests (3 peers: A, B, C). */
    public static void conflictScenario(Cluster c) {
        SampleData.bootstrap(c);
        c.peer("A").execute("INSERT INTO student (id, name, email) VALUES (3, 'Rahul', 'rahul@gmail.com')");
        c.peer("B").execute("INSERT INTO student (id, name, email) VALUES (3, 'Tejas', 'rahul@gmail.com')");
        c.peer("A").execute("DELETE FROM department WHERE id = 30");
        c.peer("C").execute("INSERT INTO student VALUES (4, 'Neha', 'neha@x.com', 30)");
        c.peer("B").execute("UPDATE student SET name = 'Vikram S' WHERE id = 2");
        c.peer("C").execute("UPDATE student SET email = 'v@x.com' WHERE id = 2");
    }

    // ------------------------------------------------------------------ helpers

    private static final class Log {
        final List<String> steps = new ArrayList<>();
        final List<SyncReport> reports = new ArrayList<>();
        int n = 1;

        void step(String text) {
            steps.add("STEP " + (n++) + ": " + text);
        }

        void note(String text) {
            steps.add("        " + text);
        }

        void sql(Peer p, String sql) {
            try {
                p.execute(sql);
                note("Peer " + p.id() + " > " + sql + "   [accepted]");
            } catch (AnvilException e) {
                note("Peer " + p.id() + " > " + sql + "   [REJECTED locally: " + e.getMessage() + "]");
            }
        }

        void sync(List<SyncReport> rs) {
            reports.addAll(rs);
            for (SyncReport r : rs) {
                note("sync " + r.from() + " → " + r.to() + ": " + r.status() + ", shipped " + r.opsShipped()
                        + " op(s), new " + r.opsNew() + ", " + r.payloadBytes() + " bytes, "
                        + r.newConflicts().size() + " new conflict(s)");
            }
        }

        void hashes(Cluster c) {
            for (Peer p : c.peers()) {
                note("Peer " + p.id() + ": " + p.log().size() + " ops, hash " + PeerSummary.of(p).shortHash() + ", valid=" + p.isValid());
            }
        }
    }

    private static List<PeerSummary> summaries(Cluster c) {
        return c.peers().stream().map(PeerSummary::of).toList();
    }

    private static List<Conflict> conflictsOf(Cluster c) {
        // all converged peers hold the same conflict set; the first online peer is representative
        return new ArrayList<>(c.peers().get(0).replica().conflicts());
    }

    private static DemoResult result(int id, String title, boolean success, Log log, List<DemoResult.Group> groups,
                                     List<Conflict> conflicts, Report conv, BenchmarkRunner.Report bench, String message) {
        return new DemoResult(id, title, success, log.steps, groups, conflicts, log.reports, conv, bench, message);
    }

    // ------------------------------------------------------------------ demos

    private static DemoResult demo1() {
        Log log = new Log();
        Cluster c = new Cluster(2, FkPolicy.CASCADE_DELETE);
        log.step("Create peers A and B; A creates the schema and sample data; they synchronize.");
        SampleData.bootstrap(c);
        log.hashes(c);
        log.step("Disconnect both peers (they keep working locally).");
        c.disconnect("A");
        c.disconnect("B");
        log.step("Each peer executes different SQL while offline.");
        log.sql(c.peer("A"), "INSERT INTO student VALUES (3, 'Neha', 'neha@college.edu', 10)");
        log.sql(c.peer("B"), "INSERT INTO student VALUES (4, 'Karan', 'karan@college.edu', 20)");
        log.sql(c.peer("B"), "UPDATE student SET name = 'Vikram S' WHERE id = 2");
        log.hashes(c);
        boolean differ = !c.peer("A").stateHash().equals(c.peer("B").stateHash());
        log.note("States differ before synchronization: " + differ);
        log.step("Reconnect and exchange only the missing operations (delta).");
        c.reconnect("A");
        c.reconnect("B");
        log.sync(c.exchange("A", "B"));
        log.step("Constraints are re-validated and the hashes compared.");
        log.hashes(c);
        boolean ok = differ && c.converged() && c.allValid() && conflictsOf(c).isEmpty();
        return result(1, "Normal offline synchronization", ok, log, List.of(new DemoResult.Group("After synchronization", summaries(c))),
                conflictsOf(c), null, null, ok ? "Both peers hold the same 4 students; no conflicts were needed." : "UNEXPECTED RESULT");
    }

    private static DemoResult demo2() {
        Log log = new Log();
        List<DemoResult.Group> groups = new ArrayList<>();
        List<Conflict> conflicts = new ArrayList<>();
        boolean ok = true;
        for (int variant = 1; variant <= 2; variant++) {
            boolean tie = variant == 2;
            Cluster c = new Cluster(2, FkPolicy.CASCADE_DELETE);
            SampleData.bootstrap(c);
            log.step(tie ? "CASE B — equal HLC: freeze the clock so both inserts get the SAME timestamp."
                    : "CASE A — different HLC: Peer A acts first, Peer B acts later.");
            if (tie) {
                c.time().setStep(0);
                c.time().set(900_000);
            }
            c.disconnect("A");
            c.disconnect("B");
            if (tie) {
                log.sql(c.peer("B"), "INSERT INTO student (id, name, email) VALUES (3, 'Tejas', 'rahul@gmail.com')");
                log.sql(c.peer("A"), "INSERT INTO student (id, name, email) VALUES (3, 'Rahul', 'rahul@gmail.com')");
            } else {
                log.sql(c.peer("A"), "INSERT INTO student (id, name, email) VALUES (3, 'Rahul', 'rahul@gmail.com')");
                log.sql(c.peer("B"), "INSERT INTO student (id, name, email) VALUES (3, 'Tejas', 'rahul@gmail.com')");
            }
            c.reconnect("A");
            c.reconnect("B");
            log.step("Reconnect and synchronize; ANVIL detects the conflict and applies the deterministic rule.");
            log.sync(c.exchange("A", "B"));
            Conflict k = conflictsOf(c).isEmpty() ? null : conflictsOf(c).get(0);
            if (k != null) {
                for (String line : k.explanation().split("\n")) log.note(line);
                conflicts.add(k);
            }
            log.note("Final students: " + c.peer("A").execute("SELECT id, name, email FROM student ORDER BY id").rows());
            log.hashes(c);
            ok &= k != null && k.winner().peerId().equals("B") && c.converged() && c.allValid()
                    && k.rule() == (tie ? com.anvil.backend.conflict.ConflictRule.PEER_ID_TIEBREAK : com.anvil.backend.conflict.ConflictRule.HLC_GREATER);
            groups.add(new DemoResult.Group(tie ? "Case B (tie)" : "Case A (HLC)", summaries(c)));
        }
        return result(2, "UNIQUE conflict", ok, log, groups, conflicts, null, null,
                ok ? "Both peers kept Tejas's row; the conflicting operation of Peer A was rejected deterministically." : "UNEXPECTED RESULT");
    }

    private static DemoResult demo3() {
        Log log = new Log();
        List<DemoResult.Group> groups = new ArrayList<>();
        List<Conflict> conflicts = new ArrayList<>();
        boolean ok = true;
        for (FkPolicy policy : FkPolicy.values()) {
            Cluster c = new Cluster(2, policy);
            SampleData.bootstrap(c);
            boolean childFirst = policy == FkPolicy.RESTRICT;
            log.step("Policy " + policy + ": Peer A deletes department 30 while Peer B inserts a student that references it"
                    + (childFirst ? " (here Peer B acts FIRST, so its insert has the smaller HLC)." : "."));
            if (childFirst) {
                log.sql(c.peer("B"), "INSERT INTO student VALUES (3, 'Neha', 'neha@x.com', 30)");
                log.sql(c.peer("A"), "DELETE FROM department WHERE id = 30");
            } else {
                log.sql(c.peer("A"), "DELETE FROM department WHERE id = 30");
                log.sql(c.peer("B"), "INSERT INTO student VALUES (3, 'Neha', 'neha@x.com', 30)");
            }
            log.sync(c.exchange("A", "B"));
            Conflict k = conflictsOf(c).isEmpty() ? null : conflictsOf(c).get(0);
            if (k != null) {
                for (String line : k.explanation().split("\n")) log.note(line);
                conflicts.add(k);
            }
            log.note("Department 30 exists: " + !c.peer("A").execute("SELECT * FROM department WHERE id = 30").rows().isEmpty()
                    + ", student 3 exists: " + !c.peer("A").execute("SELECT * FROM student WHERE id = 3").rows().isEmpty());
            log.hashes(c);
            ok &= k != null && c.converged() && c.allValid();
            groups.add(new DemoResult.Group("Policy " + policy, summaries(c)));
        }
        return result(3, "Foreign key after DELETE", ok, log, groups, conflicts, null, null,
                ok ? "CASCADE_DELETE: the parent delete won. RESTRICT: the earlier operation (the child insert) won and the delete was rejected. Both peers agree and the database is constraint-valid in each case." : "UNEXPECTED RESULT");
    }

    private static DemoResult demo4() {
        Log log = new Log();
        Cluster c = new Cluster(3, FkPolicy.CASCADE_DELETE);
        log.step("Three peers share the same starting database.");
        SampleData.bootstrap(c);
        log.step("Each peer makes independent changes while offline.");
        log.sql(c.peer("A"), "INSERT INTO student VALUES (3, 'Neha', 'neha@x.com', 10)");
        log.sql(c.peer("B"), "INSERT INTO student VALUES (4, 'Karan', 'karan@x.com', 20)");
        log.sql(c.peer("C"), "INSERT INTO student VALUES (5, 'Isha', 'isha@x.com', 30)");
        log.sql(c.peer("C"), "UPDATE student SET name = 'Asha K' WHERE id = 1");
        log.step("Synchronize along A → B → C (and back).");
        log.sync(c.syncOrder(List.of("A", "B", "C")));
        log.hashes(c);
        boolean ok = c.converged() && c.allValid();
        return result(4, "Three-peer synchronization", ok, log, List.of(new DemoResult.Group("Final state", summaries(c))),
                conflictsOf(c), null, null, ok ? "All three peers reached the same hash." : "UNEXPECTED RESULT");
    }

    private static DemoResult demo5() {
        Log log = new Log();
        Consumer<Cluster> work = c -> {
            SampleData.bootstrap(c);
            RandomWorkload.run(c, 7, 10);
        };
        log.step("Four peers receive random conflicting workloads (seed 7, 10 statements each).");
        List<List<String>> orders = ConvergenceHarness.randomOrders(List.of("A", "B", "C", "D"), 4, 2024);
        Report report = ConvergenceHarness.run(4, FkPolicy.CASCADE_DELETE, work, orders);
        log.step("The identical work is synchronized in 4 different random orders.");
        for (OrderResult r : report.results()) {
            log.note(r.orderText() + "  →  " + ConvergenceHarness.shortHash(r.finalHash()) + "  valid=" + r.valid());
        }
        Cluster shown = new Cluster(4, FkPolicy.CASCADE_DELETE);
        work.accept(shown);
        log.step("Live view of the first order " + String.join(" → ", orders.get(0)) + ":");
        log.sync(shown.syncOrder(orders.get(0)));
        log.hashes(shown);
        boolean ok = report.identicalAcrossOrders() && report.allValid() && shown.converged();
        return result(5, "Four-peer random sync order", ok, log, List.of(new DemoResult.Group("Final state", summaries(shown))),
                conflictsOf(shown), report, null, ok ? "Every random order produced the same final hash." : "UNEXPECTED RESULT");
    }

    private static DemoResult demo6() {
        Log log = new Log();
        Cluster c = new Cluster(4, FkPolicy.CASCADE_DELETE);
        log.step("Start with 4 synchronized peers.");
        SampleData.bootstrap(c);
        log.hashes(c);
        log.step("Disconnect Peer C.");
        c.disconnect("C");
        log.step("A, B and D continue working and synchronize with each other.");
        log.sql(c.peer("A"), "INSERT INTO student VALUES (3, 'Neha', 'neha@x.com', 10)");
        log.sql(c.peer("B"), "INSERT INTO student VALUES (4, 'Karan', 'karan@x.com', 20)");
        log.sql(c.peer("D"), "UPDATE student SET name = 'Asha K' WHERE id = 1");
        log.sync(c.syncAll());
        log.step("Peer C works independently while offline (and creates conflicts).");
        log.sql(c.peer("C"), "INSERT INTO student VALUES (3, 'Chirag', 'chirag@x.com', 10)");
        log.sql(c.peer("C"), "INSERT INTO student VALUES (9, 'Meera', 'karan@x.com', 20)");
        log.sql(c.peer("C"), "DELETE FROM department WHERE id = 30");
        log.hashes(c);
        boolean divergedWhileOffline = !c.peer("C").stateHash().equals(c.peer("A").stateHash());
        log.note("C differs from the others while disconnected: " + divergedWhileOffline);
        log.step("Simulate a temporary network failure: the first sync attempt drops after delivering just 1 operation.");
        c.reconnect("C");
        c.fault().arm(1, 1);
        log.sync(c.exchange("A", "C"));
        log.step("Retry: only the operations that are still missing are transferred.");
        log.sync(c.exchange("A", "C"));
        log.step("Synchronize everyone and re-validate constraints.");
        log.sync(c.syncAll());
        log.hashes(c);
        boolean ok = divergedWhileOffline && c.converged() && c.allValid();
        return result(6, "Peer disconnect / reconnect", ok, log, List.of(new DemoResult.Group("After reconnection", summaries(c))),
                conflictsOf(c), null, null, ok ? "All 4 peers converged after the fault; the failed transfer was resumed from the watermark." : "UNEXPECTED RESULT");
    }

    private static DemoResult demo7() {
        Log log = new Log();
        log.step("Three peers perform the SAME conflicting offline work (UNIQUE, PK and FK conflicts).");
        List<List<String>> orders = ConvergenceHarness.permutations(List.of("A", "B", "C"));
        Report r3 = ConvergenceHarness.run(3, FkPolicy.CASCADE_DELETE, DemoRunner::conflictScenario, orders);
        log.step("Synchronize in all " + orders.size() + " possible orders and hash the final state.");
        log.note(String.format("%-12s %-14s %s", "SYNC ORDER", "FINAL HASH", "VALID"));
        for (OrderResult o : r3.results()) {
            log.note(String.format("%-12s %-14s %s", o.orderText().replace(" → ", "→"), ConvergenceHarness.shortHash(o.finalHash()), o.valid() ? "YES" : "NO"));
        }
        List<List<String>> orders4 = ConvergenceHarness.permutations(List.of("A", "B", "C", "D"));
        Report r4 = ConvergenceHarness.run(4, FkPolicy.CASCADE_DELETE, c -> {
            conflictScenario(c);
            c.peer("D").execute("INSERT INTO student (id, name, email) VALUES (3, 'Dev', 'rahul@gmail.com')");
        }, orders4);
        log.step("Repeat with 4 peers and all " + orders4.size() + " orders: identical hashes = " + r4.identicalAcrossOrders()
                + ", all valid = " + r4.allValid());
        boolean ok = r3.identicalAcrossOrders() && r3.allValid() && r4.identicalAcrossOrders() && r4.allValid();
        Cluster shown = new Cluster(3, FkPolicy.CASCADE_DELETE);
        conflictScenario(shown);
        shown.syncAll();
        return result(7, "Convergence proof", ok, log, List.of(new DemoResult.Group("Final state", summaries(shown))),
                conflictsOf(shown), r3, null, ok ? ANVIL_MESSAGE : "UNEXPECTED RESULT");
    }

    private static DemoResult demo8() {
        Log log = new Log();
        log.step("Run the benchmark: real workloads, DELTA versus FULL synchronization (quick configuration).");
        BenchmarkRunner.Report rep = BenchmarkRunner.run(BenchmarkRunner.Config.quick());
        log.note(rep.measurements().size() + " measurements taken; graphs generated from them.");
        boolean ok = rep.measurements().stream().allMatch(m -> m.converged() && m.valid());
        log.note("All measured runs converged and were constraint-valid: " + ok);
        return result(8, "Performance benchmark", ok, log, List.of(), List.of(), null, rep,
                "See the graphs and the measurement table; every value comes from actual execution.");
    }
}
