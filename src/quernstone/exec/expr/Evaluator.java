package quernstone.exec.expr;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import quernstone.exec.Settings;
import quernstone.plan.Expr;
import quernstone.type.SqlException;
import quernstone.type.Type;
import quernstone.vec.Batch;
import quernstone.vec.Vec;

/**
 * Evaluates expressions over batches. Intermediate vectors are indexed by physical row and only selected rows are computed,
 * so AND, OR, COALESCE and CASE narrow the selection before evaluating what follows. Use one instance per thread.
 */
public final class Evaluator {
    private final List<Expr> exprs;
    private final Map<Integer, Integer> index = new HashMap<>();
    private final Settings.Mode mode;
    private final IdentityHashMap<Expr.Const, Vec> consts = new IdentityHashMap<>();
    private FusedPipeline fused;
    private Batch batch;
    private int phys;

    public Evaluator(List<Expr> exprs, List<Expr.Col> input, Settings.Mode mode) {
        this(exprs, input, mode, true);
    }
    Evaluator(List<Expr> exprs, List<Expr.Col> input, Settings.Mode mode, boolean mayGenerate) {
        this.exprs = exprs;
        this.mode = mode;
        for (int i = 0; i < input.size(); i++) index.put(input.get(i).id(), i);
        if (mayGenerate && mode == Settings.Mode.GENERATED && exprs.stream().anyMatch(e -> !(e instanceof Expr.Col) && !(e instanceof Expr.Const))) {
            FusedPipeline p = new FusedPipeline(null, exprs, input, mode);
            if (p.generated()) fused = p;
        }
    }
    public boolean generated() { return fused != null; }

    private void bind(Batch b) {
        batch = b;
        phys = b.n;
        if (b.sel != null) for (int i = 0; i < b.n; i++) phys = Math.max(phys, b.sel[i] + 1);
    }
    /** One vector per expression, of length b.n, in live-row order. */
    public Vec[] eval(Batch b) {
        if (fused != null && b.n > 0) return fused.apply(b).cols;
        bind(b);
        Vec[] r = new Vec[exprs.size()];
        for (int i = 0; i < r.length; i++) {
            Vec v = vec(exprs.get(i), b.sel, b.n);
            r[i] = b.sel == null && v.capacity() == b.n && !(exprs.get(i) instanceof Expr.Const) ? v : v.take(b.sel, b.n);
        }
        return r;
    }
    /** Physical indices of the rows for which the first (BOOLEAN) expression is TRUE; their number goes to countOut[0]. */
    public int[] filter(Batch b, int[] countOut) {
        bind(b);
        int[] out = new int[b.n];
        countOut[0] = select(exprs.get(0), b.sel, b.n, out);
        return out;
    }
    /** Writes the rows where a BOOLEAN expression is TRUE; out may alias sel. */
    private int select(Expr e, int[] sel, int n, int[] out) {
        if (mode != Settings.Mode.INTERPRETED && e instanceof Expr.Call c && c.fn().equals("and")) {
            int[] cur = sel;
            for (Expr a : c.args()) {
                n = select(a, cur, n, out);
                cur = out;
                if (n == 0) return 0;
            }
            return n;
        }
        Vec v = vec(e, sel, n);
        int k = 0;
        for (int i = 0; i < n; i++) {
            int r = sel == null ? i : sel[i];
            if (v.l[r] != 0 && (v.nul == null || !v.nul[r])) out[k++] = r;
        }
        return k;
    }

    private Vec vec(Expr e, int[] sel, int n) {
        return switch (e) {
            case Expr.Col c -> {
                Integer i = index.get(c.id());
                if (i == null) throw new IllegalStateException("column " + c + " is not in the input");
                yield batch.cols[i];
            }
            case Expr.Const c -> constant(c);
            case Expr.Cast c -> mode == Settings.Mode.INTERPRETED ? rows(e, sel, n) : cast(c, sel, n);
            case Expr.Case c -> mode == Settings.Mode.INTERPRETED ? rows(e, sel, n) : caseOf(c, sel, n);
            case Expr.Call c -> mode == Settings.Mode.INTERPRETED ? rows(e, sel, n) : call(c, sel, n);
            case Expr.Subquery s -> throw new IllegalStateException("subquery left in an executable plan");
        };
    }
    private Vec constant(Expr.Const c) {
        Vec v = consts.get(c);
        if (v != null && v.capacity() >= phys) return v;
        int cap = Math.max(phys, Vec.SIZE);
        v = new Vec(c.type(), cap);
        if (c.value() == null) { v.nul = new boolean[cap]; java.util.Arrays.fill(v.nul, true); }
        else {
            v.set(0, c.value());
            if (v.l != null) java.util.Arrays.fill(v.l, v.l[0]); else if (v.d != null) java.util.Arrays.fill(v.d, v.d[0]); else java.util.Arrays.fill(v.o, v.o[0]);
        }
        consts.put(c, v);
        return v;
    }
    /** Row-at-a-time evaluation of a whole tree, with short-circuiting. */
    private Vec rows(Expr e, int[] sel, int n) {
        Vec out = new Vec(e.type(), phys);
        int[] at = new int[1];
        var ev = new java.util.function.Function<Expr, Object>() {
            public Object apply(Expr x) {
                return switch (x) {
                    case Expr.Col c -> batch.cols[index.get(c.id())].get(at[0]);
                    case Expr.Const c -> c.value();
                    case Expr.Cast c -> Scalars.cast(apply(c.arg()), c.arg().type(), c.type(), c.lenient());
                    case Expr.Case c -> {
                        for (int i = 0; i < c.whens().size(); i++) if (Boolean.TRUE.equals(apply(c.whens().get(i)))) yield apply(c.thens().get(i));
                        yield apply(c.orElse());
                    }
                    case Expr.Call c -> Scalars.call(c, this);
                    case Expr.Subquery s -> throw new IllegalStateException("subquery left in an executable plan");
                };
            }
        };
        for (int i = 0; i < n; i++) {
            at[0] = sel == null ? i : sel[i];
            out.set(at[0], ev.apply(e));
        }
        return out;
    }
    /** Calls the boxed definition of a function on already evaluated arguments. */
    private Vec boxed(String fn, Vec[] a, Type[] t, Type r, int[] sel, int n) {
        Vec out = new Vec(r, phys);
        Object[] v = new Object[a.length];
        for (int i = 0; i < n; i++) {
            int p = sel == null ? i : sel[i];
            for (int j = 0; j < v.length; j++) v[j] = a[j].get(p);
            out.set(p, Scalars.eval(fn, v, t, r));
        }
        return out;
    }

    private Vec caseOf(Expr.Case c, int[] sel, int n) {
        Vec out = new Vec(c.type(), phys);
        int[] rest = new int[n];
        for (int i = 0; i < n; i++) rest[i] = sel == null ? i : sel[i];
        int left = n;
        for (int w = 0; w < c.whens().size() && left > 0; w++) {
            Vec cond = vec(c.whens().get(w), rest, left);
            int[] hit = new int[left];
            int h = 0, k = 0;
            for (int i = 0; i < left; i++) {
                int r = rest[i];
                if (cond.l[r] != 0 && (cond.nul == null || !cond.nul[r])) hit[h++] = r; else rest[k++] = r;
            }
            left = k;
            if (h > 0) copy(out, vec(c.thens().get(w), hit, h), hit, h);
        }
        if (left > 0) copy(out, vec(c.orElse(), rest, left), rest, left);
        return out;
    }
    private static void copy(Vec out, Vec v, int[] sel, int n) {
        for (int i = 0; i < n; i++) out.copyFrom(sel[i], v, sel[i]);
    }
    private Vec cast(Expr.Cast c, int[] sel, int n) {
        Vec a = vec(c.arg(), sel, n);
        Type from = c.arg().type(), to = c.type();
        if (from.equals(to)) return a;
        Vec fast = Kernels.cast(a, from, to, sel, n, phys);
        if (fast != null) return fast;
        Vec out = new Vec(to, phys);
        for (int i = 0; i < n; i++) {
            int r = sel == null ? i : sel[i];
            out.set(r, Scalars.cast(a.get(r), from, to, c.lenient()));
        }
        return out;
    }
    private Vec call(Expr.Call c, int[] sel, int n) {
        switch (c.fn()) {
            case "and", "or": return logic(c, sel, n);
            case "coalesce", "ifnull": {
                Vec out = new Vec(c.type(), phys);
                int[] rest = new int[n];
                for (int i = 0; i < n; i++) rest[i] = sel == null ? i : sel[i];
                int left = n;
                for (Expr e : c.args()) {
                    if (left == 0) break;
                    Vec v = vec(e, rest, left);
                    int k = 0;
                    for (int i = 0; i < left; i++) {
                        int r = rest[i];
                        if (v.nul != null && v.nul[r]) rest[k++] = r; else out.copyFrom(r, v, r);
                    }
                    left = k;
                }
                for (int i = 0; i < left; i++) out.setNull(rest[i]);
                return out;
            }
            default: break;
        }
        List<Expr> args = c.args();
        Vec[] a = new Vec[args.size()];
        Type[] t = new Type[a.length];
        for (int i = 0; i < a.length; i++) { a[i] = vec(args.get(i), sel, n); t[i] = args.get(i).type(); }
        Vec out;
        try {
            out = Kernels.call(c, a, sel, n, phys);
        } catch (ArithmeticException e) {
            throw new SqlException("integer overflow in " + c.fn(), e);
        }
        return out != null ? out : boxed(c.fn(), a, t, c.type(), sel, n);
    }
    private Vec logic(Expr.Call c, int[] sel, int n) {
        boolean or = c.fn().equals("or");
        Vec out = new Vec(Type.BOOLEAN, phys);
        int[] rest = new int[n];
        for (int i = 0; i < n; i++) { rest[i] = sel == null ? i : sel[i]; out.l[rest[i]] = or ? 0 : 1; }
        int left = n;
        for (Expr e : c.args()) {
            if (left == 0) break;
            Vec v = vec(e, rest, left);
            int k = 0;
            for (int i = 0; i < left; i++) {
                int r = rest[i];
                if (v.nul != null && v.nul[r]) { out.setNull(r); rest[k++] = r; }
                else if (v.l[r] != 0 == or) { out.l[r] = or ? 1 : 0; if (out.nul != null) out.nul[r] = false; }
                else rest[k++] = r;
            }
            left = k;
        }
        return out;
    }
}
