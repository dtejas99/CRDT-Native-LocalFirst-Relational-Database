package com.anvil.backend.relational;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.anvil.backend.constraint.FkPolicy;
import com.anvil.backend.exception.ConstraintViolationException;
import com.anvil.backend.exception.SqlException;
import com.anvil.backend.peer.ExecResult;
import com.anvil.backend.peer.Peer;
import com.anvil.backend.simulation.SampleData;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** CREATE / INSERT / UPDATE / DELETE / SELECT and local PK / UNIQUE / FK enforcement on one peer. */
class RelationalEngineTest {
    private Peer peer;

    @BeforeEach
    void setUp() {
        peer = new Peer("A", FkPolicy.CASCADE_DELETE, new com.anvil.backend.simulation.SimulatedTime(1000));
        peer.executeScript(SampleData.SCHEMA);
    }

    private List<List<Object>> select(String sql) {
        return peer.execute(sql).rows();
    }

    @Test
    void createTableAndSelectAll() {
        assertEquals(3, select("SELECT * FROM department").size());
        assertEquals(2, select("SELECT * FROM student").size());
    }

    @Test
    void createTableTwiceFails() {
        assertThrows(ConstraintViolationException.class,
                () -> peer.execute("CREATE TABLE department (id INT PRIMARY KEY, name TEXT)"));
    }

    @Test
    void insertThenSelectWithWhereOrderAndLimit() {
        peer.execute("INSERT INTO student VALUES (3, 'Neha', 'neha@college.edu', 10)");
        List<List<Object>> rows = select("SELECT name FROM student WHERE department_id = 10 ORDER BY name DESC LIMIT 5");
        assertEquals(2, rows.size());
        assertEquals("Neha", rows.get(0).get(0));
        assertEquals("Asha", rows.get(1).get(0));
    }

    @Test
    void insertAllowsFewerValuesThanColumnsAndFillsNull() {
        peer.execute("INSERT INTO student VALUES (7, 'Rahul', 'rahul@gmail.com')");
        List<List<Object>> rows = select("SELECT department_id FROM student WHERE id = 7");
        assertEquals(1, rows.size());
        assertEquals(null, rows.get(0).get(0));
    }

    @Test
    void updateChangesOnlyMatchingRows() {
        ExecResult r = peer.execute("UPDATE student SET name = 'Asha K' WHERE id = 1");
        assertEquals(1, r.rowsAffected());
        assertEquals("Asha K", select("SELECT name FROM student WHERE id = 1").get(0).get(0));
        assertEquals("Vikram", select("SELECT name FROM student WHERE id = 2").get(0).get(0));
    }

    @Test
    void updateManyRowsIsOneOperationPerRow() {
        ExecResult r = peer.execute("UPDATE student SET name = 'X' WHERE id > 0");
        assertEquals(2, r.operations().size());
    }

    @Test
    void deleteRemovesRows() {
        peer.execute("DELETE FROM student WHERE id = 2");
        assertEquals(1, select("SELECT * FROM student").size());
    }

    @Test
    void zeroMatchingRowsRecordsNothing() {
        int before = peer.log().size();
        assertEquals(0, peer.execute("DELETE FROM student WHERE id = 999").rowsAffected());
        assertEquals(before, peer.log().size());
    }

    @Test
    void primaryKeyViolationIsRejectedAndNotLogged() {
        int before = peer.log().size();
        assertThrows(ConstraintViolationException.class, () -> peer.execute("INSERT INTO student VALUES (1, 'Dup', 'dup@x.com', 10)"));
        assertEquals(before, peer.log().size());
        assertEquals(2, select("SELECT * FROM student").size());
    }

    @Test
    void uniqueViolationOnInsertAndUpdate() {
        assertThrows(ConstraintViolationException.class, () -> peer.execute("INSERT INTO student VALUES (5, 'Dup', 'asha@college.edu', 10)"));
        assertThrows(ConstraintViolationException.class, () -> peer.execute("UPDATE student SET email = 'asha@college.edu' WHERE id = 2"));
    }

    @Test
    void multipleNullsAreAllowedInAUniqueColumn() {
        peer.execute("INSERT INTO student (id, name) VALUES (8, 'N1')");
        peer.execute("INSERT INTO student (id, name) VALUES (9, 'N2')");
        assertEquals(4, select("SELECT * FROM student").size());
    }

    @Test
    void notNullViolation() {
        assertThrows(ConstraintViolationException.class, () -> peer.execute("INSERT INTO student (id, email) VALUES (8, 'a@b.c')"));
    }

    @Test
    void foreignKeyViolationOnInsertAndUpdate() {
        assertThrows(ConstraintViolationException.class, () -> peer.execute("INSERT INTO student VALUES (6, 'Z', 'z@x.com', 99)"));
        assertThrows(ConstraintViolationException.class, () -> peer.execute("UPDATE student SET department_id = 99 WHERE id = 1"));
    }

    @Test
    void multiRowStatementIsAtomic() {
        int before = peer.log().size();
        assertThrows(ConstraintViolationException.class,
                () -> peer.execute("INSERT INTO student VALUES (20, 'P', 'p@x.com', 10), (20, 'Q', 'q@x.com', 10)"));
        assertEquals(before, peer.log().size());
        assertEquals(2, select("SELECT * FROM student").size());
    }

    @Test
    void localDeleteOfParentCascadesUnderCascadePolicy() {
        peer.execute("DELETE FROM department WHERE id = 10");
        assertEquals(1, select("SELECT * FROM student").size());   // Asha (dept 10) removed with it
    }

    @Test
    void localDeleteOfParentIsRefusedUnderRestrictPolicy() {
        Peer p = new Peer("A", FkPolicy.RESTRICT, new com.anvil.backend.simulation.SimulatedTime(1000));
        p.executeScript(SampleData.SCHEMA);
        assertThrows(ConstraintViolationException.class, () -> p.execute("DELETE FROM department WHERE id = 10"));
        assertEquals(3, p.execute("SELECT * FROM department").rows().size());
    }

    @Test
    void primaryKeyCannotBeUpdatedAndUnknownNamesFail() {
        assertThrows(SqlException.class, () -> peer.execute("UPDATE student SET id = 50 WHERE id = 1"));
        assertThrows(SqlException.class, () -> peer.execute("SELECT * FROM nosuchtable"));
        assertThrows(SqlException.class, () -> peer.execute("SELECT nosuchcol FROM student"));
        assertThrows(SqlException.class, () -> peer.execute("INSERT INTO student VALUES ('x', 'n', 'e', 10)"));
    }

    @Test
    void stateIsAlwaysConstraintValid() {
        peer.execute("INSERT INTO student VALUES (3, 'Neha', 'neha@college.edu', 20)");
        peer.execute("DELETE FROM department WHERE id = 20");
        assertTrue(peer.isValid());
    }
}
