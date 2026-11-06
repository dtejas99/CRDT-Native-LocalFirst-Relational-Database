package com.anvil.backend.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.anvil.backend.exception.SqlException;
import java.util.List;
import org.junit.jupiter.api.Test;

class ParserTest {

    @Test
    void parsesCreateTableWithAllConstraints() {
        Statement.CreateTable s = (Statement.CreateTable) Parser.parse(
                "CREATE TABLE Student (id INT PRIMARY KEY, name TEXT NOT NULL, email VARCHAR(50) UNIQUE, "
                        + "department_id INT REFERENCES department(id));");
        assertEquals("student", s.def().name());
        assertEquals("id", s.def().primaryKey());
        assertEquals(List.of("email"), s.def().uniqueColumns());
        assertEquals("department", s.def().foreignKeys().get(0).refTable());
        assertTrue(s.def().column("name").notNull());
    }

    @Test
    void parsesTableLevelConstraints() {
        Statement.CreateTable s = (Statement.CreateTable) Parser.parse(
                "CREATE TABLE t (a INT, b INT, c TEXT, PRIMARY KEY (a), UNIQUE (c), FOREIGN KEY (b) REFERENCES u(id))");
        assertEquals("a", s.def().primaryKey());
        assertEquals(List.of("c"), s.def().uniqueColumns());
        assertEquals("b", s.def().foreignKeys().get(0).column());
    }

    @Test
    void parsesInsertWithEscapedQuoteNullAndNegativeNumbers() {
        Statement.Insert s = (Statement.Insert) Parser.parse("INSERT INTO t (a, b, c) VALUES (-5, 'O''Brien', NULL), (2, 'x', 'y')");
        assertEquals(2, s.rows().size());
        assertEquals(-5L, s.rows().get(0).get(0));
        assertEquals("O'Brien", s.rows().get(0).get(1));
        assertNull(s.rows().get(0).get(2));
    }

    @Test
    void parsesUpdateDeleteSelect() {
        Statement.Update u = (Statement.Update) Parser.parse("UPDATE t SET a = 1, b = 'x' WHERE id >= 3 AND name != 'q'");
        assertEquals(2, u.assignments().size());
        assertEquals(2, u.where().size());
        Statement.Delete d = (Statement.Delete) Parser.parse("DELETE FROM t WHERE x IS NULL");
        assertEquals("IS NULL", d.where().get(0).op());
        Statement.Select s = (Statement.Select) Parser.parse("SELECT a, b FROM t WHERE a < 5 ORDER BY b DESC LIMIT 3;");
        assertEquals("b", s.orderBy());
        assertTrue(s.descending());
        assertEquals(3, s.limit());
    }

    @Test
    void reportsSyntaxErrors() {
        assertThrows(SqlException.class, () -> Parser.parse("SELEKT * FROM t"));
        assertThrows(SqlException.class, () -> Parser.parse("INSERT INTO t VALUES (1"));
        assertThrows(SqlException.class, () -> Parser.parse("SELECT * FROM t WHERE a ~ 1"));
        assertThrows(SqlException.class, () -> Parser.parse("INSERT INTO t VALUES ('abc)"));
        assertThrows(SqlException.class, () -> Parser.parse("CREATE TABLE t (a FLOAT PRIMARY KEY)"));
    }

    @Test
    void splitsScriptsIgnoringSemicolonsInStrings() {
        List<String> parts = Parser.splitScript("INSERT INTO t VALUES (1, 'a;b'); DELETE FROM t;");
        assertEquals(2, parts.size());
        assertTrue(parts.get(0).contains("a;b"));
    }
}
