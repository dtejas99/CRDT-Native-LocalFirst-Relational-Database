package com.anvil.backend.parser;

import com.anvil.backend.exception.SqlException;
import com.anvil.backend.parser.Lexer.Kind;
import com.anvil.backend.parser.Lexer.Token;
import com.anvil.backend.relational.Column;
import com.anvil.backend.relational.ColumnType;
import com.anvil.backend.relational.ForeignKey;
import com.anvil.backend.relational.TableDef;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Recursive-descent parser for the small SQL dialect ANVIL supports:
 * CREATE TABLE, INSERT, UPDATE, DELETE, SELECT (single table, AND-only WHERE).
 * Identifiers are case-insensitive and stored in lower case.
 */
public final class Parser {
    private final List<Token> tokens;
    private int pos;

    private Parser(List<Token> tokens) {
        this.tokens = tokens;
    }

    public static Statement parse(String sql) {
        Parser p = new Parser(Lexer.lex(sql));
        Statement s = p.statement();
        p.acceptSymbol(";");
        if (p.peek().kind() != Kind.EOF) throw new SqlException("Unexpected '" + p.peek().text() + "' after end of statement");
        return s;
    }

    /** Splits a script on semicolons (ignoring semicolons inside strings). */
    public static List<String> splitScript(String script) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inString = false;
        for (char c : script.toCharArray()) {
            if (c == '\'') inString = !inString;
            if (c == ';' && !inString) {
                if (!cur.toString().isBlank()) out.add(cur.toString().trim());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        if (!cur.toString().isBlank()) out.add(cur.toString().trim());
        return out;
    }

    // ---- statements ----

    private Statement statement() {
        if (acceptKeyword("CREATE")) return createTable();
        if (acceptKeyword("INSERT")) return insert();
        if (acceptKeyword("UPDATE")) return update();
        if (acceptKeyword("DELETE")) return delete();
        if (acceptKeyword("SELECT")) return select();
        throw new SqlException("Expected CREATE, INSERT, UPDATE, DELETE or SELECT but found '" + peek().text() + "'");
    }

    private Statement createTable() {
        expectKeyword("TABLE");
        String name = ident();
        expectSymbol("(");
        List<Column> columns = new ArrayList<>();
        List<String> unique = new ArrayList<>();
        List<ForeignKey> fks = new ArrayList<>();
        String pk = null;
        do {
            if (acceptKeyword("PRIMARY")) {
                expectKeyword("KEY");
                expectSymbol("(");
                pk = ident();
                expectSymbol(")");
            } else if (acceptKeyword("UNIQUE")) {
                expectSymbol("(");
                unique.add(ident());
                expectSymbol(")");
            } else if (acceptKeyword("FOREIGN")) {
                expectKeyword("KEY");
                expectSymbol("(");
                String col = ident();
                expectSymbol(")");
                expectKeyword("REFERENCES");
                String refTable = ident();
                expectSymbol("(");
                String refCol = ident();
                expectSymbol(")");
                fks.add(new ForeignKey(col, refTable, refCol));
            } else {
                String col = ident();
                ColumnType type = type();
                boolean notNull = false;
                while (true) {
                    if (acceptKeyword("PRIMARY")) {
                        expectKeyword("KEY");
                        pk = col;
                    } else if (acceptKeyword("UNIQUE")) {
                        unique.add(col);
                    } else if (acceptKeyword("NOT")) {
                        expectKeyword("NULL");
                        notNull = true;
                    } else if (acceptKeyword("REFERENCES")) {
                        String refTable = ident();
                        expectSymbol("(");
                        String refCol = ident();
                        expectSymbol(")");
                        fks.add(new ForeignKey(col, refTable, refCol));
                    } else {
                        break;
                    }
                }
                columns.add(new Column(col, type, notNull));
            }
        } while (acceptSymbol(","));
        expectSymbol(")");
        return new Statement.CreateTable(new TableDef(name, columns, pk, unique, fks));
    }

    private ColumnType type() {
        String t = ident();
        ColumnType type = switch (t) {
            case "int", "integer", "bigint" -> ColumnType.INT;
            case "text", "varchar", "string" -> ColumnType.TEXT;
            default -> throw new SqlException("Unsupported column type '" + t + "' (use INT or TEXT)");
        };
        if (acceptSymbol("(")) {
            if (peek().kind() != Kind.NUMBER) throw new SqlException("Expected a length");
            next();
            expectSymbol(")");
        }
        return type;
    }

    private Statement insert() {
        expectKeyword("INTO");
        String table = ident();
        List<String> columns = new ArrayList<>();
        if (acceptSymbol("(")) {
            do {
                columns.add(ident());
            } while (acceptSymbol(","));
            expectSymbol(")");
        }
        expectKeyword("VALUES");
        List<List<Object>> rows = new ArrayList<>();
        do {
            expectSymbol("(");
            List<Object> row = new ArrayList<>();
            do {
                row.add(literal());
            } while (acceptSymbol(","));
            expectSymbol(")");
            rows.add(row);
        } while (acceptSymbol(","));
        return new Statement.Insert(table, columns, rows);
    }

    private Statement update() {
        String table = ident();
        expectKeyword("SET");
        Map<String, Object> set = new LinkedHashMap<>();
        do {
            String col = ident();
            expectSymbol("=");
            set.put(col, literal());
        } while (acceptSymbol(","));
        return new Statement.Update(table, set, where());
    }

    private Statement delete() {
        expectKeyword("FROM");
        String table = ident();
        return new Statement.Delete(table, where());
    }

    private Statement select() {
        List<String> cols = new ArrayList<>();
        if (!acceptSymbol("*")) {
            do {
                cols.add(ident());
            } while (acceptSymbol(","));
        }
        expectKeyword("FROM");
        String table = ident();
        List<Predicate> where = where();
        String orderBy = null;
        boolean desc = false;
        if (acceptKeyword("ORDER")) {
            expectKeyword("BY");
            orderBy = ident();
            if (acceptKeyword("DESC")) desc = true;
            else acceptKeyword("ASC");
        }
        int limit = -1;
        if (acceptKeyword("LIMIT")) {
            Token t = next();
            if (t.kind() != Kind.NUMBER) throw new SqlException("LIMIT expects a number");
            limit = Integer.parseInt(t.text());
        }
        return new Statement.Select(table, cols, where, orderBy, desc, limit);
    }

    private List<Predicate> where() {
        List<Predicate> out = new ArrayList<>();
        if (!acceptKeyword("WHERE")) return out;
        do {
            String col = ident();
            if (acceptKeyword("IS")) {
                boolean not = acceptKeyword("NOT");
                expectKeyword("NULL");
                out.add(new Predicate(col, not ? "IS NOT NULL" : "IS NULL", null));
            } else {
                Token op = next();
                if (op.kind() != Kind.SYMBOL || !List.of("=", "!=", "<", ">", "<=", ">=").contains(op.text())) {
                    throw new SqlException("Expected a comparison operator but found '" + op.text() + "'");
                }
                out.add(new Predicate(col, op.text(), literal()));
            }
        } while (acceptKeyword("AND"));
        return out;
    }

    // ---- token helpers ----

    private Object literal() {
        boolean negative = acceptSymbol("-");
        Token t = next();
        switch (t.kind()) {
            case NUMBER:
                long v = Long.parseLong(t.text());
                return negative ? -v : v;
            case STRING:
                if (negative) throw new SqlException("Unexpected '-' before string");
                return t.text();
            case IDENT:
                if (t.text().equalsIgnoreCase("NULL") && !negative) return null;
                throw new SqlException("Expected a literal but found '" + t.text() + "'");
            default:
                throw new SqlException("Expected a literal but found '" + t.text() + "'");
        }
    }

    private Token peek() { return tokens.get(pos); }

    private Token next() {
        Token t = tokens.get(pos);
        if (t.kind() != Kind.EOF) pos++;
        return t;
    }

    private String ident() {
        Token t = next();
        if (t.kind() != Kind.IDENT) throw new SqlException("Expected a name but found '" + t.text() + "'");
        return t.text().toLowerCase();
    }

    private boolean acceptKeyword(String kw) {
        if (peek().kind() == Kind.IDENT && peek().text().equalsIgnoreCase(kw)) {
            pos++;
            return true;
        }
        return false;
    }

    private void expectKeyword(String kw) {
        if (!acceptKeyword(kw)) throw new SqlException("Expected " + kw + " but found '" + peek().text() + "'");
    }

    private boolean acceptSymbol(String s) {
        if (peek().kind() == Kind.SYMBOL && peek().text().equals(s)) {
            pos++;
            return true;
        }
        return false;
    }

    private void expectSymbol(String s) {
        if (!acceptSymbol(s)) throw new SqlException("Expected '" + s + "' but found '" + peek().text() + "'");
    }
}
