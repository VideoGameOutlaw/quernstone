package quernstone.exec.op;

import java.util.ArrayList;
import java.util.List;
import quernstone.exec.expr.Evaluator;
import quernstone.plan.Expr;
import quernstone.plan.Expr.Call;
import quernstone.plan.Expr.Col;
import quernstone.plan.Expr.SortKey;
import quernstone.plan.Rel;
import quernstone.plan.Rel.JoinKind;
import quernstone.type.SqlException;
import quernstone.type.Type;
import quernstone.vec.Batch;
import quernstone.vec.Vec;

/** Keeps, for each left row, the closest right row by one inequality among those with equal keys. */
final class AsofJoin {
    private final JoinOp op;
    private final Op left, right;
    private final JoinSpec spec;
    private final boolean outer;
    private Expr leftValue, rightValue;
    private String cmp;
    private final List<Expr> extra = new ArrayList<>();
    private final List<Col> pairCols;

    AsofJoin(JoinOp op, Rel.Join j, Op left, Op right, JoinSpec spec) {
        this.op = op;
        this.left = left;
        this.right = right;
        this.spec = spec;
        outer = j.kind() == JoinKind.ASOF_LEFT;
        for (Expr e : spec.residual) {
            if (cmp == null && e instanceof Call c && List.of("<", "<=", ">", ">=").contains(c.fn())) {
                Expr a = c.args().get(0), b = c.args().get(1);
                if (left.out.containsAll(a.cols()) && right.out.containsAll(b.cols())) { leftValue = a; rightValue = b; cmp = c.fn(); continue; }
                if (right.out.containsAll(a.cols()) && left.out.containsAll(b.cols())) {
                    leftValue = b;
                    rightValue = a;
                    cmp = switch (c.fn()) { case "<" -> ">"; case "<=" -> ">="; case ">" -> "<"; default -> "<="; };
                    continue;
                }
            }
            extra.add(e);
        }
        if (cmp == null) throw new SqlException("ASOF JOIN needs one inequality between the two sides");
        pairCols = new ArrayList<>(left.out);
        pairCols.addAll(right.out);
    }
    void run(Ctx cx, Sink sink) {
        int pay = right.out.size(), nk = spec.rightKeys.size();
        var exprs = new ArrayList<>(spec.rightKeys);
        exprs.add(rightValue);
        Type[] types = new Type[pay + nk + 1];
        for (int i = 0; i < types.length; i++) types[i] = i < pay ? right.out.get(i).type() : exprs.get(i - pay).type();
        Rows rows = new Rows(types);
        var c = new Collect(op);
        Ctx.run(right, cx, c);
        var ev = new Evaluator(exprs, right.out, cx.settings.mode);
        boolean[] strict = java.util.Arrays.copyOf(spec.strict, nk + 1);
        strict[nk] = true;
        for (Batch b : c.batches()) {
            Vec[] v = java.util.Arrays.copyOf(b.cols, types.length);
            Vec[] k = ev.eval(b);
            System.arraycopy(k, 0, v, pay, k.length);
            int[] sel = new int[b.n];
            int n = 0;
            for (int i = 0; i < b.n; i++) if (!Keys.anyNull(k, strict, i)) sel[n++] = i;
            rows.append(new Batch(v, n, sel));
        }
        Vec[] keys = java.util.Arrays.copyOfRange(rows.v, pay, pay + nk), value = {rows.v[pay + nk]};
        var groups = new GroupTable(java.util.Arrays.copyOfRange(types, pay, pay + nk));
        long[] h = Keys.hashes(keys, rows.n);
        int[] group = new int[rows.n];
        for (int i = 0; i < rows.n; i++) group[i] = groups.findOrAdd(keys, i, h[i]);
        SortKey[] asc = {new SortKey(rightValue, false, false)};
        int[] order = Keys.sortedIndex(cx, rows.n, (a, b) -> group[a] != group[b] ? Integer.compare(group[a], group[b]) : Keys.compare(value, a, value, b, asc));
        int[] start = new int[groups.size() + 1];
        for (int i = 0; i < rows.n; i++) start[group[i] + 1]++;
        for (int g = 0; g < groups.size(); g++) start[g + 1] += start[g];
        var leftExprs = new ArrayList<>(spec.leftKeys);
        leftExprs.add(leftValue);
        boolean below = cmp.startsWith(">"), orEqual = cmp.endsWith("=");
        final class State {
            final Evaluator ev = new Evaluator(leftExprs, left.out, cx.settings.mode);
            final Evaluator pred = extra.isEmpty() ? null : new Evaluator(List.of(Expr.and(extra)), pairCols, cx.settings.mode);
        }
        Ctx.run(left, cx, new StreamSink<State>(op, sink) {
            State newState() { return new State(); }
            void consume(State s, Object d, Batch raw) {
                Batch b = raw.dense();
                Vec[] k = s.ev.eval(b), gk = java.util.Arrays.copyOf(k, nk), val = {k[nk]};
                long[] gh = Keys.hashes(gk, b.n);
                int[] sel = new int[b.n], match = new int[b.n], miss = new int[b.n];
                int n = 0, m = 0;
                for (int i = 0; i < b.n; i++) {
                    int r = -1;
                    if (!Keys.anyNull(k, strict, i)) {
                        int g = groups.find(gk, i, gh[i]);
                        if (g >= 0) r = search(s, b, i, val, start[g], start[g + 1]);
                    }
                    if (r >= 0) { sel[n] = i; match[n++] = r; } else miss[m++] = i;
                }
                int lc = left.out.size();
                Vec[] c = new Vec[op.out.size()];
                for (int x = 0; x < c.length; x++) c[x] = x < lc ? b.cols[x].take(sel, n) : rows.v[x - lc].take(match, n);
                op.emit(down, d, new Batch(c, n));
                if (!outer || m == 0) return;
                c = new Vec[op.out.size()];
                for (int x = 0; x < c.length; x++) c[x] = x < lc ? b.cols[x].take(miss, m) : Rows.nulls(op.out.get(x).type(), m);
                op.emit(down, d, new Batch(c, m));
            }
            /** The first position in lo..hi whose value is > (or >=, when orMore) the left value. */
            private int bound(Vec[] val, int i, int lo, int hi, boolean orMore) {
                while (lo < hi) {
                    int mid = (lo + hi) >>> 1, x = Keys.compare(value, order[mid], val, i, asc);
                    if (x > 0 || orMore && x == 0) hi = mid; else lo = mid + 1;
                }
                return lo;
            }
            private int search(State s, Batch b, int i, Vec[] val, int lo, int hi) {
                int p = below ? bound(val, i, lo, hi, !orEqual) - 1 : bound(val, i, lo, hi, orEqual);
                for (; p >= lo && p < hi; p += below ? -1 : 1) if (s.pred == null || passes(s, b, i, order[p])) return order[p];
                return -1;
            }
            private boolean passes(State s, Batch b, int i, int r) {
                Vec[] c = new Vec[pairCols.size()];
                int lc = left.out.size();
                for (int x = 0; x < c.length; x++) c[x] = x < lc ? b.cols[x].take(new int[] {i}, 1) : rows.v[x - lc].take(new int[] {r}, 1);
                int[] n = new int[1];
                s.pred.filter(new Batch(c, 1), n);
                return n[0] == 1;
            }
        });
    }
}
