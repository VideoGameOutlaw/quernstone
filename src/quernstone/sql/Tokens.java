package quernstone.sql;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import quernstone.sql.Lexer.K;
import quernstone.sql.Lexer.Tok;
import quernstone.type.SqlException;
import quernstone.type.Type;

/** Cursor over the token list with the helpers shared by both halves of the parser, plus type names. */
abstract class Tokens {
    /** Words that end an expression or table reference and so cannot be an alias without AS. */
    static final Set<String> RESERVED = Set.of("select", "from", "where", "group", "having", "order", "limit", "offset", "fetch", "union", "intersect",
        "except", "on", "using", "join", "inner", "left", "right", "full", "cross", "natural", "semi", "anti", "asof", "lateral", "as", "and", "or", "not",
        "window", "qualify", "case", "when", "then", "else", "end", "is", "in", "like", "ilike", "between", "with", "values", "set", "pivot", "unpivot",
        "at", "null", "true", "false", "distinct", "all", "collate", "for", "into", "returning", "regexp", "exists", "create", "cast", "glob");
    final String sql;
    final List<Tok> toks;
    int p;

    Tokens(String sql) { this.sql = sql; toks = Lexer.lex(sql); }

    Tok peek() { return peek(0); }
    Tok peek(int k) { return toks.get(Math.min(p + k, toks.size() - 1)); }
    boolean at(String... s) {
        for (int i = 0; i < s.length; i++) if (!peek(i).is(s[i])) return false;
        return true;
    }
    boolean eat(String... s) {
        if (!at(s)) return false;
        p += s.length;
        return true;
    }
    void need(String s) { if (!eat(s)) throw error("expected " + s.toUpperCase()); }
    SqlException error(String m) {
        Tok t = peek();
        int line = 1, col = 1;
        for (int i = 0; i < t.pos() && i < sql.length(); i++) if (sql.charAt(i) == '\n') { line++; col = 1; } else col++;
        return new SqlException("syntax error at line " + line + ", column " + col + " near '" + t.text() + "': " + m);
    }
    boolean isIdent() { return peek().kind() == K.QUOTED || peek().kind() == K.ID && !RESERVED.contains(peek().text()); }
    String ident() {
        Tok t = peek();
        if (t.kind() != K.ID && t.kind() != K.QUOTED) throw error("expected a name");
        if (t.kind() == K.ID && RESERVED.contains(t.text())) throw error("'" + t.text() + "' is reserved");
        p++;
        return t.kind() == K.QUOTED ? t.text().toLowerCase(java.util.Locale.ROOT) : t.text();
    }
    /** Any word, reserved or not. */
    String word() {
        if (peek().kind() != K.ID && peek().kind() != K.QUOTED) throw error("expected a word");
        return toks.get(p++).text();
    }
    String string() {
        if (peek().kind() != K.STRING) throw error("expected a string");
        return toks.get(p++).text();
    }
    int integer() {
        if (peek().kind() != K.NUMBER) throw error("expected a number");
        try { return Integer.parseInt(toks.get(p++).text()); } catch (NumberFormatException e) { p--; throw error("expected an integer"); }
    }
    List<String> nameList() {
        var r = new ArrayList<String>();
        need("(");
        do r.add(ident()); while (eat(","));
        need(")");
        return r;
    }

    Type type() {
        Type t = baseType();
        while (eat("[")) { need("]"); t = Type.list(t); }
        return t;
    }
    private Type baseType() {
        String w = word();
        switch (w) {
            case "int", "integer", "smallint", "tinyint", "int2", "int4" -> { return Type.INTEGER; }
            case "bigint", "int8", "long" -> { return Type.BIGINT; }
            case "real", "float", "float4", "float8", "double" -> { eat("precision"); return Type.DOUBLE; }
            case "boolean", "bool" -> { return Type.BOOLEAN; }
            case "date" -> { return Type.DATE; }
            case "timestamptz" -> { return Type.TIMESTAMPTZ; }
            case "interval" -> { return Type.INTERVAL; }
            case "varchar", "text", "string", "char", "character" -> {
                eat("varying");
                if (eat("(")) { integer(); need(")"); }
                return Type.VARCHAR;
            }
            case "timestamp", "datetime" -> {
                if (eat("with", "time", "zone")) return Type.TIMESTAMPTZ;
                eat("without", "time", "zone");
                return Type.TIMESTAMP;
            }
            case "decimal", "numeric" -> {
                if (!eat("(")) return Type.decimal(18, 3);
                int a = integer(), s = eat(",") ? integer() : 0;
                need(")");
                return Type.decimal(a, s);
            }
            case "map" -> {
                need("(");
                Type k = type();
                need(",");
                Type v = type();
                need(")");
                return Type.map(k, v);
            }
            case "struct", "row" -> {
                need("(");
                var f = new ArrayList<Type.Field>();
                do { String n = ident(); f.add(new Type.Field(n, type())); } while (eat(","));
                need(")");
                return Type.struct(f);
            }
            default -> { p--; throw error("unknown type"); }
        }
    }
}
