package com.anvil.backend.benchmark.suite;

import com.anvil.backend.exception.AnvilException;
import com.anvil.backend.peer.Peer;
import com.anvil.backend.simulation.Cluster;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/**
 * Seeded offline workload that deliberately provokes all three conflict types between peers.
 * Per statement a peer draws (percentages of the statements):
 * <pre>
 *  40%  INSERT student, globally unique id and email           (no conflict)
 *  15%  INSERT student with a SHARED hot id + hot email        (PRIMARY KEY + UNIQUE conflict between peers)
 *  10%  INSERT student with a unique id but a hot email        (UNIQUE conflict)
 *  15%  UPDATE name of a base student                          (LWW; concurrent writes to the same cell)
 *   7%  UPDATE email of a base student to a hot email          (UPDATE vs UNIQUE: rejected on merge)
 *   7%  DELETE a base student
 *   6%  DELETE one of the "volatile" departments               (FK conflict with other peers' inserts, cascades)
 * </pre>
 * A statement a peer rejects locally (its own constraints) is simply not recorded, as for a real user.
 */
public final class OfflineWorkload {
    private OfflineWorkload() {
    }

    /**
     * Ids of the contested "hot" students. Deliberately far above every peer's private id range
     * (peer k uses 1,000,000 * (k+1) + n): an earlier version used 2,000,000 + j, which collided with the
     * second peer's supposedly conflict-free ids (regression test: OfflineWorkloadTest).
     */
    public static final long HOT_BASE = 900_000_000L;

    public record Outcome(int attempted, int accepted, Map<String, Integer> acceptedByKind) {
    }

    public static Outcome run(Cluster c, int baseStudents, int opsPerPeer, long seed) {
        int d = BenchSchema.departments(baseStudents);
        int volatileDepts = Math.max(2, d / 10);
        int hot = Math.max(5, opsPerPeer / 10);
        Map<String, Integer> byKind = new TreeMap<>();
        int attempted = 0;
        int accepted = 0;
        int peerIndex = 0;
        for (Peer p : c.peers()) {
            Random r = new Random(seed * 1_000_003L + peerIndex);
            long uniq = 0;
            for (int k = 0; k < opsPerPeer; k++) {
                int roll = r.nextInt(100);
                String kind;
                String sql;
                long id = 1_000_000L * (peerIndex + 1) + uniq;
                int j = r.nextInt(hot);
                int dept = 1 + r.nextInt(d);
                if (roll < 40) {
                    kind = "insert_unique";
                    sql = "INSERT INTO student VALUES (" + id + ", 'n" + id + "', 'p" + peerIndex + "-" + uniq + "@bench.edu', " + dept + ")";
                    uniq++;
                } else if (roll < 55) {
                    kind = "insert_hot_key";
                    sql = "INSERT INTO student VALUES (" + (HOT_BASE + j) + ", 'hot" + peerIndex + "-" + j + "', 'hot" + j + "@bench.edu', " + dept + ")";
                } else if (roll < 65) {
                    kind = "insert_hot_email";
                    sql = "INSERT INTO student VALUES (" + id + ", 'n" + id + "', 'hot" + j + "@bench.edu', " + dept + ")";
                    uniq++;
                } else if (roll < 80) {
                    kind = "update_name";
                    sql = "UPDATE student SET name = 'upd" + peerIndex + "-" + k + "' WHERE id = " + (1 + r.nextInt(baseStudents));
                } else if (roll < 87) {
                    kind = "update_hot_email";
                    sql = "UPDATE student SET email = 'hot" + j + "@bench.edu' WHERE id = " + (1 + r.nextInt(baseStudents));
                } else if (roll < 94) {
                    kind = "delete_student";
                    sql = "DELETE FROM student WHERE id = " + (1 + r.nextInt(baseStudents));
                } else {
                    kind = "delete_department";
                    sql = "DELETE FROM department WHERE id = " + (1 + r.nextInt(volatileDepts));
                }
                attempted++;
                try {
                    var res = p.execute(sql);
                    if (res.rowsAffected() > 0) {
                        accepted++;
                        byKind.merge(kind, 1, Integer::sum);
                    }
                } catch (AnvilException e) {
                    // rejected by the peer's own local constraints: expected for some statements
                }
            }
            peerIndex++;
        }
        return new Outcome(attempted, accepted, byKind);
    }
}
