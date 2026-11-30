package quernstone.io;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import quernstone.type.SqlException;
import quernstone.type.Type;

/**
 * Reads newline-delimited JSON or one JSON array. Objects become structs over the union of their keys, arrays become
 * lists, integers outside 64 bits and fractions become doubles, and values without a common type become JSON text.
 */
public final class JsonReader {
    private static final int MAX_DEPTH = 256;
    private final String s;
    private int p;

    private JsonReader(String s) { this.s = s; }

    public static CsvReader.Table read(Path p) {
        try { return parse(Files.readString(p)); }
        catch (IOException e) { throw new SqlException("cannot read " + p + ": " + e, e); }
    }
    public static CsvReader.Table parse(String text) {
        JsonReader r = new JsonReader(text.startsWith("﻿") ? text.substring(1) : text);
        List<Object> docs = new ArrayList<>();
        r.space();
        while (r.p < r.s.length()) { docs.add(r.value(0)); r.space(); }
        if (docs.size() == 1 && docs.get(0) instanceof List<?> l) docs = new ArrayList<>(l);
        if (docs.isEmpty()) throw new SqlException("empty JSON file");
        boolean objects = docs.stream().allMatch(d -> d instanceof Map);
        List<String> names = new ArrayList<>();
        List<Type> types = new ArrayList<>();
        List<List<Object>> cols = new ArrayList<>();
        Type t = infer(docs);
        if (objects && t.kind() == Type.Kind.STRUCT) {
            for (Type.Field f : t.fields()) column(f.name(), f.type(), docs.stream().map(d -> ((Map<?, ?>) d).get(f.name())).toList(), names, types, cols);
        } else column("value", t, docs, names, types, cols);
        return new CsvReader.Table(names, types, Text.batches(types, cols, docs.size()));
    }

    private static void column(String name, Type t, List<?> docs, List<String> names, List<Type> types, List<List<Object>> cols) {
        names.add(name);
        types.add(t);
        List<Object> c = new ArrayList<>();
        for (Object d : docs) c.add(convert(d, t));
        cols.add(c);
    }
    private static Type infer(Iterable<?> values) {
        boolean bool = false, num = false, real = false, str = false, list = false, obj = false;
        List<Object> items = new ArrayList<>();
        Map<String, List<Object>> fields = new LinkedHashMap<>();
        for (Object v : values) switch (v) {
            case null -> { }
            case Boolean b -> bool = true;
            case Long l -> num = true;
            case Double d -> { num = true; real = true; }
            case String x -> str = true;
            case List<?> l -> { list = true; items.addAll(l); }
            case Map<?, ?> m -> {
                obj = true;
                for (var e : m.entrySet()) fields.computeIfAbsent((String) e.getKey(), k -> new ArrayList<>()).add(e.getValue());
            }
            default -> throw new IllegalStateException();
        }
        int kinds = (bool ? 1 : 0) + (num ? 1 : 0) + (str ? 1 : 0) + (list ? 1 : 0) + (obj ? 1 : 0);
        if (kinds != 1) return Type.VARCHAR;
        if (bool) return Type.BOOLEAN;
        if (num) return real ? Type.DOUBLE : Type.BIGINT;
        if (str) return Type.VARCHAR;
        if (list) return Type.list(infer(items));
        if (fields.isEmpty()) return Type.VARCHAR;
        List<Type.Field> f = new ArrayList<>();
        for (var e : fields.entrySet()) f.add(new Type.Field(e.getKey(), infer(e.getValue())));
        return Type.struct(f);
    }
    private static Object convert(Object v, Type t) {
        if (v == null) return null;
        return switch (t.kind()) {
            case DOUBLE -> ((Number) v).doubleValue();
            case LIST -> {
                List<Object> r = new ArrayList<>();
                for (Object x : (List<?>) v) r.add(convert(x, t.elem()));
                yield r;
            }
            case STRUCT -> {
                List<Object> r = new ArrayList<>();
                for (Type.Field f : t.fields()) r.add(convert(((Map<?, ?>) v).get(f.name()), f.type()));
                yield r;
            }
            case VARCHAR -> {
                if (v instanceof String) yield v;
                var sb = new StringBuilder();
                write(sb, v);
                yield sb.toString();
            }
            default -> v;
        };
    }
    private static void write(StringBuilder sb, Object v) {
        switch (v) {
            case String x -> Text.quote(sb, x);
            case List<?> l -> {
                String sep = "[";
                for (Object x : l) { sb.append(sep); write(sb, x); sep = ","; }
                sb.append(l.isEmpty() ? "[]" : "]");
            }
            case Map<?, ?> m -> {
                String sep = "{";
                for (var e : m.entrySet()) { sb.append(sep); Text.quote(sb, (String) e.getKey()); sb.append(':'); write(sb, e.getValue()); sep = ","; }
                sb.append(m.isEmpty() ? "{}" : "}");
            }
            case null, default -> sb.append(v);
        }
    }

    private SqlException bad(String why) { return new SqlException("JSON offset " + p + ": " + why); }
    private void space() { while (p < s.length() && s.charAt(p) <= ' ') p++; }
    private char peek() {
        space();
        if (p >= s.length()) throw bad("unexpected end");
        return s.charAt(p);
    }
    private void expect(char c) {
        if (peek() != c) throw bad("expected '" + c + "'");
        p++;
    }
    private Object value(int depth) {
        if (depth > MAX_DEPTH) throw bad("nesting too deep");
        char c = peek();
        switch (c) {
            case '{' -> {
                p++;
                var m = new LinkedHashMap<String, Object>();
                if (peek() == '}') { p++; return m; }
                while (true) {
                    if (peek() != '"') throw bad("expected a key");
                    String k = string();
                    expect(':');
                    m.put(k, value(depth + 1));
                    if (peek() == ',') { p++; continue; }
                    expect('}');
                    return m;
                }
            }
            case '[' -> {
                p++;
                var l = new ArrayList<Object>();
                if (peek() == ']') { p++; return l; }
                while (true) {
                    l.add(value(depth + 1));
                    if (peek() == ',') { p++; continue; }
                    expect(']');
                    return l;
                }
            }
            case '"' -> { return string(); }
            case 't' -> { return word("true", Boolean.TRUE); }
            case 'f' -> { return word("false", Boolean.FALSE); }
            case 'n' -> { return word("null", null); }
            default -> { return number(); }
        }
    }
    private Object word(String w, Object v) {
        if (!s.startsWith(w, p)) throw bad("unexpected token");
        p += w.length();
        return v;
    }
    private Object number() {
        int q = p;
        while (p < s.length() && "+-0123456789.eE".indexOf(s.charAt(p)) >= 0) p++;
        String t = s.substring(q, p);
        if (t.isEmpty()) throw bad("unexpected '" + s.charAt(p) + "'");
        try {
            if (t.indexOf('.') < 0 && t.indexOf('e') < 0 && t.indexOf('E') < 0) {
                BigDecimal d = new BigDecimal(t);
                return d.precision() <= 18 ? (Object) d.longValueExact() : longOrDouble(d);
            }
            return Double.parseDouble(t);
        } catch (NumberFormatException e) { throw bad("bad number " + t); }
    }
    private static Object longOrDouble(BigDecimal d) {
        try { return d.longValueExact(); } catch (ArithmeticException e) { return d.doubleValue(); }
    }
    private String string() {
        var sb = new StringBuilder();
        p++;
        while (true) {
            if (p >= s.length()) throw bad("unterminated string");
            char c = s.charAt(p++);
            if (c == '"') return sb.toString();
            if (c != '\\') { sb.append(c); continue; }
            if (p >= s.length()) throw bad("unterminated string");
            char e = s.charAt(p++);
            switch (e) {
                case 'n' -> sb.append('\n');
                case 't' -> sb.append('\t');
                case 'r' -> sb.append('\r');
                case 'b' -> sb.append('\b');
                case 'f' -> sb.append('\f');
                case '"', '\\', '/' -> sb.append(e);
                case 'u' -> {
                    if (p + 4 > s.length()) throw bad("bad escape");
                    int x = 0;
                    for (int i = 0; i < 4; i++) {
                        int h = Character.digit(s.charAt(p++), 16);
                        if (h < 0) throw bad("bad escape");
                        x = x * 16 + h;
                    }
                    sb.append((char) x);
                }
                default -> throw bad("bad escape");
            }
        }
    }
}
