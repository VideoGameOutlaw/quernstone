package quernstone.exec.expr;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import quernstone.plan.Expr.AggCall;
import quernstone.type.Interval;
import quernstone.type.SqlException;
import quernstone.type.Type;

/** Aggregate functions over boxed values. NULL inputs are skipped here; DISTINCT, FILTER and ORDER BY belong to the caller. */
public final class Aggregates {
    /** add and merge may change and return their first argument. merge(a, b) puts b's rows after a's. */
    public interface AggFunction {
        Object init();
        Object add(Object state, Object[] args);
        Object merge(Object a, Object b);
        Object finish(Object state);
    }
    private interface Step { Object apply(Object a, Object v); }
    private Aggregates() { }

    public static AggFunction create(AggCall call) {
        Type at = call.args().isEmpty() ? Type.NULL : call.args().get(0).type();
        Type bt = call.args().size() > 1 ? call.args().get(1).type() : Type.NULL;
        return switch (call.fn()) {
            case "count", "count_star" -> new Count(!call.args().isEmpty());
            case "sum" -> switch (call.type().kind()) {
                case DOUBLE -> new SumDouble(false, false);
                case DECIMAL -> fold((a, v) -> a == null ? v : Casts.fit(((BigDecimal) a).add((BigDecimal) v), call.type()));
                case INTERVAL -> fold((a, v) -> a == null ? v : ((Interval) a).plus((Interval) v));
                default -> new SumLong();
            };
            case "total" -> new SumDouble(false, true);
            case "avg" -> new SumDouble(true, false);
            case "min" -> fold((a, v) -> a == null || Values.compare(v, a, at) < 0 ? v : a);
            case "max" -> fold((a, v) -> a == null || Values.compare(v, a, at) > 0 ? v : a);
            case "any_value" -> fold((a, v) -> a == null ? v : a);
            case "first" -> new Edge(true);
            case "last" -> new Edge(false);
            case "bool_and" -> fold((a, v) -> a == null ? v : (Object) ((Boolean) a && (Boolean) v));
            case "bool_or" -> fold((a, v) -> a == null ? v : (Object) ((Boolean) a || (Boolean) v));
            case "bit_and" -> fold((a, v) -> a == null ? v : (Object) ((Long) a & (Long) v));
            case "bit_or" -> fold((a, v) -> a == null ? v : (Object) ((Long) a | (Long) v));
            case "bit_xor" -> fold((a, v) -> a == null ? v : (Object) ((Long) a ^ (Long) v));
            case "stddev", "stddev_samp", "stddev_pop", "variance", "var_samp", "var_pop", "corr", "covar_samp", "covar_pop" -> new Moments(call.fn());
            case "string_agg", "group_concat" -> new Concat();
            case "list", "array_agg" -> new Collect(true, s -> s);
            case "median" -> new Collect(false, s -> quantileCont(s, 0.5));
            case "quantile_cont" -> new Quantile(true, at);
            case "quantile_disc" -> new Quantile(false, at);
            case "approx_quantile" -> new ApproxQuantile();
            case "approx_count_distinct" -> new Hll();
            case "mode" -> new Counts(at, true);
            case "histogram" -> new Counts(at, false);
            case "arg_min" -> new ArgBest(bt, -1);
            case "arg_max" -> new ArgBest(bt, 1);
            default -> throw new SqlException("unknown aggregate " + call.fn());
        };
    }
    private static AggFunction fold(Step f) {
        return new AggFunction() {
            public Object init() { return null; }
            public Object add(Object s, Object[] a) { return a[0] == null ? s : f.apply(s, a[0]); }
            public Object merge(Object a, Object b) { return b == null ? a : a == null ? b : f.apply(a, b); }
            public Object finish(Object s) { return s; }
        };
    }
    private record Count(boolean skipNull) implements AggFunction {
        public Object init() { return new long[1]; }
        public Object add(Object s, Object[] a) { if (!skipNull || a[0] != null) ((long[]) s)[0]++; return s; }
        public Object merge(Object a, Object b) { ((long[]) a)[0] += ((long[]) b)[0]; return a; }
        public Object finish(Object s) { return ((long[]) s)[0]; }
    }
    /** 128-bit running sum, so the order of additions cannot cause a spurious overflow. */
    private static final class SumLong implements AggFunction {
        public Object init() { return new long[3]; }
        public Object add(Object s, Object[] a) {
            if (a[0] != null) { plus((long[]) s, (Long) a[0] >> 63, (Long) a[0]); ((long[]) s)[2]++; }
            return s;
        }
        private static void plus(long[] s, long hi, long lo) {
            long r = s[1] + lo;
            s[0] += hi + (Long.compareUnsigned(r, lo) < 0 ? 1 : 0);
            s[1] = r;
        }
        public Object merge(Object a, Object b) {
            long[] x = (long[]) a, y = (long[]) b;
            plus(x, y[0], y[1]);
            x[2] += y[2];
            return x;
        }
        public Object finish(Object s) {
            long[] x = (long[]) s;
            if (x[2] == 0) return null;
            if (x[0] != x[1] >> 63) throw new SqlException("integer overflow in sum");
            return x[1];
        }
    }
    /** Neumaier-compensated sum, so results barely depend on the order of morsels. */
    private record SumDouble(boolean avg, boolean zero) implements AggFunction {
        public Object init() { return new double[3]; }
        public Object add(Object s, Object[] a) {
            if (a[0] != null) { plus((double[]) s, (Double) a[0]); ((double[]) s)[2]++; }
            return s;
        }
        private static void plus(double[] s, double v) {
            double t = s[0] + v;
            s[1] += Math.abs(s[0]) >= Math.abs(v) ? (s[0] - t) + v : (v - t) + s[0];
            s[0] = t;
        }
        public Object merge(Object a, Object b) {
            double[] x = (double[]) a, y = (double[]) b;
            plus(x, y[0]);
            x[1] += y[1];
            x[2] += y[2];
            return x;
        }
        public Object finish(Object s) {
            double[] x = (double[]) s;
            if (x[2] == 0) return zero ? (Object) 0.0 : null;
            double r = Double.isFinite(x[0]) ? x[0] + x[1] : x[0];
            return avg ? r / x[2] : r;
        }
    }
    private record Edge(boolean first) implements AggFunction {
        public Object init() { return new Object[2]; }
        public Object add(Object s, Object[] a) {
            Object[] x = (Object[]) s;
            if (!first || x[1] == null) { x[0] = a[0]; x[1] = true; }
            return x;
        }
        public Object merge(Object a, Object b) {
            Object[] x = (Object[]) a, y = (Object[]) b;
            return y[1] == null ? x : x[1] == null || !first ? y : x;
        }
        public Object finish(Object s) { return ((Object[]) s)[0]; }
    }
    /** Welford/Chan co-moments: n, mean x, mean y, Mxx, Myy, Mxy. */
    private record Moments(String fn) implements AggFunction {
        public Object init() { return new double[6]; }
        public Object add(Object s, Object[] a) {
            if (a[0] == null || a.length > 1 && a[1] == null) return s;
            double[] m = (double[]) s;
            double x = (Double) a[0], y = a.length > 1 ? (Double) a[1] : x;
            m[0]++;
            double dx = x - m[1], dy = y - m[2];
            m[1] += dx / m[0];
            m[2] += dy / m[0];
            m[3] += dx * (x - m[1]);
            m[4] += dy * (y - m[2]);
            m[5] += dx * (y - m[2]);
            return m;
        }
        public Object merge(Object p, Object q) {
            double[] a = (double[]) p, b = (double[]) q;
            if (b[0] == 0) return a;
            if (a[0] == 0) return b;
            double n = a[0] + b[0], dx = b[1] - a[1], dy = b[2] - a[2], f = a[0] * b[0] / n;
            a[3] += b[3] + dx * dx * f;
            a[4] += b[4] + dy * dy * f;
            a[5] += b[5] + dx * dy * f;
            a[1] += dx * b[0] / n;
            a[2] += dy * b[0] / n;
            a[0] = n;
            return a;
        }
        public Object finish(Object s) {
            double[] m = (double[]) s;
            double n = m[0];
            return switch (fn) {
                case "stddev", "stddev_samp" -> n < 2 ? null : (Object) Math.sqrt(m[3] / (n - 1));
                case "stddev_pop" -> n < 1 ? null : (Object) Math.sqrt(m[3] / n);
                case "variance", "var_samp" -> n < 2 ? null : (Object) (m[3] / (n - 1));
                case "var_pop" -> n < 1 ? null : (Object) (m[3] / n);
                case "covar_samp" -> n < 2 ? null : (Object) (m[5] / (n - 1));
                case "covar_pop" -> n < 1 ? null : (Object) (m[5] / n);
                default -> n < 1 || m[3] == 0 || m[4] == 0 ? null : (Object) (m[5] / Math.sqrt(m[3] * m[4]));
            };
        }
    }
    /** state: {StringBuilder, separator of the first row}. */
    private static final class Concat implements AggFunction {
        public Object init() { return new Object[2]; }
        public Object add(Object s, Object[] a) {
            Object[] x = (Object[]) s;
            if (a[0] == null) return x;
            String sep = a.length > 1 ? a[1] == null ? "" : (String) a[1] : ",";
            if (x[0] == null) { x[0] = new StringBuilder((String) a[0]); x[1] = sep; } else ((StringBuilder) x[0]).append(sep).append((String) a[0]);
            return x;
        }
        public Object merge(Object p, Object q) {
            Object[] a = (Object[]) p, b = (Object[]) q;
            if (b[0] == null) return a;
            if (a[0] == null) return b;
            ((StringBuilder) a[0]).append((String) b[1]).append((StringBuilder) b[0]);
            return a;
        }
        public Object finish(Object s) { Object b = ((Object[]) s)[0]; return b == null ? null : b.toString(); }
    }
    private record Collect(boolean nulls, java.util.function.Function<List<Object>, Object> done) implements AggFunction {
        public Object init() { return new ArrayList<Object>(); }
        @SuppressWarnings("unchecked")
        public Object add(Object s, Object[] a) { if (nulls || a[0] != null) ((List<Object>) s).add(a[0]); return s; }
        @SuppressWarnings("unchecked")
        public Object merge(Object a, Object b) { ((List<Object>) a).addAll((List<Object>) b); return a; }
        @SuppressWarnings("unchecked")
        public Object finish(Object s) { return ((List<Object>) s).isEmpty() ? null : done.apply((List<Object>) s); }
    }
    private static Object quantileCont(List<Object> v, double q) {
        double[] d = new double[v.size()];
        for (int i = 0; i < d.length; i++) d[i] = (Double) v.get(i);
        java.util.Arrays.sort(d);
        double at = q * (d.length - 1);
        int lo = (int) Math.floor(at), hi = (int) Math.ceil(at);
        return lo == hi ? d[lo] : d[lo] + (d[hi] - d[lo]) * (at - lo);
    }
    private static double checkQ(Object q) {
        if (q == null || !((Double) q >= 0 && (Double) q <= 1)) throw new SqlException("quantile must be between 0 and 1");
        return (Double) q;
    }
    private record Quantile(boolean cont, Type t) implements AggFunction {
        static final class St { final ArrayList<Object> v = new ArrayList<>(); double q; }
        public Object init() { return new St(); }
        public Object add(Object s, Object[] a) {
            St st = (St) s;
            st.q = checkQ(a[1]);
            if (a[0] != null) st.v.add(a[0]);
            return st;
        }
        public Object merge(Object a, Object b) {
            St x = (St) a, y = (St) b;
            if (x.v.isEmpty()) return y;
            x.v.addAll(y.v);
            return x;
        }
        public Object finish(Object s) {
            St st = (St) s;
            if (st.v.isEmpty()) return null;
            if (cont) return quantileCont(st.v, st.q);
            st.v.sort((a, b) -> Values.compare(a, b, t));
            return st.v.get(Math.max(0, (int) Math.ceil(st.q * st.v.size()) - 1));
        }
    }
    /** Merging t-digest with the k1-like size bound 4 n q (1-q) / compression. */
    private static final class ApproxQuantile implements AggFunction {
        static final int COMPRESSION = 200, BUFFER = 1024;
        static final class St { double[] mean = new double[BUFFER], weight = new double[BUFFER]; int n; double q = 0.5, total, min = Double.POSITIVE_INFINITY, max = Double.NEGATIVE_INFINITY; }
        public Object init() { return new St(); }
        private static void put(St s, double m, double w) {
            if (s.n == BUFFER) {
                compress(s);
                if (s.n > BUFFER / 2) { s.n = halve(s); }
            }
            s.mean[s.n] = m;
            s.weight[s.n++] = w;
            s.total += w;
        }
        private static int halve(St s) {
            int k = 0;
            for (int i = 0; i + 1 < s.n; i += 2, k++) {
                double w = s.weight[i] + s.weight[i + 1];
                s.mean[k] = (s.mean[i] * s.weight[i] + s.mean[i + 1] * s.weight[i + 1]) / w;
                s.weight[k] = w;
            }
            if (s.n % 2 == 1) { s.mean[k] = s.mean[s.n - 1]; s.weight[k++] = s.weight[s.n - 1]; }
            return k;
        }
        private static void compress(St s) {
            Integer[] ix = new Integer[s.n];
            for (int i = 0; i < s.n; i++) ix[i] = i;
            java.util.Arrays.sort(ix, (a, b) -> Double.compare(s.mean[a], s.mean[b]));
            double[] m = new double[BUFFER], w = new double[BUFFER];
            int k = -1;
            double before = 0;
            for (Integer i : ix) {
                double mi = s.mean[i], wi = s.weight[i];
                if (k >= 0) {
                    double q = (before + (w[k] + wi) / 2) / s.total;
                    if (w[k] + wi <= Math.max(1, 4 * s.total * q * (1 - q) / COMPRESSION)) {
                        m[k] += (mi - m[k]) * wi / (w[k] + wi);
                        w[k] += wi;
                        continue;
                    }
                    before += w[k];
                }
                k++;
                m[k] = mi;
                w[k] = wi;
            }
            s.mean = m;
            s.weight = w;
            s.n = k + 1;
        }
        public Object add(Object st, Object[] a) {
            St s = (St) st;
            s.q = checkQ(a[1]);
            if (a[0] != null) {
                double v = (Double) a[0];
                s.min = Math.min(s.min, v);
                s.max = Math.max(s.max, v);
                put(s, v, 1);
            }
            return s;
        }
        public Object merge(Object p, Object r) {
            St a = (St) p, b = (St) r;
            if (b.n == 0) return a;
            if (a.n == 0) return b;
            for (int i = 0; i < b.n; i++) put(a, b.mean[i], b.weight[i]);
            a.min = Math.min(a.min, b.min);
            a.max = Math.max(a.max, b.max);
            return a;
        }
        public Object finish(Object st) {
            St s = (St) st;
            if (s.n == 0) return null;
            compress(s);
            double target = s.q * s.total, seen = 0, pm = s.min, pc = 0;
            for (int i = 0; i < s.n; i++) {
                double c = seen + s.weight[i] / 2;
                if (target <= c) return c == pc ? s.mean[i] : pm + (s.mean[i] - pm) * (target - pc) / (c - pc);
                pm = s.mean[i];
                pc = c;
                seen += s.weight[i];
            }
            return s.total == pc ? s.max : pm + (s.max - pm) * (target - pc) / (s.total - pc);
        }
    }
    /** HyperLogLog with 4096 registers and linear counting for small sets. */
    private static final class Hll implements AggFunction {
        static final int M = 4096;
        public Object init() { return new byte[M]; }
        public Object add(Object s, Object[] a) {
            if (a[0] != null) {
                long h = quernstone.codec.Hash.ofLong(Values.hash(a[0]));
                int r = (int) (h >>> 52);
                byte z = (byte) (Long.numberOfLeadingZeros(h << 12 | 1L << 11) + 1);
                byte[] b = (byte[]) s;
                if (z > b[r]) b[r] = z;
            }
            return s;
        }
        public Object merge(Object p, Object q) {
            byte[] a = (byte[]) p, b = (byte[]) q;
            for (int i = 0; i < M; i++) if (b[i] > a[i]) a[i] = b[i];
            return a;
        }
        public Object finish(Object s) {
            double sum = 0;
            int zero = 0;
            for (byte b : (byte[]) s) { sum += Math.scalb(1.0, -b); if (b == 0) zero++; }
            double e = 0.7213 / (1 + 1.079 / M) * M * M / sum;
            if (e <= 2.5 * M && zero > 0) e = M * Math.log((double) M / zero);
            return Math.round(e);
        }
    }
    private record Counts(Type t, boolean mode) implements AggFunction {
        public Object init() { return new TreeMap<Object, Long>((a, b) -> Values.compare(a, b, t)); }
        @SuppressWarnings("unchecked")
        public Object add(Object s, Object[] a) { if (a[0] != null) ((Map<Object, Long>) s).merge(a[0], 1L, Long::sum); return s; }
        @SuppressWarnings("unchecked")
        public Object merge(Object a, Object b) { ((Map<Object, Long>) b).forEach((k, v) -> ((Map<Object, Long>) a).merge(k, v, Long::sum)); return a; }
        @SuppressWarnings("unchecked")
        public Object finish(Object s) {
            var m = (Map<Object, Long>) s;
            if (m.isEmpty()) return null;
            if (!mode) return new LinkedHashMap<>(m);
            Object best = null;
            long n = 0;
            for (var e : m.entrySet()) if (e.getValue() > n) { best = e.getKey(); n = e.getValue(); }
            return best;
        }
    }
    private record ArgBest(Type t, int sign) implements AggFunction {
        public Object init() { return new Object[2]; }
        public Object add(Object s, Object[] a) {
            Object[] x = (Object[]) s;
            if (a[1] != null && (x[1] == null || Values.compare(a[1], x[1], t) * sign > 0)) { x[0] = a[0]; x[1] = a[1]; }
            return x;
        }
        public Object merge(Object a, Object b) { return add(a, (Object[]) b); }
        public Object finish(Object s) { return ((Object[]) s)[0]; }
    }
}
