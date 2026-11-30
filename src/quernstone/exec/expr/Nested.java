package quernstone.exec.expr;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import quernstone.type.SqlException;
import quernstone.type.Type;

/** Functions on lists, structs and maps. */
final class Nested {
    private Nested() { }

    static Object concat(Object[] lists) {
        var r = new ArrayList<Object>();
        for (Object l : lists) r.addAll((List<?>) l);
        return r;
    }
    static Object contains(List<?> xs, Object v, Type t) {
        boolean unknown = false;
        for (Object x : xs) if (x == null) unknown = true; else if (Values.compare(x, v, t) == 0) return true;
        return unknown ? null : (Object) false;
    }
    /** 1-based inclusive bounds; negative bounds count from the end. */
    static Object slice(List<?> xs, long from, long to) {
        int n = xs.size();
        long i = from < 0 ? n + from + 1 : from, j = to < 0 ? n + to + 1 : to;
        i = Math.max(1, i);
        j = Math.min(n, j);
        return i > j ? new ArrayList<>() : new ArrayList<Object>(xs.subList((int) i - 1, (int) j));
    }
    static Object at(List<?> xs, long i) {
        long k = i < 0 ? xs.size() + i : i - 1;
        return i == 0 || k < 0 || k >= xs.size() ? null : xs.get((int) k);
    }
    static Object get(Map<?, ?> m, Object key, Type t) {
        for (var e : m.entrySet()) if (Values.equal(e.getKey(), key, t)) return e.getValue();
        return null;
    }
    static Object distinct(List<?> xs, Type t) {
        var seen = new TreeSet<Object>((a, b) -> Values.compare(a, b, t));
        var r = new ArrayList<Object>();
        for (Object x : xs) if (x != null && seen.add(x)) r.add(x);
        return r;
    }
    static Object sort(List<?> xs, Type t) {
        var r = new ArrayList<Object>(xs);
        r.sort(Comparator.nullsFirst((a, b) -> Values.compare(a, b, t)));
        return r;
    }
    static Object range(Object[] a) {
        long from = a.length == 1 ? 0 : (Long) a[0], to = a.length == 1 ? (Long) a[0] : (Long) a[1], step = a.length > 2 ? (Long) a[2] : 1;
        if (step == 0) throw new SqlException("range step must not be zero");
        var r = new ArrayList<Object>();
        for (long v = from; step > 0 ? v < to : v > to; ) {
            r.add(v);
            if (r.size() > 10_000_000) throw new SqlException("range too long");
            long n = v + step;
            if (((v ^ n) & (step ^ n)) < 0) break;
            v = n;
        }
        return r;
    }
    /** Field by name or 1-based position. */
    static Object field(List<?> s, Object key, Type t) {
        if (key instanceof Long i) {
            if (i < 1 || i > s.size()) throw new SqlException("struct has no field " + i);
            return s.get((int) (i - 1));
        }
        for (int i = 0; i < t.fields().size(); i++) if (t.fields().get(i).name().equalsIgnoreCase((String) key)) return s.get(i);
        throw new SqlException("struct has no field " + key);
    }
    static Object map(List<?> keys, List<?> values) {
        if (keys.size() != values.size()) throw new SqlException("map needs as many keys as values");
        var r = new LinkedHashMap<Object, Object>();
        for (int i = 0; i < keys.size(); i++) {
            if (keys.get(i) == null) throw new SqlException("map keys must not be NULL");
            if (r.containsKey(keys.get(i))) throw new SqlException("duplicate map key " + keys.get(i));
            r.put(keys.get(i), values.get(i));
        }
        return r;
    }
}
