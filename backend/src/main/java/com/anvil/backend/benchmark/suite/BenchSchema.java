package com.anvil.backend.benchmark.suite;

import com.anvil.backend.constraint.FkPolicy;
import com.anvil.backend.peer.Peer;
import com.anvil.backend.simulation.Cluster;
import com.anvil.backend.simulation.SimulatedTime;

/** The schema and the deterministic base dataset used by every benchmark. */
public final class BenchSchema {
    private BenchSchema() {
    }

    /** Number of departments for a given number of students (about 25 students per department). */
    public static int departments(int students) {
        return Math.max(10, students / 25);
    }

    public static Peer newPeer(String id) {
        return new Peer(id, FkPolicy.CASCADE_DELETE, new SimulatedTime(1_000));
    }

    /** CREATE TABLEs + {@code students} student rows (ids 1..students) + departments (ids 1..D). */
    public static void load(Peer p, int students) {
        p.execute("CREATE TABLE department (id INT PRIMARY KEY, name TEXT NOT NULL UNIQUE)");
        p.execute("CREATE TABLE student (id INT PRIMARY KEY, name TEXT NOT NULL, email TEXT UNIQUE, "
                + "department_id INT REFERENCES department(id))");
        int d = departments(students);
        for (int i = 1; i <= d; i++) p.execute("INSERT INTO department VALUES (" + i + ", 'dept-" + i + "')");
        for (int id = 1; id <= students; id++) {
            p.execute("INSERT INTO student VALUES (" + id + ", 'student-" + id + "', 'u" + id + "@school.edu', " + (1 + id % d) + ")");
        }
    }

    /** First peer loads the base dataset; every other peer receives exactly the same operations. */
    public static void loadAndReplicate(Cluster c, int students) {
        Peer first = c.peers().get(0);
        load(first, students);
        var baseOps = first.log().allOps();
        for (Peer p : c.peers()) if (p != first) p.receive(baseOps);
    }
}
