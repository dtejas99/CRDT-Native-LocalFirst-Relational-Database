package com.anvil.backend.benchmark.suite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.anvil.backend.constraint.FkPolicy;
import com.anvil.backend.operationlog.Operation;
import com.anvil.backend.peer.Peer;
import com.anvil.backend.simulation.Cluster;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The benchmark's correctness checks must be able to FAIL, otherwise they prove nothing. */
class ValidationTest {

    @Test
    void aFailedCheckMakesTheWholeRunInvalidAndIsVisibleInTheOutput() {
        Validation v = new Validation();
        v.add("good", true, "ok");
        assertTrue(v.allPassed());
        v.add("bad", false, "diverged");
        assertFalse(v.allPassed());
        assertTrue(v.toTable().toCsv().contains("bad,false,diverged"));
    }

    @Test
    void withholdingOneAcceptedOperationChangesTheFinalStateHash() {
        // If a synchronization strategy silently lost an operation, the equivalence check (hash equality) must notice.
        ClusterSnapshot snap = ClusterSnapshot.build(3, 200, 60, 11);
        Cluster complete = snap.restore();
        complete.syncAll();

        List<Operation> bOps = snap.ownOps("B");
        int victim = -1;
        for (int i = 0; i < bOps.size(); i++) {
            Operation o = bOps.get(i);
            if (o.type() == com.anvil.backend.operationlog.OpType.INSERT && String.valueOf(o.fields().get("email")).startsWith("p1-")) {
                victim = i;
                break;
            }
        }
        assertTrue(victim >= 0, "workload should contain an accepted unique insert by peer B");
        Cluster lossy = new Cluster(3, FkPolicy.CASCADE_DELETE);
        lossy.peer("A").receive(snap.ownOps("A"));
        lossy.peer("B").receive(snap.baseOps());
        lossy.peer("B").receive(bOps.subList(0, victim));            // B's operations from the victim onwards never arrive
        lossy.peer("C").receive(snap.baseOps());
        lossy.peer("C").receive(snap.ownOps("C"));
        lossy.syncAll();

        assertTrue(lossy.converged() && lossy.allValid());            // internally consistent ...
        assertFalse(lossy.peer("A").stateHash().equals(complete.peer("A").stateHash()),
                "... but it must differ from the complete cluster, and the benchmark's hash comparison must expose that");
    }

    @Test
    void partialSyncLeavesPeersDivergent() {
        ClusterSnapshot snap = ClusterSnapshot.build(4, 200, 60, 5);
        Cluster c = snap.restore();
        assertFalse(c.converged());
        c.exchange("A", "B");
        assertFalse(c.converged());
        c.syncAll();
        assertTrue(c.converged());
        assertEquals(FkPolicy.CASCADE_DELETE, c.policy());
    }
}
