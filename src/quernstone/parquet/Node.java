package quernstone.parquet;

import java.util.ArrayList;
import java.util.List;
import quernstone.codec.In;
import quernstone.type.SqlException;
import quernstone.type.Type;

/** A schema node with its Dremel levels, and its mapping to a SQL type. */
final class Node {
    static final int REQUIRED = 0, OPTIONAL = 1, REPEATED = 2;
    static final int P_BOOL = 0, P_INT32 = 1, P_INT64 = 2, P_INT96 = 3, P_FLOAT = 4, P_DOUBLE = 5, P_BYTES = 6, P_FIXED = 7;
    enum Shape { LEAF, LIST, MAP, STRUCT }

    final String name;
    final Shape shape;
    final Type type;
    /** Definition level from which the value itself is present (not NULL). */
    final int def;
    /** LIST and MAP: levels of the repeated group. Leaf: repetition level of the column. */
    final int repDef, rep;
    final int physical, fixedLen;
    /** A leaf's divisor-style unit adjustment for timestamps: 1000 for millis, -1000 for nanos, 0 for none. */
    final int unit;
    final boolean optional;
    final List<Node> kids;
    final List<String> path;
    /** Index among leaf columns; for groups, the first leaf below. */
    int leaf;

    private Node(String name, Shape shape, Type type, boolean optional, int def, int repDef, int rep, int physical, int fixedLen, int unit, List<Node> kids, List<String> path) {
        this.name = name; this.shape = shape; this.type = type; this.optional = optional; this.def = def; this.repDef = repDef;
        this.rep = rep; this.physical = physical; this.fixedLen = fixedLen; this.unit = unit; this.kids = kids; this.path = path;
    }
    void leaves(List<Node> out) {
        if (shape == Shape.LEAF) { leaf = out.size(); out.add(this); return; }
        leaf = out.size();
        for (Node k : kids) k.leaves(out);
    }

    private static List<String> add(List<String> p, String... more) {
        List<String> r = new ArrayList<>(p);
        r.addAll(List.of(more));
        return r;
    }
    /** The node this library writes for a type. */
    static Node of(String name, Type t, boolean optional, int d, int r, List<String> parent) {
        int def = d + (optional ? 1 : 0);
        List<String> path = add(parent, name);
        return switch (t.kind()) {
            case LIST -> new Node(name, Shape.LIST, t, optional, def, def + 1, r + 1, -1, 0, 0,
                List.of(of("element", t.elem(), true, def + 1, r + 1, add(path, "list"))), path);
            case MAP -> new Node(name, Shape.MAP, t, optional, def, def + 1, r + 1, -1, 0, 0,
                List.of(of("key", t.fields().get(0).type(), false, def + 1, r + 1, add(path, "key_value")),
                    of("value", t.fields().get(1).type(), true, def + 1, r + 1, add(path, "key_value"))), path);
            case STRUCT -> {
                List<Node> kids = new ArrayList<>();
                for (Type.Field f : t.fields()) kids.add(of(f.name(), f.type(), true, def, r, path));
                if (kids.isEmpty()) throw new SqlException("Parquet has no empty struct");
                yield new Node(name, Shape.STRUCT, t, optional, def, 0, r, -1, 0, 0, kids, path);
            }
            default -> {
                int phys = switch (t.kind()) {
                    case BOOLEAN -> P_BOOL;
                    case INTEGER, DATE -> P_INT32;
                    case BIGINT, TIMESTAMP, TIMESTAMPTZ -> P_INT64;
                    case DOUBLE -> P_DOUBLE;
                    case DECIMAL -> t.p() <= 9 ? P_INT32 : t.p() <= 18 ? P_INT64 : P_FIXED;
                    case INTERVAL -> P_FIXED;
                    case NULL -> P_INT32;
                    default -> P_BYTES;
                };
                yield new Node(name, Shape.LEAF, t, optional, def, 0, r, phys, t.kind() == Type.Kind.INTERVAL ? 12 : phys == P_FIXED ? 16 : 0, 0, List.of(), path);
            }
        };
    }
    void write(List<Object> out) {
        Thrift.Struct s = new Thrift.Struct().put(3, optional ? OPTIONAL : REQUIRED).put(4, name);
        out.add(s);
        switch (shape) {
            case LIST -> {
                s.put(5, 1).put(6, 3).put(10, new Thrift.Struct().put(3, new Thrift.Struct()));
                out.add(new Thrift.Struct().put(3, REPEATED).put(4, "list").put(5, 1));
            }
            case MAP -> {
                s.put(5, 1).put(6, 1).put(10, new Thrift.Struct().put(2, new Thrift.Struct()));
                out.add(new Thrift.Struct().put(3, REPEATED).put(4, "key_value").put(5, 2));
            }
            case STRUCT -> s.put(5, kids.size());
            case LEAF -> {
                s.put(1, physical);
                if (fixedLen > 0) s.put(2, fixedLen);
                switch (type.kind()) {
                    case VARCHAR -> s.put(6, 0).put(10, new Thrift.Struct().put(1, new Thrift.Struct()));
                    case DECIMAL -> s.put(6, 5).put(7, type.s()).put(8, type.p())
                        .put(10, new Thrift.Struct().put(5, new Thrift.Struct().put(1, type.s()).put(2, type.p())));
                    case DATE -> s.put(6, 6).put(10, new Thrift.Struct().put(6, new Thrift.Struct()));
                    case TIMESTAMP, TIMESTAMPTZ -> s.put(10, new Thrift.Struct().put(8, new Thrift.Struct()
                        .put(1, type.kind() == Type.Kind.TIMESTAMPTZ).put(2, new Thrift.Struct().put(2, new Thrift.Struct()))));
                    case INTERVAL -> s.put(6, 21);
                    case NULL -> s.put(10, new Thrift.Struct().put(11, new Thrift.Struct()));
                    default -> { }
                }
            }
        }
        for (Node k : kids) k.write(out);
    }

    /** Parses the flattened schema list of a file. */
    static final class Parser {
        private final List<Thrift.Struct> el;
        private int at = 1;
        Parser(List<Thrift.Struct> el) { this.el = el; }

        List<Node> parse() {
            if (el.isEmpty()) throw In.bad("empty schema");
            List<Node> r = new ArrayList<>();
            int n = el.get(0).i32(5, 0);
            for (int i = 0; i < n; i++) r.add(node(0, 0, List.of(), 0));
            if (at != el.size()) throw In.bad("schema size");
            return r;
        }
        private Thrift.Struct peek() {
            if (at >= el.size()) throw In.bad("schema ends early");
            return el.get(at);
        }
        private Node node(int d, int r, List<String> parent, int depth) {
            if (depth > 32) throw In.bad("schema depth");
            Thrift.Struct s = peek();
            int rep = s.i32(3, REQUIRED);
            // A repeated field outside a LIST group is a required list of required elements.
            if (rep == REPEATED) {
                String nm = s.str(4);
                Node item = body(s, false, d + 1, r + 1, parent, depth);
                return new Node(nm, Shape.LIST, Type.list(item.type), false, d, d + 1, r + 1, -1, 0, 0, List.of(item), add(parent, nm));
            }
            return body(s, rep == OPTIONAL, d, r, parent, depth);
        }
        private Node body(Thrift.Struct s, boolean optional, int d, int r, List<String> parent, int depth) {
            at++;
            String name = s.str(4);
            List<String> path = add(parent, name);
            int def = d + (optional ? 1 : 0), n = s.i32(5, 0), conv = s.i32(6, -1);
            Thrift.Struct log = s.structOrNull(10);
            if (s.has(1)) return leaf(s, name, optional, def, r, path, conv, log);
            boolean list = conv == 3 || log != null && log.has(3), map = conv == 1 || conv == 2 || log != null && log.has(2);
            if ((list || map) && n == 1 && peek().i32(3, 0) == REPEATED) {
                Thrift.Struct g = peek();
                String gn = g.str(4);
                int kids = g.i32(5, 0);
                if (map && kids == 2) {
                    at++;
                    Node k = node(def + 1, r + 1, add(path, gn), depth + 2), v = node(def + 1, r + 1, add(path, gn), depth + 2);
                    return new Node(name, Shape.MAP, Type.map(k.type, v.type), optional, def, def + 1, r + 1, -1, 0, 0, List.of(k, v), path);
                }
                if (list) {
                    // Backward compatibility: a repeated leaf, a multi-field group, "array" or "<name>_tuple" is the element itself.
                    boolean two = kids != 1 || gn.equals("array") || gn.equals(name + "_tuple");
                    Node e;
                    if (two) e = body(g, false, def + 1, r + 1, path, depth + 1);
                    else { at++; e = node(def + 1, r + 1, add(path, gn), depth + 2); }
                    return new Node(name, Shape.LIST, Type.list(e.type), optional, def, def + 1, r + 1, -1, 0, 0, List.of(e), path);
                }
            }
            if (n < 1) throw In.bad("schema group without fields");
            List<Node> kids = new ArrayList<>();
            List<Type.Field> f = new ArrayList<>();
            for (int i = 0; i < n; i++) { Node k = node(def, r, path, depth + 1); kids.add(k); f.add(new Type.Field(k.name, k.type)); }
            return new Node(name, Shape.STRUCT, Type.struct(f), optional, def, 0, r, -1, 0, 0, kids, path);
        }
        private Node leaf(Thrift.Struct s, String name, boolean optional, int def, int r, List<String> path, int conv, Thrift.Struct log) {
            int phys = s.i32(1), len = s.i32(2, 0), unit = 0;
            if (phys < 0 || phys > P_FIXED) throw In.bad("physical type");
            if (phys == P_FIXED && (len < 1 || len > 1 << 20)) throw In.bad("fixed length");
            boolean dec = conv == 5 || log != null && log.has(5);
            Type t;
            if (dec && (phys == P_INT32 || phys == P_INT64 || phys == P_FIXED || phys == P_BYTES)) {
                Thrift.Struct l = log == null ? null : log.structOrNull(5);
                t = l != null ? Type.decimal(l.i32(2), l.i32(1)) : Type.decimal(s.i32(8), s.i32(7, 0));
            } else if (log != null && log.has(11)) t = Type.NULL;
            else t = switch (phys) {
                case P_BOOL -> Type.BOOLEAN;
                case P_INT32 -> conv == 6 || log != null && log.has(6) ? Type.DATE : conv == 13 ? Type.BIGINT : Type.INTEGER;
                case P_INT64 -> {
                    if (conv == 9 || conv == 10) { unit = conv == 9 ? 1000 : 0; yield Type.TIMESTAMPTZ; }
                    if (log == null || !log.has(8)) yield Type.BIGINT;
                    Thrift.Struct ts = log.struct(8), u = ts.struct(2);
                    unit = u.has(1) ? 1000 : u.has(3) ? -1000 : 0;
                    yield ts.bool(1, false) ? Type.TIMESTAMPTZ : Type.TIMESTAMP;
                }
                case P_INT96 -> Type.TIMESTAMP;
                case P_FLOAT, P_DOUBLE -> Type.DOUBLE;
                case P_FIXED -> conv == 21 && len == 12 ? Type.INTERVAL : Type.VARCHAR;
                default -> Type.VARCHAR;
            };
            if (log != null && log.has(8) && phys == P_INT64) t = log.struct(8).bool(1, false) ? Type.TIMESTAMPTZ : Type.TIMESTAMP;
            return new Node(name, Shape.LEAF, t, optional, def, 0, r, phys, len, unit, List.of(), path);
        }
    }
}
