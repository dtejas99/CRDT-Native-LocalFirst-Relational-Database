package com.anvil.backend.simulation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.anvil.backend.constraint.FkPolicy;
import com.anvil.backend.peer.Peer;
import com.anvil.backend.simulation.ConvergenceHarness.OrderResult;
import com.anvil.backend.simulation.ConvergenceHarness.Report;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * Convergence proof: identical offline work, different synchronization orders,
 * identical final hash on every peer, and every final state is constraint-valid.
 */
class ConvergenceTest {

    /** A hand-written scenario with a UNIQUE conflict, a PK conflict and an FK-after-delete conflict. */
    private static final Consumer<Cluster> CONFLICT_WORK = c -> {
        SampleData.bootstrap(c);
        c.peer("A").execute("INSERT INTO student (id, name, email) VALUES (3, 'Rahul', 'rahul@gmail.com')");
        c.peer("B").execute("INSERT INTO student (id, name, email) VALUES (3, 'Tejas', 'rahul@gmail.com')");
        c.peer("A").execute("DELETE FROM department WHERE id = 30");
        c.peer("C").execute("INSERT INTO student VALUES (4, 'Neha', 'neha@x.com', 30)");
        c.peer("B").execute("UPDATE student SET name = 'Vikram S' WHERE id = 2");
        c.peer("C").execute("UPDATE student SET email = 'v@x.com' WHERE id = 2");
    };

    private static void assertConverged(Report r) {
        for (OrderResult o : r.results()) {
            assertTrue(o.allPeersEqual(), "peers diverged for order " + o.orderText());
            assertTrue(o.valid(), "invalid state for order " + o.orderText());
        }
        assertTrue(r.identicalAcrossOrders(), "different orders gave different hashes");
        assertTrue(r.allValid());
    }

    @Test
    void threePeersAllSixSyncOrdersGiveTheSameHash() {
        List<List<String>> orders = ConvergenceHarness.permutations(List.of("A", "B", "C"));
        assertEquals(6, orders.size());
        Report r = ConvergenceHarness.run(3, FkPolicy.CASCADE_DELETE, CONFLICT_WORK, orders);
        assertConverged(r);
    }

    @Test
    void sameScenarioUnderRestrictPolicyAlsoConverges() {
        Report r = ConvergenceHarness.run(3, FkPolicy.RESTRICT, CONFLICT_WORK,
                ConvergenceHarness.permutations(List.of("A", "B", "C")));
        assertConverged(r);
    }

    @Test
    void theSpecExampleOrdersABC_CAB_BCA() {
        Report r = ConvergenceHarness.run(3, FkPolicy.CASCADE_DELETE, CONFLICT_WORK,
                List.of(List.of("A", "B", "C"), List.of("C", "A", "B"), List.of("B", "C", "A")));
        assertConverged(r);
        assertEquals(3, r.results().size());
    }

    @Test
    void fourPeersAll24OrdersConverge() {
        Consumer<Cluster> work = c -> {
            CONFLICT_WORK.accept(c);
            c.peer("D").execute("INSERT INTO student (id, name, email) VALUES (3, 'Dev', 'rahul@gmail.com')");
            c.peer("D").execute("UPDATE student SET department_id = 20 WHERE id = 1");
        };
        List<List<String>> orders = ConvergenceHarness.permutations(List.of("A", "B", "C", "D"));
        assertEquals(24, orders.size());
        assertConverged(ConvergenceHarness.run(4, FkPolicy.CASCADE_DELETE, work, orders));
    }

    @Test
    void fivePeersRandomOrdersConverge() {
        Consumer<Cluster> work = c -> {
            SampleData.bootstrap(c);
            for (Peer p : c.peers()) {
                p.execute("INSERT INTO student (id, name, email) VALUES (9, '" + p.id() + "', 'shared@x.com')");
            }
        };
        List<List<String>> orders = ConvergenceHarness.randomOrders(List.of("A", "B", "C", "D", "E"), 15, 42);
        Report r = ConvergenceHarness.run(5, FkPolicy.CASCADE_DELETE, work, orders);
        assertConverged(r);
    }

    @Test
    void randomWorkloadsConvergeForManySeedsAndBothPolicies() {
        for (FkPolicy policy : FkPolicy.values()) {
            for (long seed = 1; seed <= 40; seed++) {
                final long s = seed;
                Consumer<Cluster> work = c -> {
                    SampleData.bootstrap(c);
                    RandomWorkload.run(c, s, 14);
                };
                Report r = ConvergenceHarness.run(3, policy, work, ConvergenceHarness.permutations(List.of("A", "B", "C")));
                assertConverged(r);
            }
        }
    }

    @Test
    void randomWorkloadsOnFourPeersWithRandomOrders() {
        for (long seed = 100; seed < 115; seed++) {
            final long s = seed;
            Consumer<Cluster> work = c -> {
                SampleData.bootstrap(c);
                RandomWorkload.run(c, s, 12);
            };
            assertConverged(ConvergenceHarness.run(4, FkPolicy.CASCADE_DELETE, work,
                    ConvergenceHarness.randomOrders(List.of("A", "B", "C", "D"), 8, s)));
        }
    }

    @Test
    void partialSyncsInterleavedWithMoreWorkStillConverge() {
        for (long seed = 1; seed <= 25; seed++) {
            Cluster c = new Cluster(4, FkPolicy.CASCADE_DELETE);
            SampleData.bootstrap(c);
            RandomWorkload.run(c, seed, 6);
            c.exchange("A", "B");
            RandomWorkload.run(c, seed + 1000, 6);
            c.exchange("C", "D");
            c.exchange("B", "C");
            RandomWorkload.run(c, seed + 2000, 6);
            c.syncRandom(seed);
            assertTrue(c.converged(), "seed " + seed);
            assertTrue(c.allValid(), "seed " + seed);
        }
    }

    @Test
    void harnessCanTestTheOperationsOfALiveCluster() {
        Cluster live = new Cluster(3, FkPolicy.CASCADE_DELETE);
        CONFLICT_WORK.accept(live);
        Report r = ConvergenceHarness.fromCluster(live, ConvergenceHarness.permutations(live.peerIds()));
        assertConverged(r);
        live.syncAll();
        assertEquals(live.peer("A").stateHash(), r.results().get(0).finalHash());
    }

    @Test
    void duplicateAndReorderedDeliveryDoesNotChangeTheState() {
        Cluster c = new Cluster(3, FkPolicy.CASCADE_DELETE);
        CONFLICT_WORK.accept(c);
        c.syncAll();
        String hash = c.peer("A").stateHash();
        c.peer("B").receive(c.peer("A").log().allOps());       // duplicates: idempotent
        c.peer("A").receive(c.peer("B").log().allOps());
        assertEquals(hash, c.peer("A").stateHash());
        assertEquals(hash, c.peer("B").stateHash());
    }
}
