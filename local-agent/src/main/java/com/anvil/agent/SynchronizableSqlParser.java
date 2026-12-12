package com.anvil.agent;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.Collections;

/** Strict parser for the intentionally small SQL write subset supported by local capture. */
final class SynchronizableSqlParser {
    sealed interface Mutation permits Insert, Update, Delete { String table(); }
    record Insert(String table, List<String> columns, List<List<Object>> rows) implements Mutation {}
    record Update(String table, Map<String, Object> assignments, List<Condition> where) implements Mutation {}
    record Delete(String table, List<Condition> where) implements Mutation {}
    record Condition(String column, String operator, Object value) {}

    private enum Kind { WORD, NUMBER, STRING, SYMBOL, END }
    private record Token(Kind kind, String text, Object value) {}
    private final List<Token> tokens;
    private int at;

    private SynchronizableSqlParser(String sql) {
        tokens = tokenize(sql);
    }

    static Mutation parse(String sql) {
        if (sql == null || sql.isBlank()) throw new UnsupportedSqlException("SQL must not be empty");
        return new SynchronizableSqlParser(sql).parseMutation();
    }

    private Mutation parseMutation() {
        Mutation result;
        if (word("INSERT")) { consume(); result = parseInsert(); }
        else if (word("UPDATE")) { consume(); result = parseUpdate(); }
        else if (word("DELETE")) { consume(); result = parseDelete(); }
        else throw unsupported("Only INSERT, UPDATE, and DELETE are synchronizable writes");
        if (symbol(";")) consume();
        expect(Kind.END, "end of statement");
        return result;
    }

    private Insert parseInsert() {
        expectWord("INTO");
        String table = identifier();
        expectSymbol("(");
        List<String> columns = identifiers();
        expectSymbol(")");
        expectWord("VALUES");
        List<List<Object>> rows = new ArrayList<>();
        do {
            if (rows.size() >= 500) throw unsupported("INSERT is limited to 500 rows per request");
            expectSymbol("(");
            List<Object> values = new ArrayList<>();
            values.add(literal());
            while (symbol(",")) { consume(); values.add(literal()); }
            expectSymbol(")");
            if (values.size() != columns.size()) throw unsupported("Each INSERT row must match its column list");
            rows.add(Collections.unmodifiableList(new ArrayList<>(values)));
            if (!symbol(",")) break;
            consume();
        } while (true);
        return new Insert(table, List.copyOf(columns), List.copyOf(rows));
    }

    private Update parseUpdate() {
        String table = identifier();
        expectWord("SET");
        Map<String, Object> assignments = new LinkedHashMap<>();
        do {
            String column = identifier();
            expectSymbol("=");
            if (assignments.containsKey(column)) throw unsupported("A column may be assigned only once");
            assignments.put(column, literal());
            if (!symbol(",")) break;
            consume();
        } while (true);
        expectWord("WHERE");
        return new Update(table, Collections.unmodifiableMap(new LinkedHashMap<>(assignments)), conditions());
    }

    private Delete parseDelete() {
        expectWord("FROM");
        String table = identifier();
        expectWord("WHERE");
        return new Delete(table, conditions());
    }

    private List<Condition> conditions() {
        List<Condition> conditions = new ArrayList<>();
        do {
            String column = identifier();
            if (word("IS")) {
                consume();
                boolean not = false;
                if (word("NOT")) { consume(); not = true; }
                expectWord("NULL");
                conditions.add(new Condition(column, not ? "IS NOT NULL" : "IS NULL", null));
            } else {
                expectSymbol("=");
                conditions.add(new Condition(column, "=", literal()));
            }
            if (!word("AND")) break;
            consume();
        } while (true);
        return List.copyOf(conditions);
    }

    private List<String> identifiers() {
        List<String> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        do {
            String name = identifier();
            if (!seen.add(name.toLowerCase(Locale.ROOT))) throw unsupported("Duplicate column in statement");
            result.add(name);
            if (!symbol(",")) break;
            consume();
        } while (true);
        return result;
    }

    private Object literal() {
        Token token = current();
        if (token.kind() == Kind.STRING || token.kind() == Kind.NUMBER) { consume(); return token.value(); }
        if (word("NULL")) { consume(); return null; }
        if (word("TRUE")) { consume(); return Boolean.TRUE; }
        if (word("FALSE")) { consume(); return Boolean.FALSE; }
        throw unsupported("Only string, numeric, boolean, and NULL literals are supported");
    }

    private String identifier() {
        Token token = current();
        if (token.kind() != Kind.WORD || !token.text().matches("[A-Za-z_][A-Za-z0-9_$]*")) {
            throw unsupported("Expected an unquoted table or column name");
        }
        consume();
        return token.text();
    }

    private boolean word(String expected) {
        return current().kind() == Kind.WORD && current().text().equalsIgnoreCase(expected);
    }

    private void expectWord(String expected) {
        if (!word(expected)) throw unsupported("Expected " + expected);
        consume();
    }

    private boolean symbol(String expected) {
        return current().kind() == Kind.SYMBOL && current().text().equals(expected);
    }

    private void expectSymbol(String expected) {
        if (!symbol(expected)) throw unsupported("Expected '" + expected + "'");
        consume();
    }

    private void expect(Kind expected, String description) {
        if (current().kind() != expected) throw unsupported("Unexpected token; expected " + description);
    }

    private Token current() { return tokens.get(at); }
    private void consume() { if (at < tokens.size() - 1) at++; }

    private static List<Token> tokenize(String sql) {
        List<Token> result = new ArrayList<>();
        int i = 0;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) { i++; continue; }
            if (c == '\'') {
                StringBuilder value = new StringBuilder();
                i++;
                boolean closed = false;
                while (i < sql.length()) {
                    char ch = sql.charAt(i++);
                    if (ch == '\'') {
                        if (i < sql.length() && sql.charAt(i) == '\'') { value.append('\''); i++; }
                        else { closed = true; break; }
                    } else if (ch == '\\') {
                        throw unsupported("Backslash-escaped strings are unsupported; use doubled quotes");
                    } else value.append(ch);
                }
                if (!closed) throw unsupported("Unterminated string literal");
                result.add(new Token(Kind.STRING, value.toString(), value.toString()));
                continue;
            }
            if (Character.isDigit(c) || (c == '-' && i + 1 < sql.length() && Character.isDigit(sql.charAt(i + 1)))) {
                int start = i++;
                while (i < sql.length() && Character.isDigit(sql.charAt(i))) i++;
                if (i < sql.length() && sql.charAt(i) == '.') {
                    i++;
                    int fraction = i;
                    while (i < sql.length() && Character.isDigit(sql.charAt(i))) i++;
                    if (fraction == i) throw unsupported("Invalid numeric literal");
                }
                String number = sql.substring(start, i);
                Object value;
                try { value = number.contains(".") ? new BigDecimal(number) : Long.valueOf(number); }
                catch (NumberFormatException e) { throw unsupported("Numeric literal is out of range"); }
                result.add(new Token(Kind.NUMBER, number, value));
                continue;
            }
            if (Character.isLetter(c) || c == '_') {
                int start = i++;
                while (i < sql.length() && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_' || sql.charAt(i) == '$')) i++;
                String word = sql.substring(start, i);
                result.add(new Token(Kind.WORD, word, word));
                continue;
            }
            if ("(),=;".indexOf(c) >= 0) {
                result.add(new Token(Kind.SYMBOL, String.valueOf(c), c));
                i++;
                continue;
            }
            throw unsupported("Unsupported SQL syntax");
        }
        result.add(new Token(Kind.END, "", null));
        return result;
    }

    private static UnsupportedSqlException unsupported(String message) { return new UnsupportedSqlException(message); }

    static final class UnsupportedSqlException extends RuntimeException {
        UnsupportedSqlException(String message) { super(message); }
    }
}
