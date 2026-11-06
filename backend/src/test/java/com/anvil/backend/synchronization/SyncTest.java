package com.anvil.backend.synchronization;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.anvil.backend.constraint.FkPolicy;
import com.anvil.backend.exception.PeerOfflineException;
import com.anvil.backend.peer.Peer;
import com.anvil.backend.simulation.Cluster;
import com.anvil.backend.simulation.SampleData;
import com.anvil.backend.synchronization.SyncEngine.Mode;
import com.anvil.backend.synchronization.SyncEngine.Status;
import java.util.List;
import org.junit.jupiter.api.Test;

class SyncTest {

    @Test
    void deltaSyncShipsOnlyMissingOperations() {
        Cluster c = new Cluster(2, FkPolicy.CASCADE_DELETE);
        Peer a = c.peer("A");
        a.execute("CREATE TABLE t (id INT PRIMARY KEY, v TEXT)");
        a.execute("INSERT INTO t VALUES (1, 'x')");
        a.execute("INSERT INTO t VALUES (2, 'y')");

        SyncReport first = c.exchange("A", "B").get(0);
        assertEquals(3, first.opsShipped());
        assertEquals(3, first.opsNew());
        assertEquals(0, first.opsBefore());
        assertEquals(3, first.opsAfter());

        SyncReport second = c.exchange("A", "B").get(0);
        assertEquals(0, second.opsShipped());                 // nothing missing -> empty delta

        a.execute("INSERT INTO t VALUES (3, 'z')");
        SyncReport third = c.exchange("A", "B").get(0);
        assertEquals(1, third.opsShipped());                  // only the new operation
        assertTrue(third.payloadBytes() < first.payloadBytes());
        assertEquals(a.stateHash(), c.peer("B").stateHash());
    }

    @Test
    void fullModeShipsTheWholeLogEveryTime() {
        Cluster c = new Cluster(2, FkPolicy.CASCADE_DELETE);
        c.setMode(Mode.FULL);
        c.peer("A").execute("CREATE TABLE t (id INT PRIMARY KEY)");
        c.peer("A").execute("INSERT INTO t VALUES (1)");
        c.exchange("A", "B");
        SyncReport again = c.exchange("A", "B").get(0);
        assertEquals(2, again.opsShipped());
        assertEquals(0, again.opsNew());
    }

    @Test
    void nPeerSynchronizationConvergesForTwoToFiveAndMorePeers() {
        for (int n : new int[] {2, 3, 4, 5, 8}) {
            Cluster c = new Cluster(n, FkPolicy.CASCADE_DELETE);
            SampleData.bootstrap(c);
            int k = 0;
            for (Peer p : c.peers()) {
                p.execute("INSERT INTO student VALUES (" + (100 + k) + ", 'S" + k + "', 's" + k + "@x.com', 10)");
                k++;
            }
            c.syncAll();
            assertTrue(c.converged());
            assertTrue(c.allValid());
            assertEquals(2 + n, c.peer("A").execute("SELECT * FROM student").rows().size());
        }
    }

    @Test
    void syncPeerPullsFromAndPushesToEveryOnlinePeer() {
        Cluster c = new Cluster(3, FkPolicy.CASCADE_DELETE);
        SampleData.bootstrap(c);
        c.peer("B").execute("INSERT INTO student VALUES (50, 'B', 'b@x.com', 10)");
        c.peer("C").execute("INSERT INTO student VALUES (51, 'C', 'c@x.com', 10)");
        c.syncPeer("A");
        // A ends with everything; C (contacted last) too. B was contacted before C, so it lacks C's row
        // until the next synchronization round.
        assertEquals(4, c.peer("A").execute("SELECT * FROM student").rows().size());
        assertEquals(4, c.peer("C").execute("SELECT * FROM student").rows().size());
        assertEquals(3, c.peer("B").execute("SELECT * FROM student").rows().size());
        c.syncPeer("A");
        assertTrue(c.converged());
    }

    @Test
    void offlinePeerWorksLocallyAndRejoinsLater() {
        Cluster c = new Cluster(4, FkPolicy.CASCADE_DELETE);
        SampleData.bootstrap(c);
        c.disconnect("C");
        c.peer("A").execute("INSERT INTO student VALUES (10, 'A10', 'a10@x.com', 10)");
        c.peer("B").execute("INSERT INTO student VALUES (11, 'B11', 'b11@x.com', 20)");
        c.peer("D").execute("UPDATE student SET name = 'D-edit' WHERE id = 1");
        c.peer("C").execute("INSERT INTO student VALUES (10, 'C10', 'c10@x.com', 10)");   // collides with A's id 10
        c.peer("C").execute("INSERT INTO student VALUES (12, 'C12', 'a10@x.com', 30)");   // collides with A's email

        c.syncAll();
        assertFalse(c.converged() && c.peer("C").stateHash().equals(c.peer("A").stateHash()));  // C still stale
        assertThrows(PeerOfflineException.class, () -> c.exchange("A", "C"));
        List<SyncReport> skipped = c.syncOrder(List.of("A", "C"));   // C is skipped silently
        assertTrue(skipped.size() <= 2);

        c.reconnect("C");
        c.syncAll();
        assertTrue(c.converged());
        assertTrue(c.allValid());
        assertTrue(c.peer("A").replica().conflicts().size() >= 1);   // C's id 10 evicted A's row
    }

    @Test
    void syncWithOfflinePeerIsReportedAsSkipped() {
        Cluster c = new Cluster(2, FkPolicy.CASCADE_DELETE);
        c.disconnect("B");
        SyncReport r = new SyncEngine().pull(c.peer("A"), c.peer("B"), Mode.DELTA, null);
        assertEquals(Status.SKIPPED_OFFLINE, r.status());
    }

    @Test
    void networkFailureDeliversPartiallyAndRetryShipsOnlyTheRest() {
        Cluster c = new Cluster(2, FkPolicy.CASCADE_DELETE);
        c.peer("A").executeScript(SampleData.SCHEMA);                 // 7 operations
        c.fault().arm(1, 3);                                          // fail once after 3 operations
        SyncReport failed = c.exchange("A", "B").get(0);
        assertEquals(Status.FAILED_NETWORK, failed.status());
        assertEquals(3, c.peer("B").log().size());
        assertTrue(c.peer("B").isValid());                            // partial state is still consistent

        SyncReport retry = c.exchange("A", "B").get(0);
        assertEquals(Status.OK, retry.status());
        assertEquals(4, retry.opsShipped());                          // only the remaining 4, not all 7
        assertEquals(c.peer("A").stateHash(), c.peer("B").stateHash());
    }

    @Test
    void clockOfReceiverAdvancesPastReceivedOperations() {
        Cluster c = new Cluster(2, FkPolicy.CASCADE_DELETE);
        c.time().set(1_000_000);
        c.peer("A").execute("CREATE TABLE t (id INT PRIMARY KEY)");
        c.time().set(5);                                              // B's wall clock is far behind
        c.exchange("A", "B");
        c.peer("B").execute("INSERT INTO t VALUES (1)");
        long bTime = c.peer("B").log().allOps().stream().filter(o -> o.peerId().equals("B")).findFirst().get().hlc().physical();
        assertTrue(bTime >= 1_000_000);
    }
}
