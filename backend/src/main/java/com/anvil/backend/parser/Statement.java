package com.anvil.backend.parser;

import com.anvil.backend.relational.TableDef;
import java.util.List;
import java.util.Map;

/** The parsed form of one SQL statement (the AST). */
public sealed interface Statement {

    record CreateTable(TableDef def) implements Statement {
    }

    /** {@code columns} empty means "all columns in table order". */
    record Insert(String table, List<String> columns, List<List<Object>> rows) implements Statement {
    }

    record Update(String table, Map<String, Object> assignments, List<Predicate> where) implements Statement {
    }

    record Delete(String table, List<Predicate> where) implements Statement {
    }

    /** {@code columns} empty means {@code *}. {@code limit} is -1 when absent. */
    record Select(String table, List<String> columns, List<Predicate> where, String orderBy,
                  boolean descending, int limit) implements Statement {
    }
}
