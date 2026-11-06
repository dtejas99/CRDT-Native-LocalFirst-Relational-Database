package com.anvil.backend.simulation;

import com.anvil.backend.exception.AnvilException;
import com.anvil.backend.peer.Peer;
import java.util.Random;

/**
 * Generates random offline SQL on every peer of a cluster, with a deliberately small key space so
 * that PK, UNIQUE and FK conflicts between peers are frequent. Statements that a peer rejects
 * locally (its own constraints) are simply skipped, exactly as a real user would see an error.
 */
public final class RandomWorkload {
    private RandomWorkload() {
    }

    public static int run(Cluster cluster, long seed, int statementsPerPeer) {
        Random rnd = new Random(seed);
        int accepted = 0;
        for (Peer peer : cluster.peers()) {
            for (int i = 0; i < statementsPerPeer; i++) {
                try {
                    peer.execute(randomStatement(rnd, peer.id()));
                    accepted++;
                } catch (AnvilException e) {
                    // rejected locally: allowed, the peer's own constraint check did its job
                }
            }
        }
        return accepted;
    }

    private static String randomStatement(Random r, String peerId) {
        int dept = 10 * (1 + r.nextInt(4));
        int sid = 1 + r.nextInt(8);
        String email = "user" + (1 + r.nextInt(6)) + "@mail.com";
        String name = peerId + "-name" + r.nextInt(100);
        return switch (r.nextInt(10)) {
            case 0, 1, 2, 3 -> "INSERT INTO student VALUES (" + sid + ", '" + name + "', '" + email + "', " + dept + ")";
            case 4, 5 -> "UPDATE student SET email = '" + email + "' WHERE id = " + sid;
            case 6 -> "UPDATE student SET department_id = " + dept + ", name = '" + name + "' WHERE id = " + sid;
            case 7 -> "DELETE FROM student WHERE id = " + sid;
            case 8 -> "DELETE FROM department WHERE id = " + dept;
            default -> "INSERT INTO department VALUES (" + dept + ", 'DEPT-" + peerId + r.nextInt(100) + "')";
        };
    }
}
