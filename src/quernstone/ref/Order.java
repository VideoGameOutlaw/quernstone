package quernstone.ref;

import java.math.BigDecimal;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** The reference interpreter's own value ordering and equality on boxed values. */
final class Order {
    private Order() { }

    /** Both non-null. NaN equals itself and is the largest double; -0.0 equals 0.0. */
    static int compare(Object a, Object b) {
        return switch (a) {
            case Long x -> Long.compare(x, (Long) b);
            case Double x -> Double.compare(x + 0.0, (Double) b + 0.0);
            case BigDecimal x -> x.compareTo((BigDecimal) b);
            case Boolean x -> Boolean.compare(x, (Boolean) b);
            case String x -> x.compareTo((String) b);
            case List<?> x -> lists(x, (List<?>) b);
            case Map<?, ?> x -> lists(List.copyOf(entries(x)), List.copyOf(entries((Map<?, ?>) b)));
            default -> cast(a, b);
        };
    }
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static int cast(Object a, Object b) { return ((Comparable) a).compareTo(b); }
    private static List<List<Object>> entries(Map<?, ?> m) {
        var r = new java.util.ArrayList<List<Object>>();
        for (var e : m.entrySet()) { var p = new java.util.ArrayList<Object>(); p.add(e.getKey()); p.add(e.getValue()); r.add(p); }
        return r;
    }
    private static int lists(List<?> a, List<?> b) {
        Iterator<?> i = a.iterator(), j = b.iterator();
        while (i.hasNext() && j.hasNext()) {
            int c = nullable(i.next(), j.next());
            if (c != 0) return c;
        }
        return Boolean.compare(i.hasNext(), j.hasNext());
    }
    /** NULL is larger than everything inside nested values. */
    private static int nullable(Object a, Object b) {
        if (a == null || b == null) return a == b ? 0 : a == null ? 1 : -1;
        return compare(a, b);
    }
    static boolean same(Object a, Object b) { return a == null || b == null ? a == b : compare(a, b) == 0; }

    /** A hashable stand-in: two values have equal keys exactly when same() holds. */
    static Object key(Object v) {
        return switch (v) {
            case null -> null;
            case BigDecimal d -> d.signum() == 0 ? BigDecimal.ZERO : d.stripTrailingZeros();
            case Double d -> Double.doubleToLongBits(d + 0.0);
            case List<?> l -> keys(l);
            case Map<?, ?> m -> keys(entries(m));
            default -> v;
        };
    }
    static List<Object> keys(Iterable<?> vs) {
        var r = new java.util.ArrayList<Object>();
        for (Object v : vs) r.add(key(v));
        return r;
    }
    static int keyed(Object a, Object b, boolean desc, boolean nullsFirst) {
        if (a == null || b == null) return Objects.equals(a, b) ? 0 : (a == null) == nullsFirst ? -1 : 1;
        int c = compare(a, b);
        return desc ? -c : c;
    }
}
