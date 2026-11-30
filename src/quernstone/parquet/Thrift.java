package quernstone.parquet;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import quernstone.codec.In;
import quernstone.codec.Out;

/** The Thrift compact protocol, with structs as ordered maps from field id to value. */
final class Thrift {
    static final int BOOL = 1, I32 = 5, I64 = 6, BIN = 8, LIST = 9, STRUCT = 12;

    private Thrift() { }

    /** Values: Boolean, Integer, Long, Double, byte[], List, Struct. */
    static final class Struct {
        final TreeMap<Integer, Object> f = new TreeMap<>();
        Struct put(int id, Object v) {
            if (v != null) f.put(id, v instanceof String s ? s.getBytes(StandardCharsets.UTF_8) : v);
            return this;
        }
        boolean has(int id) { return f.containsKey(id); }
        private <T> T get(int id, Class<T> k) {
            Object v = f.get(id);
            if (!k.isInstance(v)) throw In.bad("thrift field " + id);
            return k.cast(v);
        }
        int i32(int id) { return get(id, Integer.class); }
        int i32(int id, int otherwise) { return has(id) ? i32(id) : otherwise; }
        long i64(int id) { return get(id, Long.class); }
        boolean bool(int id, boolean otherwise) { return has(id) ? get(id, Boolean.class) : otherwise; }
        byte[] bin(int id) { return get(id, byte[].class); }
        String str(int id) { return new String(bin(id), StandardCharsets.UTF_8); }
        Struct struct(int id) { return get(id, Struct.class); }
        Struct structOrNull(int id) { return has(id) ? struct(id) : null; }
        List<Struct> structs(int id) {
            List<Struct> r = new ArrayList<>();
            for (Object o : get(id, List.class)) {
                if (!(o instanceof Struct s)) throw In.bad("thrift list " + id);
                r.add(s);
            }
            return r;
        }
    }

    static void write(Out out, Struct s) {
        int last = 0;
        for (var e : s.f.entrySet()) {
            int id = e.getKey(), t = type(e.getValue());
            if (t == BOOL && !(Boolean) e.getValue()) t = 2;
            if (id - last > 0 && id - last <= 15) out.u8(id - last << 4 | t);
            else out.u8(t).svar(id);
            last = id;
            if (!(e.getValue() instanceof Boolean)) value(out, e.getValue());
        }
        out.u8(0);
    }
    private static int type(Object v) {
        return switch (v) {
            case Boolean b -> BOOL;
            case Integer i -> I32;
            case Long l -> I64;
            case byte[] b -> BIN;
            case List<?> l -> LIST;
            case Struct s -> STRUCT;
            default -> throw new IllegalArgumentException(v.getClass().getName());
        };
    }
    private static void value(Out out, Object v) {
        switch (v) {
            case Integer i -> out.svar(i);
            case Long l -> out.svar(l);
            case byte[] b -> out.blob(b);
            case Struct s -> write(out, s);
            case List<?> l -> {
                int t = l.isEmpty() ? STRUCT : l.get(0) instanceof String ? BIN : type(l.get(0));
                if (l.size() < 15) out.u8(l.size() << 4 | t); else out.u8(0xf0 | t).uvar(l.size());
                for (Object x : l) value(out, x instanceof String s ? s.getBytes(StandardCharsets.UTF_8) : x);
            }
            default -> throw new IllegalArgumentException(v.getClass().getName());
        }
    }

    static Struct read(In in) { return read(in, 0); }
    private static Struct read(In in, int depth) {
        if (depth > 32) throw In.bad("thrift nesting");
        Struct s = new Struct();
        int id = 0;
        while (true) {
            int h = in.u8();
            if (h == 0) return s;
            int d = h >> 4, t = h & 15;
            id = d == 0 ? (int) in.svar() : id + d;
            s.f.put(id, t == 1 ? Boolean.TRUE : t == 2 ? (Object) Boolean.FALSE : value(in, t, depth));
        }
    }
    private static Object value(In in, int t, int depth) {
        return switch (t) {
            case 1, 2 -> in.u8() == 1;
            case 3 -> (int) (byte) in.u8();
            case 4, I32 -> (int) in.svar();
            case I64 -> in.svar();
            case 7 -> Double.longBitsToDouble(in.i64());
            case BIN -> in.blob();
            case LIST, 10 -> {
                int h = in.u8(), n = h >> 4;
                if (n == 15) n = in.size();
                if (n > in.left()) throw In.bad("thrift list size");
                List<Object> l = new ArrayList<>();
                for (int i = 0; i < n; i++) l.add(value2(in, h & 15, depth));
                yield l;
            }
            case 11 -> {
                int n = in.size();
                if (n > 0) {
                    int kv = in.u8();
                    for (int i = 0; i < n; i++) { value2(in, kv >> 4, depth); value2(in, kv & 15, depth); }
                }
                yield List.of();
            }
            case STRUCT -> read(in, depth + 1);
            default -> throw In.bad("thrift type " + t);
        };
    }
    /** A value inside a container, where nesting must also be counted. */
    private static Object value2(In in, int t, int depth) {
        if (depth > 32) throw In.bad("thrift nesting");
        return value(in, t, depth + 1);
    }
}
