package quernstone.file;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import quernstone.codec.AlpCodec;
import quernstone.codec.Bits;
import quernstone.codec.DictCodec;
import quernstone.codec.In;
import quernstone.codec.IntCodec;
import quernstone.codec.Out;
import quernstone.type.Interval;
import quernstone.type.SqlException;
import quernstone.type.Type;
import quernstone.vec.Vec;

/** One block of a column: a null map, then the values in the codec of their physical type. */
final class BlockCodec {
    /** Most child values a nested block may hold. */
    private static final int MAX_CHILD = 1 << 24;
    private static final int NONE = 0, ALL = 1, BITMAP = 2;

    private BlockCodec() { }

    static void encode(Vec v, int n, Out out) {
        if (!nulls(v, n, out)) return;
        switch (v.type.phys()) {
            case LONG -> IntCodec.encode(filled(v, n), 0, n, out);
            case DOUBLE -> AlpCodec.encode(filledDoubles(v, n), 0, n, out);
            case OBJECT -> objects(v, n, out);
        }
    }
    /** Returns false when there is nothing but nulls. */
    static boolean nulls(Vec v, int n, Out out) {
        if (v.type.kind() == Type.Kind.NULL) { out.u8(ALL); return false; }
        int count = 0;
        if (v.nul != null) for (int i = 0; i < n; i++) if (v.nul[i]) count++;
        if (count == 0) { out.u8(NONE); return true; }
        if (count == n) { out.u8(ALL); return false; }
        out.u8(BITMAP);
        long[] bits = new long[n];
        for (int i = 0; i < n; i++) bits[i] = v.nul[i] ? 1 : 0;
        Bits.pack(bits, 0, n, 0, 1, out);
        return true;
    }
    /** Returns null for "no nulls". */
    static boolean[] readNulls(In in, int n) {
        switch (in.u8()) {
            case NONE -> { return null; }
            case ALL -> { boolean[] r = new boolean[n]; Arrays.fill(r, true); return r; }
            case BITMAP -> {
                long[] bits = new long[n];
                Bits.unpack(in, bits, 0, n, 0, 1);
                boolean[] r = new boolean[n];
                for (int i = 0; i < n; i++) r[i] = bits[i] != 0;
                return r;
            }
            default -> throw In.bad("null map");
        }
    }
    private static boolean all(boolean[] nul) {
        if (nul == null) return false;
        for (boolean b : nul) if (!b) return false;
        return true;
    }
    /** Nulls repeat the previous value, which keeps runs and deltas intact. */
    private static long[] filled(Vec v, int n) {
        if (v.nul == null) return v.l;
        long[] r = Arrays.copyOf(v.l, n);
        int first = 0;
        while (first < n && v.nul[first]) first++;
        for (int i = 0; i < n; i++) if (v.nul[i]) r[i] = i < first ? v.l[first] : r[i - 1];
        return r;
    }
    private static double[] filledDoubles(Vec v, int n) {
        if (v.nul == null) return v.d;
        double[] r = Arrays.copyOf(v.d, n);
        for (int i = 0; i < n; i++) if (v.nul[i]) r[i] = i == 0 ? 0 : r[i - 1];
        return r;
    }
    private static void objects(Vec v, int n, Out out) {
        switch (v.type.kind()) {
            case VARCHAR -> DictCodec.encodeStrings(v.o, 0, n, out);
            case DECIMAL -> {
                long[] hi = new long[n], lo = new long[n];
                for (int i = 0; i < n; i++) {
                    BigInteger x = (BigInteger) v.o[i];
                    if (x == null) { if (i > 0) { hi[i] = hi[i - 1]; lo[i] = lo[i - 1]; } continue; }
                    if (x.bitLength() > 127) throw new SqlException("decimal does not fit 128 bits");
                    hi[i] = x.shiftRight(64).longValue();
                    lo[i] = x.longValue();
                }
                IntCodec.encode(hi, 0, n, out);
                IntCodec.encode(lo, 0, n, out);
            }
            case INTERVAL -> {
                long[][] part = new long[3][n];
                for (int i = 0; i < n; i++) if (v.o[i] instanceof Interval x) { part[0][i] = x.months(); part[1][i] = x.days(); part[2][i] = x.micros(); }
                for (long[] p : part) IntCodec.encode(p, 0, n, out);
            }
            case LIST -> {
                List<Object> items = new ArrayList<>();
                long[] len = new long[n];
                for (int i = 0; i < n; i++) if (v.o[i] instanceof List<?> l) { len[i] = l.size(); items.addAll(l); }
                IntCodec.encode(len, 0, n, out);
                child(v.type.elem(), items, out);
            }
            case MAP -> {
                List<Object> keys = new ArrayList<>(), vals = new ArrayList<>();
                long[] len = new long[n];
                for (int i = 0; i < n; i++) if (v.o[i] instanceof Map<?, ?> m) { len[i] = m.size(); keys.addAll(m.keySet()); vals.addAll(m.values()); }
                IntCodec.encode(len, 0, n, out);
                child(v.type.fields().get(0).type(), keys, out);
                child(v.type.fields().get(1).type(), vals, out);
            }
            case STRUCT -> {
                for (int f = 0; f < v.type.fields().size(); f++) {
                    List<Object> vals = new ArrayList<>(n);
                    for (int i = 0; i < n; i++) vals.add(v.o[i] == null || v.nul != null && v.nul[i] ? null : ((List<?>) v.o[i]).get(f));
                    child(v.type.fields().get(f).type(), vals, out);
                }
            }
            default -> throw new SqlException("cannot store " + v.type);
        }
    }
    private static void child(Type t, List<Object> vals, Out out) {
        if (vals.size() > MAX_CHILD) throw new SqlException("nested block above " + MAX_CHILD + " values");
        encode(Vec.fromBoxed(t, vals), vals.size(), out);
    }

    static Vec decode(In in, Type t, int n) {
        boolean[] nul = readNulls(in, n);
        Vec v = new Vec(t, n);
        v.nul = nul;
        if (all(nul)) return v;
        switch (t.phys()) {
            case LONG -> {
                IntCodec.decode(in, v.l, n);
                if (nul != null) for (int i = 0; i < n; i++) if (nul[i]) v.l[i] = 0;
            }
            case DOUBLE -> {
                AlpCodec.decode(in, v.d, n);
                if (nul != null) for (int i = 0; i < n; i++) if (nul[i]) v.d[i] = 0;
            }
            case OBJECT -> {
                readObjects(in, t, v.o, n);
                if (nul != null) for (int i = 0; i < n; i++) if (nul[i]) v.o[i] = null;
            }
        }
        return v;
    }
    private static void readObjects(In in, Type t, Object[] o, int n) {
        switch (t.kind()) {
            case VARCHAR -> DictCodec.decodeStrings(in, o, n);
            case DECIMAL -> {
                long[] hi = longs(in, n), lo = longs(in, n);
                for (int i = 0; i < n; i++) {
                    BigInteger low = BigInteger.valueOf(lo[i] & Long.MAX_VALUE);
                    if (lo[i] < 0) low = low.setBit(63);
                    o[i] = BigInteger.valueOf(hi[i]).shiftLeft(64).or(low);
                }
            }
            case INTERVAL -> {
                long[] m = longs(in, n), d = longs(in, n), u = longs(in, n);
                for (int i = 0; i < n; i++) o[i] = new Interval((int) m[i], (int) d[i], u[i]);
            }
            case LIST -> {
                long[] len = longs(in, n);
                List<Object> items = boxed(in, t.elem(), total(len));
                for (int i = 0, at = 0; i < n; at += (int) len[i++]) o[i] = new ArrayList<>(items.subList(at, at + (int) len[i]));
            }
            case MAP -> {
                long[] len = longs(in, n);
                int k = total(len);
                List<Object> keys = boxed(in, t.fields().get(0).type(), k), vals = boxed(in, t.fields().get(1).type(), k);
                for (int i = 0, at = 0; i < n; i++) {
                    var m = new LinkedHashMap<Object, Object>();
                    for (int j = 0; j < len[i]; j++, at++) m.put(keys.get(at), vals.get(at));
                    o[i] = m;
                }
            }
            case STRUCT -> {
                int k = t.fields().size();
                Object[][] rows = new Object[n][k];
                for (int f = 0; f < k; f++) {
                    List<Object> vals = boxed(in, t.fields().get(f).type(), n);
                    for (int i = 0; i < n; i++) rows[i][f] = vals.get(i);
                }
                for (int i = 0; i < n; i++) o[i] = new ArrayList<>(Arrays.asList(rows[i]));
            }
            default -> throw In.bad("block type");
        }
    }
    private static long[] longs(In in, int n) { long[] r = new long[n]; IntCodec.decode(in, r, n); return r; }
    private static int total(long[] len) {
        long sum = 0;
        for (long x : len) {
            if (x < 0 || x > MAX_CHILD) throw In.bad("nested length");
            sum += x;
        }
        if (sum > MAX_CHILD) throw In.bad("nested length");
        return (int) sum;
    }
    private static List<Object> boxed(In in, Type t, int n) {
        Vec v = decode(in, t, n);
        List<Object> r = new ArrayList<>(n);
        for (int i = 0; i < n; i++) r.add(v.get(i));
        return r;
    }

    static void writeType(Out out, Type t) {
        out.u8(t.kind().ordinal());
        if (t.isDecimal()) out.u8(t.p()).u8(t.s());
        else if (t.isNested()) {
            out.uvar(t.fields().size());
            for (Type.Field f : t.fields()) { out.str(f.name()); writeType(out, f.type()); }
        }
    }
    static Type readType(In in, int depth) {
        if (depth > 64) throw In.bad("type nesting");
        int k = in.u8();
        if (k >= Type.Kind.values().length) throw In.bad("type kind");
        Type.Kind kind = Type.Kind.values()[k];
        if (kind == Type.Kind.DECIMAL) return Type.decimal(in.u8(), in.u8());
        if (kind != Type.Kind.LIST && kind != Type.Kind.STRUCT && kind != Type.Kind.MAP) return new Type(kind, 0, 0, List.of());
        int n = in.size();
        if (kind == Type.Kind.LIST && n != 1 || kind == Type.Kind.MAP && n != 2) throw In.bad("type fields");
        List<Type.Field> f = new ArrayList<>();
        for (int i = 0; i < n; i++) f.add(new Type.Field(in.str(), readType(in, depth + 1)));
        return new Type(kind, 0, 0, List.copyOf(f));
    }
    /** A scalar for the zone map: absent, or its value. */
    static void writeScalar(Out out, Type t, Object v) {
        out.u8(v == null ? 0 : 1);
        switch (v) {
            case null -> { }
            case Boolean b -> out.u8(b ? 1 : 0);
            case Long x -> out.svar(x);
            case Double x -> out.i64(Double.doubleToRawLongBits(x));
            case BigDecimal x -> out.blob(x.unscaledValue().toByteArray());
            case String s -> out.str(s);
            default -> throw new SqlException("no zone map for " + t);
        }
    }
    static Object readScalar(In in, Type t) {
        if (in.u8() == 0) return null;
        return switch (t.kind()) {
            case BOOLEAN -> in.u8() != 0;
            case INTEGER, BIGINT, DATE, TIMESTAMP, TIMESTAMPTZ -> in.svar();
            case DOUBLE -> Double.longBitsToDouble(in.i64());
            case DECIMAL -> new BigDecimal(new BigInteger(in.blob()), t.s());
            case VARCHAR -> in.str();
            default -> throw In.bad("zone map type");
        };
    }
}
