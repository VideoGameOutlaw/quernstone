package quernstone.exec.expr;

import quernstone.plan.Expr;
import quernstone.type.Type;
import quernstone.type.Type.Kind;
import quernstone.vec.Vec;

/** Typed loops for the common functions. A null result means there is no loop and the boxed definition must be used. */
public final class Kernels {
    public static final long[] POW10 = new long[19];
    static { POW10[0] = 1; for (int i = 1; i < 19; i++) POW10[i] = POW10[i - 1] * 10; }
    private Kernels() { }

    /** NULL flags of a strict binary function, or null when neither input has any. */
    private static boolean[] nulls(Vec a, Vec b, int[] sel, int n, int phys) {
        boolean[] x = a.nul, y = b == null ? null : b.nul;
        if (x == null && y == null) return null;
        boolean[] r = new boolean[phys];
        for (int i = 0; i < n; i++) {
            int p = sel == null ? i : sel[i];
            r[p] = x != null && x[p] || y != null && y[p];
        }
        return r;
    }
    static Vec call(Expr.Call c, Vec[] a, int[] sel, int n, int phys) {
        String fn = c.fn();
        switch (fn) {
            case "is_null", "is_not_null": {
                Vec r = new Vec(Type.BOOLEAN, phys);
                boolean[] u = a[0].nul;
                long yes = fn.equals("is_null") ? 1 : 0;
                for (int i = 0; i < n; i++) { int p = sel == null ? i : sel[i]; r.l[p] = u != null && u[p] ? yes : 1 - yes; }
                return r;
            }
            case "is_not_distinct", "is_distinct": {
                Vec r = new Vec(Type.BOOLEAN, phys);
                boolean same = fn.equals("is_not_distinct");
                for (int i = 0; i < n; i++) { int p = sel == null ? i : sel[i]; r.l[p] = Values.equal(a[0], p, a[1], p) == same ? 1 : 0; }
                return r;
            }
            case "is_true", "is_false": {
                Vec r = new Vec(Type.BOOLEAN, phys);
                long want = fn.equals("is_true") ? 1 : 0;
                for (int i = 0; i < n; i++) { int p = sel == null ? i : sel[i]; r.l[p] = !a[0].isNull(p) && a[0].l[p] == want ? 1 : 0; }
                return r;
            }
            case "not": {
                Vec r = new Vec(Type.BOOLEAN, phys);
                for (int i = 0; i < n; i++) { int p = sel == null ? i : sel[i]; r.l[p] = 1 - (a[0].l[p] & 1); }
                r.nul = nulls(a[0], null, sel, n, phys);
                return r;
            }
            case "=", "<>", "<", "<=", ">", ">=": return compare(fn, a[0], a[1], sel, n, phys);
            case "+", "-", "*", "/", "%":
                if (a[0].l != null && a[1].l != null && c.type().isInt()) return longs(fn, a[0], a[1], c.type(), sel, n, phys);
                if (a[0].d != null && a[1].d != null) return doubles(fn, a[0], a[1], sel, n, phys);
                if (a[0].l != null && a[1].l != null && c.type().isDecimal() && c.type().p() <= 18 && a[0].type.isDecimal() && a[1].type.isDecimal() && !fn.equals("/") && !fn.equals("%"))
                    return decimals(fn, a[0], a[1], c.type(), sel, n, phys);
                return null;
            case "neg": {
                if (a[0].type.isInt()) {
                    Vec r = new Vec(c.type(), phys);
                    r.nul = nulls(a[0], null, sel, n, phys);
                    for (int i = 0; i < n; i++) { int p = sel == null ? i : sel[i]; if (r.nul == null || !r.nul[p]) r.l[p] = Math.negateExact(a[0].l[p]); }
                    return r;
                }
                if (a[0].d == null) return null;
                Vec r = new Vec(c.type(), phys);
                r.nul = nulls(a[0], null, sel, n, phys);
                for (int i = 0; i < n; i++) { int p = sel == null ? i : sel[i]; r.d[p] = -a[0].d[p]; }
                return r;
            }
            case "in": return in(a, sel, n, phys);
            case "like": return a.length == 2 && c.args().get(1) instanceof Expr.Const k && k.value() != null ? like(a[0], (String) k.value(), sel, n, phys) : null;
            default: return null;
        }
    }
    private static Vec in(Vec[] a, int[] sel, int n, int phys) {
        if (a.length == 1) return null;
        Vec r = new Vec(Type.BOOLEAN, phys);
        for (int i = 0; i < n; i++) {
            int p = sel == null ? i : sel[i];
            if (a[0].isNull(p)) { r.setNull(p); continue; }
            boolean hit = false, unknown = false;
            for (int j = 1; j < a.length && !hit; j++) if (a[j].isNull(p)) unknown = true; else hit = Values.equal(a[0], p, a[j], p);
            if (hit) r.l[p] = 1; else if (unknown) r.setNull(p);
        }
        return r;
    }
    private static Vec like(Vec a, String pat, int[] sel, int n, int phys) {
        Vec r = new Vec(Type.BOOLEAN, phys);
        r.nul = nulls(a, null, sel, n, phys);
        LikePattern like = new LikePattern(pat);
        for (int i = 0; i < n; i++) {
            int p = sel == null ? i : sel[i];
            if (r.nul != null && r.nul[p]) continue;
            r.l[p] = like.test((String) a.o[p]) ? 1 : 0;
        }
        return r;
    }
    private static Vec compare(String fn, Vec a, Vec b, int[] sel, int n, int phys) {
        Vec r = new Vec(Type.BOOLEAN, phys);
        r.nul = nulls(a, b, sel, n, phys);
        long[] out = r.l;
        // A comparison is true for the results -1, 0, 1 according to these three flags.
        long lt = fn.equals("<") || fn.equals("<=") || fn.equals("<>") ? 1 : 0, eq = fn.endsWith("=") ? 1 : 0, gt = fn.equals(">") || fn.equals(">=") || fn.equals("<>") ? 1 : 0;
        if (a.l != null) {
            long[] x = a.l, y = b.l;
            if (sel == null) for (int p = 0; p < n; p++) out[p] = x[p] < y[p] ? lt : x[p] == y[p] ? eq : gt;
            else for (int i = 0; i < n; i++) { int p = sel[i]; out[p] = x[p] < y[p] ? lt : x[p] == y[p] ? eq : gt; }
        } else if (a.d != null) {
            double[] x = a.d, y = b.d;
            for (int i = 0; i < n; i++) {
                int p = sel == null ? i : sel[i];
                int s = Values.compareDoubles(x[p], y[p]);
                out[p] = s < 0 ? lt : s == 0 ? eq : gt;
            }
        } else {
            boolean equality = lt == gt && a.type.kind() == Kind.VARCHAR;
            for (int i = 0; i < n; i++) {
                int p = sel == null ? i : sel[i];
                if (r.nul != null && r.nul[p]) continue;
                int s = equality ? a.o[p].equals(b.o[p]) ? 0 : 1 : Values.compare(a, p, b, p);
                out[p] = s < 0 ? lt : s == 0 ? eq : gt;
            }
        }
        return r;
    }
    private static Vec longs(String fn, Vec a, Vec b, Type t, int[] sel, int n, int phys) {
        Vec r = new Vec(t, phys);
        r.nul = nulls(a, b, sel, n, phys);
        long[] x = a.l, y = b.l, out = r.l;
        boolean[] u = r.nul;
        switch (fn.charAt(0)) {
            case '+' -> { for (int i = 0; i < n; i++) { int p = sel == null ? i : sel[i]; if (u == null || !u[p]) out[p] = Math.addExact(x[p], y[p]); } }
            case '-' -> { for (int i = 0; i < n; i++) { int p = sel == null ? i : sel[i]; if (u == null || !u[p]) out[p] = Math.subtractExact(x[p], y[p]); } }
            case '*' -> { for (int i = 0; i < n; i++) { int p = sel == null ? i : sel[i]; if (u == null || !u[p]) out[p] = Math.multiplyExact(x[p], y[p]); } }
            default -> {
                boolean div = fn.equals("/");
                for (int i = 0; i < n; i++) {
                    int p = sel == null ? i : sel[i];
                    if (u != null && u[p]) continue;
                    if (y[p] == 0) { r.setNull(p); u = r.nul; }
                    else out[p] = div ? Math.divideExact(x[p], y[p]) : y[p] == -1 ? 0 : x[p] % y[p];
                }
            }
        }
        return r;
    }
    private static Vec doubles(String fn, Vec a, Vec b, int[] sel, int n, int phys) {
        Vec r = new Vec(Type.DOUBLE, phys);
        r.nul = nulls(a, b, sel, n, phys);
        double[] x = a.d, y = b.d, out = r.d;
        switch (fn.charAt(0)) {
            case '+' -> { for (int i = 0; i < n; i++) { int p = sel == null ? i : sel[i]; out[p] = x[p] + y[p]; } }
            case '-' -> { for (int i = 0; i < n; i++) { int p = sel == null ? i : sel[i]; out[p] = x[p] - y[p]; } }
            case '*' -> { for (int i = 0; i < n; i++) { int p = sel == null ? i : sel[i]; out[p] = x[p] * y[p]; } }
            default -> {
                boolean div = fn.equals("/");
                for (int i = 0; i < n; i++) {
                    int p = sel == null ? i : sel[i];
                    if (r.nul != null && r.nul[p]) continue;
                    if (y[p] == 0) r.setNull(p); else out[p] = div ? x[p] / y[p] : x[p] % y[p];
                }
            }
        }
        return r;
    }
    private static Vec decimals(String fn, Vec a, Vec b, Type t, int[] sel, int n, int phys) {
        Vec r = new Vec(t, phys);
        r.nul = nulls(a, b, sel, n, phys);
        long[] x = a.l, y = b.l, out = r.l;
        long fx = fn.equals("*") ? 1 : POW10[t.s() - a.type.s()], fy = fn.equals("*") ? 1 : POW10[t.s() - b.type.s()];
        for (int i = 0; i < n; i++) {
            int p = sel == null ? i : sel[i];
            if (r.nul != null && r.nul[p]) continue;
            out[p] = switch (fn.charAt(0)) { case '+' -> x[p] * fx + y[p] * fy; case '-' -> x[p] * fx - y[p] * fy; default -> x[p] * y[p]; };
        }
        return r;
    }
    static Vec cast(Vec a, Type from, Type to, int[] sel, int n, int phys) {
        boolean intFrom = from.isInt() || from.kind() == Kind.BOOLEAN;
        if (intFrom && to.kind() == Kind.BIGINT) return Vec.ofLongs(to, a.l, a.nul);
        if (intFrom && to.kind() == Kind.DOUBLE) {
            Vec r = new Vec(to, phys);
            for (int i = 0; i < n; i++) { int p = sel == null ? i : sel[i]; r.d[p] = a.l[p]; }
            r.nul = a.nul;
            return r;
        }
        if (a.l != null && from.isDecimal() && to.kind() == Kind.DOUBLE) {
            Vec r = new Vec(to, phys);
            for (int i = 0; i < n; i++) { int p = sel == null ? i : sel[i]; r.d[p] = decimalToDouble(a.l[p], from.s()); }
            r.nul = a.nul;
            return r;
        }
        if (from.kind() == Kind.DOUBLE && to.kind() == Kind.BIGINT) {
            for (int i = 0; i < n; i++) { int p = sel == null ? i : sel[i]; if ((a.nul == null || !a.nul[p]) && !(Math.abs(a.d[p]) < 0x1p62)) return null; }
            Vec r = new Vec(to, phys);
            for (int i = 0; i < n; i++) { int p = sel == null ? i : sel[i]; r.l[p] = (long) a.d[p]; }
            r.nul = a.nul;
            return r;
        }
        if (a.l != null && (from.isDecimal() || intFrom) && to.isDecimal() && to.p() <= 18 && to.s() >= from.s()) {
            long f = POW10[to.s() - from.s()], max = POW10[to.p()] / f;
            for (int i = 0; i < n; i++) { int p = sel == null ? i : sel[i]; if ((a.nul == null || !a.nul[p]) && (a.l[p] >= max || a.l[p] <= -max)) return null; }
            Vec r = new Vec(to, phys);
            for (int i = 0; i < n; i++) { int p = sel == null ? i : sel[i]; r.l[p] = a.l[p] * f; }
            r.nul = a.nul;
            return r;
        }
        return null;
    }
    /** Correctly rounded: both operands are exact doubles below 2^53, otherwise BigDecimal decides. */
    public static double decimalToDouble(long v, int scale) {
        if (Math.abs(v) < 1L << 53 && scale <= 15) return v / (double) POW10[scale];
        return java.math.BigDecimal.valueOf(v, scale).doubleValue();
    }
}
