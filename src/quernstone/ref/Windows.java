package quernstone.ref;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import quernstone.exec.expr.Scalars;
import quernstone.plan.Expr;
import quernstone.plan.Expr.*;
import quernstone.plan.Rel;
import quernstone.type.Interval;
import quernstone.type.SqlException;
import quernstone.type.Type;

/** Window functions by brute force: the frame of every row is decided by testing every row of its partition. */
final class Windows {
    private Windows() { }

    static List<Object[]> run(Reference ref, Rel.Window w, List<Object[]> in, Env env) {
        Env e = Env.of(env, w.in().out());
        int width = w.in().out().size();
        var out = new ArrayList<Object[]>();
        for (Object[] r : in) out.add(java.util.Arrays.copyOf(r, width + w.calls().size()));
        for (int c = 0; c < w.calls().size(); c++) {
            WinCall call = w.calls().get(c);
            var parts = new LinkedHashMap<List<Object>, List<Integer>>();
            for (int i = 0; i < in.size(); i++) parts.computeIfAbsent(Order.keys(ref.ev.all(call.partition(), e.with(in.get(i)))), k -> new ArrayList<>()).add(i);
            for (List<Integer> p : parts.values()) {
                Comparator<Object[]> cmp = ref.by(call.order(), e);
                p.sort((a, b) -> cmp.compare(in.get(a), in.get(b)));
                var rows = new ArrayList<Object[]>();
                for (int i : p) rows.add(in.get(i));
                int[] groups = new int[rows.size()];
                for (int i = 1; i < groups.length; i++) groups[i] = groups[i - 1] + (cmp.compare(rows.get(i), rows.get(i - 1)) == 0 ? 0 : 1);
                One one = new One(ref, call, rows, e, cmp, groups);
                for (int i = 0; i < rows.size(); i++) out.get(p.get(i))[width + c] = one.value(i);
            }
        }
        return out;
    }

    private record One(Reference ref, WinCall call, List<Object[]> rows, Env e, Comparator<Object[]> cmp, int[] groups) {
        Object arg(int k, int row) { return ref.ev.eval(call.args().get(k), e.with(rows.get(row))); }
        boolean peer(int a, int b) { return cmp.compare(rows.get(a), rows.get(b)) == 0; }

        Object value(int i) {
            int n = rows.size();
            if (call.agg()) {
                var in = new ArrayList<Object[]>();
                for (int j : frame(i)) in.add(rows.get(j));
                return Aggs.run(ref, new AggCall(call.fn(), false, call.args(), call.filter(), List.of(), call.type()), in, e);
            }
            switch (call.fn()) {
                case "row_number": return (long) (i + 1);
                case "rank": return (long) (first(i) + 1);
                case "dense_rank": return (long) group(i) + 1;
                case "percent_rank": return n == 1 ? 0.0 : (double) first(i) / (n - 1);
                case "cume_dist": return (double) (last(i) + 1) / n;
                case "ntile": {
                    Object b = arg(0, i);
                    if (b == null) return null;
                    long k = (Long) b;
                    if (k < 1) throw new SqlException("ntile needs a positive bucket count");
                    long size = n / k, big = n % k;
                    return i < big * (size + 1) ? i / (size + 1) + 1 : size == 0 ? (long) i + 1 : big + (i - big * (size + 1)) / size + 1;
                }
                case "lag", "lead": {
                    long off = 1;
                    if (call.args().size() > 1) {
                        Object o = arg(1, i);
                        if (o == null) return null;
                        off = (Long) o;
                    }
                    if (call.fn().equals("lag")) off = -off;
                    int at = call.ignoreNulls() ? skip(i, off) : i + off < 0 || i + off >= n ? -1 : (int) (i + off);
                    return at >= 0 ? arg(0, at) : call.args().size() > 2 ? arg(2, i) : null;
                }
                case "first_value", "last_value", "nth_value": {
                    var vals = new ArrayList<Object>();
                    for (int j : frame(i)) { Object v = arg(0, j); if (v != null || !call.ignoreNulls()) vals.add(v); }
                    if (call.fn().equals("nth_value")) {
                        Object k = arg(1, i);
                        if (k == null) return null;
                        if ((Long) k < 1) throw new SqlException("nth_value needs a positive position");
                        return (Long) k <= vals.size() ? vals.get((int) ((Long) k - 1)) : null;
                    }
                    return vals.isEmpty() ? null : vals.get(call.fn().equals("first_value") ? 0 : vals.size() - 1);
                }
                default: throw new SqlException("unknown window function " + call.fn());
            }
        }
        private int skip(int i, long off) {
            if (off == 0) return i;
            int step = off > 0 ? 1 : -1;
            long left = Math.abs(off);
            for (int j = i + step; j >= 0 && j < rows.size(); j += step) if (arg(0, j) != null && --left == 0) return j;
            return -1;
        }
        int first(int i) { int j = i; while (j > 0 && peer(j - 1, i)) j--; return j; }
        int last(int i) { int j = i; while (j + 1 < rows.size() && peer(j + 1, i)) j++; return j; }
        int group(int i) { return groups[i]; }

        List<Integer> frame(int i) {
            Frame f = call.frame();
            var r = new ArrayList<Integer>();
            for (int j = 0; j < rows.size(); j++) {
                if (side(f, f.start(), i, j) < 0 || side(f, f.end(), i, j) > 0) continue;
                boolean out = switch (f.exclude()) {
                    case NONE -> false;
                    case CURRENT_ROW -> j == i;
                    case GROUP -> peer(i, j);
                    case TIES -> j != i && peer(i, j);
                };
                if (!out) r.add(j);
            }
            return r;
        }
        /** Where row j lies relative to a frame bound of row i: before (-), at (0) or after (+). */
        private int side(Frame f, Bound b, int i, int j) {
            if (b.kind() == BoundKind.UNBOUNDED_PRECEDING) return 1;
            if (b.kind() == BoundKind.UNBOUNDED_FOLLOWING) return -1;
            int sign = switch (b.kind()) { case PRECEDING -> -1; case FOLLOWING -> 1; default -> 0; };
            return switch (f.mode()) {
                case ROWS -> Long.compare(j, i + (sign == 0 ? 0 : sign * count(b)));
                case GROUPS -> Long.compare(group(j), group(i) + (sign == 0 ? 0 : sign * count(b)));
                case RANGE -> {
                    if (sign == 0) yield Integer.signum(cmp.compare(rows.get(j), rows.get(i)));
                    if (call.order().size() != 1) throw new SqlException("RANGE with an offset needs exactly one ORDER BY expression");
                    SortKey k = call.order().get(0);
                    Object vi = ref.ev.eval(k.e(), e.with(rows.get(i))), vj = ref.ev.eval(k.e(), e.with(rows.get(j)));
                    Object limit = vi == null ? null : shift(vi, k.e().type(), b.offset(), (sign > 0) != k.desc());
                    yield Order.keyed(vj, limit, k.desc(), k.nullsFirst());
                }
            };
        }
        private static long count(Bound b) {
            long n = ((Number) b.offset().value()).longValue();
            if (n < 0) throw new SqlException("frame offset must not be negative");
            return n;
        }
        private static Object shift(Object v, Type t, Const off, boolean up) {
            if (off.value() instanceof Interval iv)
                return Scalars.eval("+", new Object[] {v, up ? iv : iv.negate()}, new Type[] {t, Type.INTERVAL}, t.kind() == Type.Kind.DATE ? t : t);
            BigDecimal d = new BigDecimal(off.value().toString());
            if (d.signum() < 0) throw new SqlException("frame offset must not be negative");
            if (!up) d = d.negate();
            return switch (v) {
                case Long x -> BigDecimal.valueOf(x).add(d).longValueExact();
                case Double x -> x + d.doubleValue();
                case BigDecimal x -> x.add(d);
                default -> throw new SqlException("RANGE offset does not fit " + t);
            };
        }
    }
}
