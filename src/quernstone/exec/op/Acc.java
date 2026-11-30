package quernstone.exec.op;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.Arrays;
import java.util.List;
import quernstone.exec.expr.Aggregates;
import quernstone.exec.expr.Values;
import quernstone.plan.Expr.AggCall;
import quernstone.plan.Expr.SortKey;
import quernstone.type.SqlException;
import quernstone.type.Type;
import quernstone.vec.Vec;

/** The state of one aggregate call for many groups, stored by column. */
abstract class Acc {
    /** Makes room for groups 0..n-1. */
    abstract void reserve(int n);
    /** Feeds rows idx[0..n) (or 0..n when idx is null); group[row] is the row's group. */
    abstract void update(int[] group, int[] idx, int n, Vec[] args);
    /** Adds group i of other to group map[i]; negative entries are left out. */
    abstract void merge(Acc other, int[] map, int n);
    abstract Vec finish(int from, int n);
    long bytes() { return 0; }

    /** args are the argument vectors, then the sort key vectors of an ordered aggregate. */
    static Acc create(AggCall c) {
        if (c.distinct() || !c.order().isEmpty()) return new Gathered(c);
        return plain(c);
    }
    private static Acc plain(AggCall c) {
        if (c.fn().equals("count") || c.fn().equals("count_star")) return new Count(!c.args().isEmpty() && c.fn().equals("count"));
        if (c.args().isEmpty()) return new Generic(c);
        Type t = c.args().get(0).type();
        boolean num = t.isInt() || t.isDecimal();
        switch (c.fn()) {
            case "sum", "avg" -> {
                boolean avg = c.fn().equals("avg");
                if (t.kind() == Type.Kind.DOUBLE) return new SumDouble(avg);
                if (num) return t.phys() == Type.Phys.LONG ? new Sum128(avg, t, c.type()) : new SumBig(avg, t, c.type());
            }
            case "min", "max" -> { return new Best(t, c.fn().equals("max")); }
            default -> { }
        }
        return new Generic(c);
    }
    static int cap(int old, int n) { return n <= old ? old : Math.max(n, old * 2); }

    static final class Count extends Acc {
        private final boolean skipNull;
        private long[] v = new long[16];
        Count(boolean skipNull) { this.skipNull = skipNull; }
        void reserve(int n) { if (n > v.length) v = Arrays.copyOf(v, cap(v.length, n)); }
        void update(int[] g, int[] idx, int n, Vec[] a) {
            boolean[] nul = skipNull ? a[0].nul : null;
            for (int i = 0; i < n; i++) { int r = idx == null ? i : idx[i]; if (nul == null || !nul[r]) v[g[r]]++; }
        }
        void merge(Acc o, int[] map, int n) { long[] w = ((Count) o).v; for (int i = 0; i < n; i++) if (map[i] >= 0) v[map[i]] += w[i]; }
        Vec finish(int from, int n) { return Vec.ofLongs(Type.BIGINT, Arrays.copyOfRange(v, from, from + n), null); }
        @Override long bytes() { return 8L * v.length; }
    }
    /** Turns an exact sum and its count into the result value. */
    static void exact(Vec r, int i, BigInteger sum, long count, boolean avg, Type arg, Type out) {
        if (count == 0) { r.setNull(i); return; }
        if (!avg && out.isInt()) {
            if (sum.bitLength() > 63) throw new SqlException("integer overflow in sum");
            r.l[i] = sum.longValue();
        } else {
            BigDecimal d = new BigDecimal(sum, arg.s());
            if (!avg) {
                if (d.precision() - d.scale() > out.p() - out.s()) throw new SqlException("decimal overflow in sum");
                r.set(i, d);
            } else if (out.kind() == Type.Kind.DOUBLE) r.d[i] = arg.isInt() ? sum.doubleValue() / count : d.doubleValue() / count;
            else r.set(i, d.divide(BigDecimal.valueOf(count), out.s(), RoundingMode.HALF_UP));
        }
    }
    static final class Sum128 extends Acc {
        private final boolean avg;
        private final Type arg, out;
        private long[] lo = new long[16], hi = new long[16], count = new long[16];
        Sum128(boolean avg, Type arg, Type out) { this.avg = avg; this.arg = arg; this.out = out; }
        void reserve(int n) {
            if (n <= lo.length) return;
            int c = cap(lo.length, n);
            lo = Arrays.copyOf(lo, c);
            hi = Arrays.copyOf(hi, c);
            count = Arrays.copyOf(count, c);
        }
        void update(int[] g, int[] idx, int n, Vec[] a) {
            long[] v = a[0].l;
            boolean[] nul = a[0].nul;
            for (int i = 0; i < n; i++) {
                int r = idx == null ? i : idx[i];
                if (nul != null && nul[r]) continue;
                add(g[r], v[r] >> 63, v[r]);
                count[g[r]]++;
            }
        }
        private void add(int k, long h, long l) {
            long s = lo[k] + l;
            hi[k] += h + (Long.compareUnsigned(s, l) < 0 ? 1 : 0);
            lo[k] = s;
        }
        void merge(Acc other, int[] map, int n) {
            Sum128 o = (Sum128) other;
            for (int i = 0; i < n; i++) if (map[i] >= 0) { add(map[i], o.hi[i], o.lo[i]); count[map[i]] += o.count[i]; }
        }
        Vec finish(int from, int n) {
            Vec r = new Vec(out, n);
            for (int i = 0; i < n; i++) {
                int k = from + i;
                BigInteger s = hi[k] == lo[k] >> 63 ? BigInteger.valueOf(lo[k]) : BigInteger.valueOf(hi[k]).shiftLeft(64).add(new BigInteger(Long.toUnsignedString(lo[k])));
                exact(r, i, s, count[k], avg, arg, out);
            }
            return r;
        }
        @Override long bytes() { return 24L * lo.length; }
    }
    static final class SumBig extends Acc {
        private final boolean avg;
        private final Type arg, out;
        private BigInteger[] sum = new BigInteger[16];
        private long[] count = new long[16];
        SumBig(boolean avg, Type arg, Type out) { this.avg = avg; this.arg = arg; this.out = out; }
        void reserve(int n) { if (n > sum.length) { sum = Arrays.copyOf(sum, cap(sum.length, n)); count = Arrays.copyOf(count, sum.length); } }
        private void add(int k, BigInteger b) { if (b != null) sum[k] = sum[k] == null ? b : sum[k].add(b); }
        void update(int[] g, int[] idx, int n, Vec[] a) {
            for (int i = 0; i < n; i++) {
                int r = idx == null ? i : idx[i];
                if (a[0].isNull(r)) continue;
                add(g[r], (BigInteger) a[0].o[r]);
                count[g[r]]++;
            }
        }
        void merge(Acc other, int[] map, int n) {
            SumBig o = (SumBig) other;
            for (int i = 0; i < n; i++) if (map[i] >= 0) { add(map[i], o.sum[i]); count[map[i]] += o.count[i]; }
        }
        Vec finish(int from, int n) {
            Vec r = new Vec(out, n);
            for (int i = 0; i < n; i++) exact(r, i, sum[from + i], count[from + i], avg, arg, out);
            return r;
        }
        @Override long bytes() { return 64L * sum.length; }
    }
    /** Neumaier-compensated, so the order in which morsels arrive hardly matters. */
    static final class SumDouble extends Acc {
        private final boolean avg;
        private double[] sum = new double[16], comp = new double[16];
        private long[] count = new long[16];
        SumDouble(boolean avg) { this.avg = avg; }
        void reserve(int n) {
            if (n <= sum.length) return;
            int c = cap(sum.length, n);
            sum = Arrays.copyOf(sum, c);
            comp = Arrays.copyOf(comp, c);
            count = Arrays.copyOf(count, c);
        }
        private void add(int k, double v) {
            double s = sum[k], t = s + v;
            comp[k] += Math.abs(s) >= Math.abs(v) ? (s - t) + v : (v - t) + s;
            sum[k] = t;
        }
        void update(int[] g, int[] idx, int n, Vec[] a) {
            double[] v = a[0].d;
            boolean[] nul = a[0].nul;
            for (int i = 0; i < n; i++) {
                int r = idx == null ? i : idx[i];
                if (nul != null && nul[r]) continue;
                add(g[r], v[r]);
                count[g[r]]++;
            }
        }
        void merge(Acc other, int[] map, int n) {
            SumDouble o = (SumDouble) other;
            for (int i = 0; i < n; i++) if (map[i] >= 0) {
                add(map[i], o.sum[i]);
                comp[map[i]] += o.comp[i];
                count[map[i]] += o.count[i];
            }
        }
        Vec finish(int from, int n) {
            Vec r = new Vec(Type.DOUBLE, n);
            for (int i = 0; i < n; i++) {
                int k = from + i;
                if (count[k] == 0) { r.setNull(i); continue; }
                double s = Double.isFinite(sum[k]) ? sum[k] + comp[k] : sum[k];
                r.d[i] = avg ? s / count[k] : s;
            }
            return r;
        }
        @Override long bytes() { return 24L * sum.length; }
    }
    static final class Best extends Acc {
        private final int sign;
        private final Vec v;
        private boolean[] set = new boolean[16];
        Best(Type t, boolean max) { sign = max ? 1 : -1; v = new Vec(t, 16); }
        void reserve(int n) {
            if (n <= set.length) return;
            set = Arrays.copyOf(set, cap(set.length, n));
            Rows.grow(v, set.length);
        }
        void update(int[] g, int[] idx, int n, Vec[] a) {
            Vec x = a[0];
            for (int i = 0; i < n; i++) {
                int r = idx == null ? i : idx[i];
                if (!x.isNull(r)) offer(g[r], x, r);
            }
        }
        private void offer(int k, Vec x, int r) {
            if (set[k] && (x.l != null ? Long.compare(x.l[r], v.l[k]) : Values.compare(x, r, v, k)) * sign <= 0) return;
            set[k] = true;
            v.copyFrom(k, x, r);
        }
        void merge(Acc other, int[] map, int n) {
            Best o = (Best) other;
            for (int i = 0; i < n; i++) if (map[i] >= 0 && o.set[i]) offer(map[i], o.v, i);
        }
        Vec finish(int from, int n) {
            Vec r = new Vec(v.type, n);
            for (int i = 0; i < n; i++) if (set[from + i]) r.copyFrom(i, v, from + i); else r.setNull(i);
            return r;
        }
        @Override long bytes() { return 16L * set.length; }
    }
    static Object[] boxed(Vec[] a, int n, int r) {
        Object[] x = new Object[n];
        for (int c = 0; c < n; c++) x[c] = a[c].get(r);
        return x;
    }
    static final class Generic extends Acc {
        private final AggCall call;
        private final Aggregates.AggFunction f;
        private Object[] state = new Object[0];
        Generic(AggCall c) { call = c; f = Aggregates.create(c); }
        void reserve(int n) {
            int old = state.length;
            if (n <= old) return;
            state = Arrays.copyOf(state, cap(Math.max(old, 8), n));
            for (int i = old; i < state.length; i++) state[i] = f.init();
        }
        void update(int[] g, int[] idx, int n, Vec[] a) {
            int args = call.args().size();
            for (int i = 0; i < n; i++) {
                int r = idx == null ? i : idx[i];
                state[g[r]] = f.add(state[g[r]], boxed(a, args, r));
            }
            rows += n;
        }
        private long rows;
        void merge(Acc other, int[] map, int n) {
            Generic o = (Generic) other;
            for (int i = 0; i < n; i++) if (map[i] >= 0) state[map[i]] = f.merge(state[map[i]], o.state[i]);
            rows += o.rows;
        }
        Vec finish(int from, int n) {
            Vec r = new Vec(call.type(), n);
            for (int i = 0; i < n; i++) r.set(i, f.finish(state[from + i]));
            return r;
        }
        @Override long bytes() { return 64L * state.length + 16 * rows; }
    }
    /** DISTINCT and ordered aggregates: keeps the (distinct) input rows and feeds them, in order, at the end. */
    static final class Gathered extends Acc {
        private final AggCall call;
        private final int args;
        private final SortKey[] keys;
        private GroupTable seen;
        private Rows rows;
        private int groups;
        private Vec result;

        Gathered(AggCall c) {
            call = c;
            args = c.args().size();
            keys = c.order().toArray(SortKey[]::new);
        }
        void reserve(int n) { groups = Math.max(groups, n); }
        private void init(Vec[] a) {
            if (rows != null) return;
            Type[] t = new Type[a.length + 1];
            t[0] = Type.BIGINT;
            for (int i = 0; i < a.length; i++) t[i + 1] = a[i].type;
            rows = new Rows(t);
            if (call.distinct()) seen = new GroupTable(Arrays.copyOf(t, 1 + args));
        }
        void update(int[] g, int[] idx, int n, Vec[] a) {
            init(a);
            long[] gl = new long[a.length == 0 ? g.length : Math.max(g.length, 1)];
            for (int i = 0; i < n; i++) { int r = idx == null ? i : idx[i]; gl[r] = g[r]; }
            Vec[] v = new Vec[a.length + 1];
            v[0] = Vec.ofLongs(Type.BIGINT, gl, null);
            System.arraycopy(a, 0, v, 1, a.length);
            take(v, idx, n);
        }
        private void take(Vec[] v, int[] idx, int n) {
            if (seen == null) { rows.append(v, idx, n); return; }
            Vec[] k = Arrays.copyOf(v, 1 + args);
            for (int i = 0; i < n; i++) {
                int r = idx == null ? i : idx[i];
                long h = Keys.hash(k[0], r);
                for (int c = 1; c < k.length; c++) h = Keys.mix(h * 31 + Keys.hash(k[c], r));
                int before = seen.size();
                if (seen.findOrAdd(k, r, h) == before) rows.appendRow(v, r);
            }
        }
        void merge(Acc other, int[] map, int n) {
            Gathered o = (Gathered) other;
            if (o.rows == null) return;
            init(Arrays.copyOfRange(o.rows.v, 1, o.rows.v.length));
            long[] gl = new long[o.rows.n];
            int[] idx = new int[o.rows.n];
            int m = 0;
            for (int i = 0; i < gl.length; i++) {
                int to = map[(int) o.rows.v[0].l[i]];
                gl[i] = to;
                if (to >= 0) idx[m++] = i;
            }
            Vec[] v = o.rows.v.clone();
            v[0] = Vec.ofLongs(Type.BIGINT, gl, null);
            take(v, idx, m);
        }
        Vec finish(int from, int n) {
            if (result == null) {
                Acc inner = plain(new AggCall(call.fn(), false, call.args(), null, List.of(), call.type()));
                inner.reserve(Math.max(1, groups));
                if (rows != null && rows.n > 0) {
                    int[] order = new int[rows.n], g = new int[rows.n];
                    for (int i = 0; i < order.length; i++) { order[i] = i; g[i] = (int) rows.v[0].l[i]; }
                    Vec[] k = Arrays.copyOfRange(rows.v, 1 + args, rows.v.length);
                    if (keys.length > 0) Keys.sort(order, 0, order.length, (a, b) -> Keys.compare(k, a, k, b, keys));
                    inner.update(g, order, order.length, Arrays.copyOfRange(rows.v, 1, 1 + args));
                }
                result = inner.finish(0, groups);
            }
            int[] sel = new int[n];
            for (int i = 0; i < n; i++) sel[i] = from + i;
            return result.take(sel, n);
        }
        @Override long bytes() { return rows == null ? 0 : rows.bytes() + (seen == null ? 0 : seen.bytes()); }
    }
}
