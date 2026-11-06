package com.anvil.backend.benchmark.suite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.anvil.backend.operationlog.OpType;
import com.anvil.backend.operationlog.Operation;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Properties of the seeded conflict workload that the benchmark conclusions depend on. */
@Tag("benchmark")
class OfflineWorkloadTest {

    /** Regression: peer B's private ids once overlapped the contested hot ids, creating unintended conflicts. */
    @Test
    void privateIdsNeverCollideWithHotIdsOrWithEachOther() {
        ClusterSnapshot snap = ClusterSnapshot.build(16, 300, 400, 3);
        Map<Long, String> privateOwner = new HashMap<>();
        Set<Long> hotIds = new HashSet<>();
        for (int i = 0; i < 16; i++) {
            String peer = String.valueOf((char) ('A' + i));
            for (Operation op : snap.ownOps(peer)) {
                if (op.type() != OpType.INSERT || ((Number) op.key()).longValue() < 1_000_000) continue;   // base rows have small ids
                long id = ((Number) op.key()).longValue();
                String email = String.valueOf(op.fields().get("email"));
                if (email.startsWith("hot") && id >= OfflineWorkload.HOT_BASE) {
                    hotIds.add(id);
                } else if (email.startsWith("p")) {                       // an "insert_unique" statement
                    assertTrue(id < OfflineWorkload.HOT_BASE, "a private id reached the hot range: " + id);
                    String previous = privateOwner.put(id, peer);
                    assertEquals(null, previous, "private id " + id + " used by two peers (" + previous + ", " + peer + ")");
                }
            }
        }
        assertFalse(hotIds.isEmpty());
        for (long id : privateOwner.keySet()) assertFalse(hotIds.contains(id));
    }

    @Test
    void allThreeConflictTypesAppearForTheDocumentedStatementMix() {
        ClusterSnapshot snap = ClusterSnapshot.build(4, 1_000, 200, 42);
        var c = snap.restore();
        c.syncAll();
        Set<String> types = new HashSet<>();
        c.peers().get(0).replica().conflicts().forEach(k -> types.add(k.type().name()));
        assertEquals(Set.of("PRIMARY_KEY", "UNIQUE", "FOREIGN_KEY"), types);
    }

    @Test
    void sameSeedSamePreSyncStateDifferentSeedDifferentState() {
        assertEquals(ClusterSnapshot.build(3, 200, 80, 9).preSyncHashes(), ClusterSnapshot.build(3, 200, 80, 9).preSyncHashes());
        assertFalse(ClusterSnapshot.build(3, 200, 80, 9).preSyncHashes().equals(ClusterSnapshot.build(3, 200, 80, 10).preSyncHashes()));
    }
}
