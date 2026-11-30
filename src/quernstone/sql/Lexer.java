package quernstone.sql;

import java.util.ArrayList;
import java.util.List;
import quernstone.type.SqlException;

/** Splits SQL text into tokens. Unquoted identifiers are lower-cased. */
final class Lexer {
    enum K { ID, QUOTED, STRING, NUMBER, OP, END }
    record Tok(K kind, String text, int pos) {
        boolean is(String s) { return (kind == K.ID || kind == K.OP) && text.equals(s); }
    }
    private static final String[] OPS = {"!~*", "::", "<=", ">=", "<>", "!=", "==", "||", "=>", "~*", "!~", "->"};

    static List<Tok> lex(String s) {
        var r = new ArrayList<Tok>();
        int i = 0, n = s.length();
        while (true) {
            while (i < n && Character.isWhitespace(s.charAt(i))) i++;
            if (i >= n) break;
            char c = s.charAt(i);
            int start = i;
            if (s.startsWith("--", i)) {
                while (i < n && s.charAt(i) != '\n') i++;
            } else if (s.startsWith("/*", i)) {
                int depth = 1;
                i += 2;
                while (depth > 0) {
                    if (i >= n) throw new SqlException("unterminated comment at " + start);
                    if (s.startsWith("/*", i)) { depth++; i += 2; } else if (s.startsWith("*/", i)) { depth--; i += 2; } else i++;
                }
            } else if (c == '\'' || c == '"') {
                var b = new StringBuilder();
                i++;
                while (true) {
                    if (i >= n) throw new SqlException("unterminated quote at " + start);
                    if (s.charAt(i) == c) {
                        if (i + 1 < n && s.charAt(i + 1) == c) { b.append(c); i += 2; continue; }
                        i++;
                        break;
                    }
                    b.append(s.charAt(i++));
                }
                r.add(new Tok(c == '"' ? K.QUOTED : K.STRING, b.toString(), start));
            } else if (Character.isDigit(c) || c == '.' && i + 1 < n && Character.isDigit(s.charAt(i + 1))) {
                while (i < n && (Character.isDigit(s.charAt(i)) || s.charAt(i) == '_')) i++;
                if (i < n && s.charAt(i) == '.') { i++; while (i < n && Character.isDigit(s.charAt(i))) i++; }
                if (i < n && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
                    int j = i + 1;
                    if (j < n && (s.charAt(j) == '+' || s.charAt(j) == '-')) j++;
                    if (j < n && Character.isDigit(s.charAt(j))) { i = j; while (i < n && Character.isDigit(s.charAt(i))) i++; }
                }
                if (i < n && (Character.isLetter(s.charAt(i)) || s.charAt(i) == '_')) throw new SqlException("malformed number at " + start);
                r.add(new Tok(K.NUMBER, s.substring(start, i).replace("_", ""), start));
            } else if (Character.isLetter(c) || c == '_') {
                while (i < n && (Character.isLetterOrDigit(s.charAt(i)) || s.charAt(i) == '_' || s.charAt(i) == '$')) i++;
                r.add(new Tok(K.ID, s.substring(start, i).toLowerCase(java.util.Locale.ROOT), start));
            } else {
                String op = null;
                for (String o : OPS) if (s.startsWith(o, i)) { op = o; break; }
                if (op == null) {
                    if ("+-*/%=<>(),.;[]{}:~&|".indexOf(c) < 0) throw new SqlException("unexpected character '" + c + "' at " + i);
                    op = String.valueOf(c);
                }
                i += op.length();
                r.add(new Tok(K.OP, op.equals("!=") ? "<>" : op.equals("==") ? "=" : op, start));
            }
        }
        r.add(new Tok(K.END, "end of input", n));
        return r;
    }
}
