package com.anvil.backend.conflict;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.anvil.backend.constraint.FkPolicy;
import com.anvil.backend.operationlog.OpStatus;
import com.anvil.backend.peer.Peer;
import com.anvil.backend.simulation.Cluster;
import com.anvil.backend.simulation.SampleData;
import java.util.List;
import org.junit.jupiter.api.Test;

/** UNIQUE and FK-after-DELETE conflicts, HLC ordering and Peer-ID tie-breaking. */
class ConflictResolutionTest {

    private static Cluster twoPeers(FkPolicy policy) {
        Cluster c = new Cluster(2, policy);
        SampleData.bootstrap(c);
        return c;
    }

    private static List<Object> studentRow(Peer p, int id) {
        List<List<Object>> rows = p.execute("SELECT name, email FROM student WHERE id = " + id).rows();
        return rows.isEmpty() ? null : rows.get(0);
    }

    // ---------------------------------------------------------------- UNIQUE / PK

    @Test
    void uniqueCollisionGreaterHlcWins() {
        Cluster c = twoPeers(FkPolicy.CASCADE_DELETE);
        Peer a = c.peer("A");
        Peer b = c.peer("B");
        a.execute("INSERT INTO student (id, name, email) VALUES (3, 'Rahul', 'rahul@gmail.com')");
        b.execute("INSERT INTO student (id, name, email) VALUES (3, 'Tejas', 'rahul@gmail.com')");   // later => greater HLC
        c.syncAll();

        for (Peer p : c.peers()) {
            assertEquals(List.of("Tejas", "rahul@gmail.com"), studentRow(p, 3));
            assertTrue(p.isValid());
            Conflict k = p.replica().conflicts().iterator().next();
            assertEquals(ConflictRule.HLC_GREATER, k.rule());
            assertEquals("B", k.winner().peerId());
            assertEquals("A", k.loser().peerId());
            assertTrue(k.explanation().contains("Peer B's operation won because its HLC timestamp"));
            assertEquals(OpStatus.EVICTED, p.replica().statusOf(k.loser().opId()).status());
        }
        assertTrue(c.converged());
    }

    @Test
    void uniqueCollisionWithEqualHlcUsesPeerIdTieBreaker() {
        Cluster c = twoPeers(FkPolicy.CASCADE_DELETE);
        c.time().setStep(0);
        c.time().set(50_000);                               // frozen clock: both ops get the SAME HLC time
        Peer a = c.peer("A");
        Peer b = c.peer("B");
        b.execute("INSERT INTO student (id, name, email) VALUES (3, 'Tejas', 'rahul@gmail.com')");
        a.execute("INSERT INTO student (id, name, email) VALUES (3, 'Rahul', 'rahul@gmail.com')");
        c.syncAll();

        for (Peer p : c.peers()) {
            Conflict k = p.replica().conflicts().iterator().next();
            assertEquals(ConflictRule.PEER_ID_TIEBREAK, k.rule());
            assertEquals("B", k.winner().peerId());
            assertTrue(k.explanation().contains("same HLC timestamp"));
            assertTrue(k.explanation().contains("Peer B won because Peer B has the higher Peer ID."));
            assertEquals("Tejas", studentRow(p, 3).get(0));
        }
        assertTrue(c.converged());
    }

    @Test
    void sameEmailButDifferentKeysStillCollidesOnUnique() {
        Cluster c = twoPeers(FkPolicy.CASCADE_DELETE);
        c.peer("A").execute("INSERT INTO student (id, name, email) VALUES (4, 'Ann', 'same@x.com')");
        c.peer("B").execute("INSERT INTO student (id, name, email) VALUES (5, 'Bob', 'same@x.com')");
        c.syncAll();
        for (Peer p : c.peers()) {
            assertEquals(1, p.execute("SELECT * FROM student WHERE email = 'same@x.com'").rows().size());
            assertEquals(ConflictType.UNIQUE, p.replica().conflicts().iterator().next().type());
            assertTrue(p.isValid());
        }
        assertTrue(c.converged());
    }

    @Test
    void concurrentUpdatesToDifferentColumnsBothSurvive() {
        Cluster c = twoPeers(FkPolicy.CASCADE_DELETE);
        c.peer("A").execute("UPDATE student SET name = 'Asha K' WHERE id = 1");
        c.peer("B").execute("UPDATE student SET email = 'asha.new@college.edu' WHERE id = 1");
        c.syncAll();
        for (Peer p : c.peers()) {
            assertEquals(List.of("Asha K", "asha.new@college.edu"), studentRow(p, 1));
            assertTrue(p.replica().conflicts().isEmpty());
        }
    }

    @Test
    void concurrentUpdatesToTheSameColumnLastWriterWins() {
        Cluster c = twoPeers(FkPolicy.CASCADE_DELETE);
        c.peer("A").execute("UPDATE student SET name = 'FromA' WHERE id = 1");
        c.peer("B").execute("UPDATE student SET name = 'FromB' WHERE id = 1");   // later HLC
        c.syncAll();
        for (Peer p : c.peers()) assertEquals("FromB", studentRow(p, 1).get(0));
    }

    @Test
    void updateCollidingOnUniqueIsRejectedAndNeverEvictsARow() {
        Cluster c = twoPeers(FkPolicy.CASCADE_DELETE);
        c.peer("A").execute("INSERT INTO student (id, name, email) VALUES (3, 'New', 'taken@x.com')");
        c.peer("B").execute("UPDATE student SET email = 'taken@x.com' WHERE id = 2");
        c.syncAll();
        for (Peer p : c.peers()) {
            assertEquals("New", studentRow(p, 3).get(0));
            assertEquals("vikram@college.edu", studentRow(p, 2).get(1));
            Conflict k = p.replica().conflicts().iterator().next();
            assertEquals(ConflictRule.UPDATE_NEVER_EVICTS, k.rule());
            assertTrue(p.isValid());
        }
        assertTrue(c.converged());
    }

    @Test
    void deleteOnOnePeerAndUpdateOnAnotherDeleteWins() {
        Cluster c = twoPeers(FkPolicy.CASCADE_DELETE);
        c.peer("A").execute("UPDATE student SET name = 'Changed' WHERE id = 2");
        c.peer("B").execute("DELETE FROM student WHERE id = 2");
        c.syncAll();
        for (Peer p : c.peers()) assertEquals(null, studentRow(p, 2));
        assertTrue(c.converged());
    }

    // ---------------------------------------------------------------- FK after DELETE

    private void fkScenario(FkPolicy policy, boolean deleteFirst, boolean expectParentAndChildKept) {
        Cluster c = twoPeers(policy);
        Peer a = c.peer("A");
        Peer b = c.peer("B");
        if (deleteFirst) {
            a.execute("DELETE FROM department WHERE id = 30");
            b.execute("INSERT INTO student VALUES (3, 'Neha', 'neha@x.com', 30)");
        } else {
            b.execute("INSERT INTO student VALUES (3, 'Neha', 'neha@x.com', 30)");
            a.execute("DELETE FROM department WHERE id = 30");
        }
        c.syncAll();
        for (Peer p : c.peers()) {
            int depts = p.execute("SELECT * FROM department WHERE id = 30").rows().size();
            int studs = p.execute("SELECT * FROM student WHERE id = 3").rows().size();
            assertEquals(expectParentAndChildKept ? 1 : 0, depts);
            assertEquals(expectParentAndChildKept ? 1 : 0, studs);
            assertTrue(p.isValid());
            Conflict k = p.replica().conflicts().iterator().next();
            assertEquals(ConflictType.FOREIGN_KEY, k.type());
            assertTrue(k.explanation().startsWith("Foreign-key conflict detected:"));
            assertTrue(k.explanation().contains(policy.name()));
        }
        assertTrue(c.converged());
    }

    @Test
    void cascadePolicyParentDeleteAlwaysWins_deleteHasSmallerHlc() {
        fkScenario(FkPolicy.CASCADE_DELETE, true, false);
    }

    @Test
    void cascadePolicyParentDeleteAlwaysWins_deleteHasGreaterHlc() {
        fkScenario(FkPolicy.CASCADE_DELETE, false, false);
    }

    @Test
    void restrictPolicyEarlierOperationWins_deleteFirstRejectsChild() {
        fkScenario(FkPolicy.RESTRICT, true, false);
    }

    @Test
    void restrictPolicyEarlierOperationWins_childFirstRejectsDelete() {
        fkScenario(FkPolicy.RESTRICT, false, true);
    }

    @Test
    void cascadeFkConflictRecordsRuleAndStatuses() {
        Cluster c = twoPeers(FkPolicy.CASCADE_DELETE);
        c.peer("A").execute("DELETE FROM department WHERE id = 30");
        c.peer("B").execute("INSERT INTO student VALUES (3, 'Neha', 'neha@x.com', 30)");
        c.syncAll();
        Peer p = c.peer("A");
        Conflict k = p.replica().conflicts().iterator().next();
        assertEquals(ConflictRule.FK_CASCADE_DELETE_WINS, k.rule());
        assertEquals(OpStatus.REJECTED, p.replica().statusOf(k.opB().opId()).status());
        assertFalse(k.finalAction().isBlank());
    }

    @Test
    void deleteAfterSeeingTheChildIsNotReportedAsAConflict() {
        Cluster c = twoPeers(FkPolicy.CASCADE_DELETE);
        c.peer("B").execute("INSERT INTO student VALUES (3, 'Neha', 'neha@x.com', 30)");
        c.syncAll();                                              // A now knows the child
        c.peer("A").execute("DELETE FROM department WHERE id = 30");   // deliberate cascade
        c.syncAll();
        for (Peer p : c.peers()) {
            assertTrue(p.replica().conflicts().isEmpty());
            assertEquals(0, p.execute("SELECT * FROM student WHERE id = 3").rows().size());
        }
        assertTrue(c.converged());
    }
}
