package com.anvil.backend.parser;

import com.anvil.backend.exception.SqlException;
import java.util.ArrayList;
import java.util.List;

/** Splits SQL text into tokens (identifiers, numbers, strings and symbols). */
final class Lexer {
    enum Kind { IDENT, NUMBER, STRING, SYMBOL, EOF }

    record Token(Kind kind, String text) {
    }

    private Lexer() {
    }

    static List<Token> lex(String sql) {
        List<Token> out = new ArrayList<>();
        int i = 0;
        int n = sql.length();
        while (i < n) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
            } else if (Character.isLetter(c) || c == '_') {
                int s = i;
                while (i < n && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_')) i++;
                out.add(new Token(Kind.IDENT, sql.substring(s, i)));
            } else if (Character.isDigit(c)) {
                int s = i;
                while (i < n && Character.isDigit(sql.charAt(i))) i++;
                out.add(new Token(Kind.NUMBER, sql.substring(s, i)));
            } else if (c == '\'') {
                StringBuilder sb = new StringBuilder();
                i++;
                boolean closed = false;
                while (i < n) {
                    char d = sql.charAt(i);
                    if (d == '\'') {
                        if (i + 1 < n && sql.charAt(i + 1) == '\'') {
                            sb.append('\'');
                            i += 2;
                            continue;
                        }
                        closed = true;
                        i++;
                        break;
                    }
                    sb.append(d);
                    i++;
                }
                if (!closed) throw new SqlException("Unterminated string literal");
                out.add(new Token(Kind.STRING, sb.toString()));
            } else if ((c == '<' || c == '>' || c == '!') && i + 1 < n
                    && (sql.charAt(i + 1) == '=' || (c == '<' && sql.charAt(i + 1) == '>'))) {
                String two = sql.substring(i, i + 2);
                out.add(new Token(Kind.SYMBOL, two.equals("<>") ? "!=" : two));
                i += 2;
            } else if ("(),*;=<>!.-".indexOf(c) >= 0) {
                out.add(new Token(Kind.SYMBOL, String.valueOf(c)));
                i++;
            } else {
                throw new SqlException("Unexpected character '" + c + "'");
            }
        }
        out.add(new Token(Kind.EOF, ""));
        return out;
    }
}
