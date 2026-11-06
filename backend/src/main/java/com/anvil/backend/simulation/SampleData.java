package com.anvil.backend.simulation;

import com.anvil.backend.peer.Peer;

/** The student/department schema used by the demos, the tests and the dashboard. */
public final class SampleData {
    private SampleData() {
    }

    public static final String SCHEMA = """
            CREATE TABLE department (id INT PRIMARY KEY, name TEXT NOT NULL UNIQUE);
            CREATE TABLE student (id INT PRIMARY KEY, name TEXT NOT NULL, email TEXT UNIQUE,
                                  department_id INT REFERENCES department(id));
            INSERT INTO department VALUES (10, 'CSE'), (20, 'ECE'), (30, 'MECH');
            INSERT INTO student VALUES (1, 'Asha', 'asha@college.edu', 10), (2, 'Vikram', 'vikram@college.edu', 20);
            """;

    /** Creates the schema and sample rows on peer {@code first}, then synchronizes everyone. */
    public static void bootstrap(Cluster cluster) {
        Peer first = cluster.peers().get(0);
        first.executeScript(SCHEMA);
        cluster.syncAll();
    }
}
