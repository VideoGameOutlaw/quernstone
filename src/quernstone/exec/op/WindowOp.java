package quernstone.exec.op;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import quernstone.exec.expr.Evaluator;
import quernstone.plan.Expr;
import quernstone.plan.Expr.Frame;
import quernstone.plan.Expr.SortKey;
import quernstone.plan.Expr.WinCall;
import quernstone.plan.Rel;
import quernstone.type.SqlException;
import quernstone.type.Type;
import quernstone.vec.Batch;
import quernstone.vec.Vec;

/** Window functions: materialises the input, sorts once per distinct specification, and computes partitions in parallel. */
final class WindowOp extends Op {
    private final Op in;
    private final List<WinCall> calls;
    private record Spec(List<Expr> partition, List<SortKey> order) { }

    WindowOp(Rel.Window w, Op in) {
        super(w.out(), "Window", w.calls().stream().map(c -> c.fn() + "(" + String.join(", ", c.args().stream().map(Object::toString).toList()) + ")").collect(java.util.stream.Collectors.joining(", ")), in);
        this.in = in;
        calls = w.calls();
    }
    private Vec[] evaluate(Ctx cx, List<Expr> exprs, List<Batch> input) {
        Rows r = new Rows(exprs.stream().map(Expr::type).toArray(Type[]::new));
        if (exprs.isEmpty()) return r.v;
        var ev = new Evaluator(exprs, in.out, cx.settings.mode);
        for (Batch b : input) r.append(new Batch(ev.eval(b), b.n));
        return r.v;
    }
    @Override public void run(Ctx cx, Sink sink) {
        var c = new Collect(this);
        Ctx.run(in, cx, c);
        List<Batch> input = c.batches();
        int n = 0;
        for (Batch b : input) n += b.n;
        Vec[] results = new Vec[calls.size()];
        var specs = new LinkedHashMap<Spec, List<Integer>>();
        for (int i = 0; i < results.length; i++) {
            results[i] = new Vec(calls.get(i).type(), n);
            results[i].nul = new boolean[n];
            specs.computeIfAbsent(new Spec(calls.get(i).partition(), calls.get(i).order()), k -> new ArrayList<>()).add(i);
        }
        for (var e : specs.entrySet()) if (n > 0) compute(cx, e.getKey(), e.getValue(), input, n, results);
        int[] start = new int[input.size()];
        for (int i = 1; i < start.length; i++) start[i] = start[i - 1] + input.get(i - 1).n;
        int width = in.out.size();
        cx.parallel(input.size(), sink, (i, local) -> {
            Batch b = input.get(i);
            int[] sel = new int[b.n];
            for (int k = 0; k < b.n; k++) sel[k] = start[i] + k;
            Vec[] v = Arrays.copyOf(b.cols, width + results.length);
            for (int k = 0; k < results.length; k++) v[width + k] = results[k].take(sel, b.n);
            emit(sink, local, new Batch(v, b.n));
        });
    }
    private void compute(Ctx cx, Spec spec, List<Integer> which, List<Batch> input, int n, Vec[] results) {
        Vec[] part = evaluate(cx, spec.partition, input);
        Vec[] keys = evaluate(cx, spec.order.stream().map(SortKey::e).toList(), input);
        SortKey[] sorts = spec.order.toArray(SortKey[]::new), partSorts = new SortKey[part.length];
        for (int i = 0; i < part.length; i++) partSorts[i] = new SortKey(spec.partition.get(i), false, false);
        int[] order = Keys.sortedIndex(cx, n, (a, b) -> {
            int x = Keys.compare(part, a, part, b, partSorts);
            if (x == 0) x = Keys.compare(keys, a, keys, b, sorts);
            return x != 0 ? x : Integer.compare(a, b);
        });
        var bounds = new ArrayList<Integer>();
        for (int i = 0; i < n; i++) if (i == 0 || Keys.compare(part, order[i - 1], part, order[i], partSorts) != 0) bounds.add(i);
        bounds.add(n);
        Vec[][] args = new Vec[results.length][], pass = new Vec[results.length][];
        for (int i : which) {
            args[i] = evaluate(cx, calls.get(i).args(), input);
            pass[i] = calls.get(i).filter() == null ? new Vec[] {null} : evaluate(cx, List.of(calls.get(i).filter()), input);
        }
        int parts = bounds.size() - 1, group = Math.max(1, parts / 64);
        cx.parallel((parts + group - 1) / group, t -> {
            for (int p = t * group; p < Math.min(parts, (t + 1) * group); p++) {
                int base = bounds.get(p), m = bounds.get(p + 1) - base;
                int[] ps = new int[m], pe = new int[m];
                for (int i = 0; i < m; ) {
                    int j = i + 1;
                    while (j < m && Keys.compare(keys, order[base + i], keys, order[base + j], sorts) == 0) j++;
                    for (int k = i; k < j; k++) { ps[k] = i; pe[k] = j; }
                    i = j;
                }
                for (int i : which) call(calls.get(i), args[i], pass[i][0], keys, sorts, order, base, m, ps, pe, results[i]);
            }
        });
    }
    private static void call(WinCall w, Vec[] a, Vec pass, Vec[] keys, SortKey[] sorts, int[] order, int base, int m, int[] ps, int[] pe, Vec out) {
        Frame frame = w.frame() == null ? Frame.DEFAULT : w.frame();
        if (w.agg()) {
            WindowAgg.run(w, new Frames(frame, m, ps, pe, keys, sorts, order, base), a, pass, order, base, m, out);
            return;
        }
        switch (w.fn()) {
            case "first_value", "last_value", "nth_value" -> value(w, new Frames(frame, m, ps, pe, keys, sorts, order, base), a, order, base, m, out);
            case "lag", "lead" -> shift(w, a, order, base, m, out);
            default -> rank(w, a, order, base, m, ps, pe, out);
        }
    }
    private static void rank(WinCall w, Vec[] a, int[] order, int base, int m, int[] ps, int[] pe, Vec out) {
        long dense = 0, buckets = 0;
        for (int i = 0; i < m; i++) {
            int r = order[base + i];
            if (ps[i] == i) dense++;
            switch (w.fn()) {
                case "row_number" -> out.l[r] = i + 1;
                case "rank" -> out.l[r] = ps[i] + 1;
                case "dense_rank" -> out.l[r] = dense;
                case "percent_rank" -> out.d[r] = m == 1 ? 0 : (double) ps[i] / (m - 1);
                case "cume_dist" -> out.d[r] = (double) pe[i] / m;
                case "ntile" -> {
                    if (i == 0) {
                        if (a[0].isNull(r) || a[0].l[r] < 1) throw new SqlException("ntile needs a positive argument");
                        buckets = a[0].l[r];
                    }
                    long size = m / buckets, extra = m % buckets, cut = extra * (size + 1);
                    out.l[r] = i < cut ? i / (size + 1) + 1 : extra + (i - cut) / size + 1;
                }
                default -> throw new SqlException("unknown window function " + w.fn());
            }
        }
    }
    private static void shift(WinCall w, Vec[] a, int[] order, int base, int m, Vec out) {
        int dir = w.fn().equals("lag") ? -1 : 1;
        for (int i = 0; i < m; i++) {
            int r = order[base + i];
            if (a.length > 1 && a[1].isNull(r)) { out.nul[r] = true; continue; }
            long k = a.length > 1 ? a[1].l[r] : 1;
            int step = k < 0 ? -dir : dir, from = -1;
            k = Math.abs(k);
            if (!w.ignoreNulls()) {
                if (k <= m) { long p = i + step * k; if (p >= 0 && p < m) from = order[base + (int) p]; }
            } else if (k == 0) from = r;
            else for (int p = i + step; p >= 0 && p < m; p += step) if (!a[0].isNull(order[base + p]) && --k == 0) { from = order[base + p]; break; }
            if (from >= 0) out.copyFrom(r, a[0], from);
            else if (a.length > 2) out.copyFrom(r, a[2], r);
            else out.nul[r] = true;
        }
    }
    private static void value(WinCall w, Frames f, Vec[] a, int[] order, int base, int m, Vec out) {
        int[] rg = new int[6];
        boolean last = w.fn().equals("last_value");
        for (int i = 0; i < m; i++) {
            int r = order[base + i], k = f.ranges(i, rg), found = -1;
            long want = 1;
            if (w.fn().equals("nth_value")) {
                if (a[1].isNull(r) || a[1].l[r] < 1) throw new SqlException("nth_value needs a positive argument");
                want = a[1].l[r];
            }
            search:
            for (int x = 0; x < k; x++) {
                int y = last ? k - 1 - x : x, lo = rg[2 * y], hi = rg[2 * y + 1];
                if (!w.ignoreNulls()) {
                    if (want > hi - lo) { want -= hi - lo; continue; }
                    found = order[base + (int) (last ? hi - want : lo + want - 1)];
                    break;
                }
                for (int p = 0; p < hi - lo; p++) {
                    int q = order[base + (last ? hi - 1 - p : lo + p)];
                    if (!a[0].isNull(q) && --want == 0) { found = q; break search; }
                }
            }
            if (found >= 0) out.copyFrom(r, a[0], found); else out.nul[r] = true;
        }
    }
}
