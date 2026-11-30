package quernstone.exec.expr;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import quernstone.codec.Hash;
import quernstone.type.Interval;
import quernstone.type.Type;
import quernstone.vec.Vec;

/** Ordering, equality and hashing of values, both boxed and inside vectors. */
public final class Values {
    private static final long NULL_HASH = 0x9E3779B97F4A7C15L;
    private Values() { }

    /** Code point order, which equals the order of the UTF-8 bytes. */
    public static int compareStrings(String a, String b) {
        int n = Math.min(a.length(), b.length());
        for (int i = 0; i < n; i++) {
            char x = a.charAt(i), y = b.charAt(i);
            if (x != y) {
                boolean sx = Character.isSurrogate(x), sy = Character.isSurrogate(y);
                if (sx != sy) return sx ? 1 : -1;
                return x < y ? -1 : 1;
            }
        }
        return Integer.compare(a.length(), b.length());
    }
    public static int compareDoubles(double a, double b) {
        if (a < b) return -1;
        if (a > b) return 1;
        if (a == b) return 0;
        boolean na = a != a, nb = b != b;
        return na == nb ? 0 : na ? 1 : -1;
    }
    /** Compares two non-null boxed values of one type. */
    public static int compare(Object a, Object b, Type t) {
        return switch (t.kind()) {
            case BOOLEAN -> Boolean.compare((Boolean) a, (Boolean) b);
            case INTEGER, BIGINT, DATE, TIMESTAMP, TIMESTAMPTZ -> Long.compare((Long) a, (Long) b);
            case DOUBLE -> compareDoubles((Double) a, (Double) b);
            case DECIMAL -> ((BigDecimal) a).compareTo((BigDecimal) b);
            case VARCHAR -> compareStrings((String) a, (String) b);
            case INTERVAL -> ((Interval) a).compareTo((Interval) b);
            case LIST -> compareLists((List<?>) a, (List<?>) b, t.elem(), null);
            case STRUCT -> compareLists((List<?>) a, (List<?>) b, null, t.fields());
            case MAP -> compareMaps((Map<?, ?>) a, (Map<?, ?>) b, t);
            case NULL -> 0;
        };
    }
    private static int nullable(Object a, Object b, Type t) {
        if (a == null || b == null) return a == b ? 0 : a == null ? -1 : 1;
        return compare(a, b, t);
    }
    private static int compareLists(List<?> a, List<?> b, Type elem, List<Type.Field> fields) {
        int n = Math.min(a.size(), b.size());
        for (int i = 0; i < n; i++) {
            int c = nullable(a.get(i), b.get(i), elem != null ? elem : fields.get(i).type());
            if (c != 0) return c;
        }
        return Integer.compare(a.size(), b.size());
    }
    private static int compareMaps(Map<?, ?> a, Map<?, ?> b, Type t) {
        Iterator<? extends Map.Entry<?, ?>> x = a.entrySet().iterator(), y = b.entrySet().iterator();
        while (x.hasNext() && y.hasNext()) {
            Map.Entry<?, ?> p = x.next(), q = y.next();
            int c = nullable(p.getKey(), q.getKey(), t.fields().get(0).type());
            if (c == 0) c = nullable(p.getValue(), q.getValue(), t.fields().get(1).type());
            if (c != 0) return c;
        }
        return Integer.compare(a.size(), b.size());
    }
    /** Compares two non-null vector slots of one type. */
    public static int compare(Vec a, int i, Vec b, int j) {
        if (a.l != null) return Long.compare(a.l[i], b.l[j]);
        if (a.d != null) return compareDoubles(a.d[i], b.d[j]);
        Object x = a.o[i], y = b.o[j];
        if (x instanceof String s) return compareStrings(s, (String) y);
        if (x instanceof BigInteger s) return s.compareTo((BigInteger) y);
        return compare(x, y, a.type);
    }
    /** IS NOT DISTINCT FROM on two vector slots. */
    public static boolean equal(Vec a, int i, Vec b, int j) {
        boolean na = a.nul != null && a.nul[i], nb = b.nul != null && b.nul[j];
        if (na || nb) return na && nb;
        if (a.l != null) return a.l[i] == b.l[j];
        if (a.d != null) return compareDoubles(a.d[i], b.d[j]) == 0;
        Object x = a.o[i], y = b.o[j];
        if (x instanceof String s) return s.equals(y);
        return compare(a, i, b, j) == 0;
    }
    public static boolean equal(Object a, Object b, Type t) { return nullable(a, b, t) == 0; }

    public static long hash(Vec v, int i) {
        if (v.nul != null && v.nul[i]) return NULL_HASH;
        if (v.l != null) return Hash.ofLong(v.l[i]);
        if (v.d != null) return Hash.ofDouble(v.d[i] != v.d[i] ? Double.NaN : v.d[i]);
        Object x = v.o[i];
        if (x instanceof String s) return Hash.ofString(s);
        if (x instanceof BigInteger b) return Hash.ofLong(b.hashCode());
        return hash(x);
    }
    /** Hashes a boxed value; equal values of one type hash alike. */
    public static long hash(Object x) {
        if (x == null) return NULL_HASH;
        if (x instanceof Long l) return Hash.ofLong(l);
        if (x instanceof Boolean b) return Hash.ofLong(b ? 1 : 0);
        if (x instanceof Double d) return Hash.ofDouble(d != d ? Double.NaN : d);
        if (x instanceof String s) return Hash.ofString(s);
        if (x instanceof BigDecimal b) return Hash.ofLong(b.signum() == 0 ? 0 : b.stripTrailingZeros().hashCode());
        if (x instanceof List<?> xs) {
            long h = 17;
            for (Object e : xs) h = Hash.ofLong(h * 31 + hash(e));
            return h;
        }
        if (x instanceof Map<?, ?> m) {
            long h = 19;
            for (var e : m.entrySet()) h = Hash.ofLong(h * 31 + hash(e.getKey()) * 7 + hash(e.getValue()));
            return h;
        }
        return Hash.ofLong(x.hashCode());
    }
}
