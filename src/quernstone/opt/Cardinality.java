package quernstone.opt;

import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import quernstone.db.TableStats;
import quernstone.db.TableStats.ColStats;
import quernstone.plan.Expr;
import quernstone.plan.Expr.*;
import quernstone.plan.Rel;
import quernstone.plan.Rel.*;
import quernstone.type.Type;

/** Row-count estimates from distinct counts, null fractions and equi-depth histograms. */
public final class Cardinality {
    private record Info(double ndv, double nulls, double[] hist) { }

    private final Map<Rel, Double> rows = new IdentityHashMap<>();
    private final Map<Col, Info> info = new HashMap<>();
    private final Map<Integer, Double> recursive = new HashMap<>();

    public Map<Rel, Double> all() { return rows; }

    public double rows(Rel r) {
        Double d = rows.get(r);
        if (d == null) {
            d = Math.max(0, compute(r));
            rows.put(r, d);
        }
        return d;
    }
    double ndv(Expr e, double in) {
        if (e instanceof Const) return 1;
        if (e instanceof Cast c) return ndv(c.arg(), in);
        if (e instanceof Col c) return Math.max(1, info.get(c) instanceof Info i ? Math.min(i.ndv, in) : Math.min(in, 1000));
        double n = 1;
        if (e.type().kind() == Type.Kind.BOOLEAN) return 2;
        for (Col c : e.cols()) n *= ndv(c, in);
        return e.cols().isEmpty() ? 1 : Math.max(1, Math.min(n, in));
    }

    private double compute(Rel r) {
        return switch (r) {
            case Scan s -> {
                TableStats st = s.table().stats();
                for (int i = 0; i < s.idx().length; i++) {
                    ColStats c = s.idx()[i] < 0 ? new ColStats(st.rows(), 0, null) : st.cols().get(s.idx()[i]);
                    info.put(s.cols().get(i), new Info(Math.max(1, c.ndv()), c.nullFraction(), c.histogram()));
                }
                yield st.rows() * selectivity(s.filter(), st.rows());
            }
            case Values v -> v.rows().size();
            case Filter f -> { double n = rows(f.in()); yield n * selectivity(f.pred(), n); }
            case Project p -> {
                double n = rows(p.in());
                for (int i = 0; i < p.cols().size(); i++) define(p.cols().get(i), p.exprs().get(i), n);
                yield n;
            }
            case Join j -> joinRows(j, rows(j.left()), rows(j.right()));
            case Aggregate a -> {
                double n = rows(a.in()), g = 1;
                for (int i = 0; i < a.keys().size(); i++) {
                    define(a.keys().get(i), a.keyExprs().get(i), n);
                    g *= ndv(a.keyExprs().get(i), n);
                }
                yield a.keys().isEmpty() ? 1 : Math.min(n, g);
            }
            case Window w -> rows(w.in());
            case Sort s -> rows(s.in());
            case Limit l -> { double n = Math.max(0, rows(l.in()) - l.offset()); yield l.count() < 0 ? n : Math.min(n, l.count()); }
            case SetOp s -> {
                double a = rows(s.left()), b = rows(s.right());
                for (int i = 0; i < s.cols().size(); i++) define(s.cols().get(i), s.left().out().get(i), a + b);
                yield switch (s.kind()) { case UNION_ALL -> a + b; case INTERSECT, INTERSECT_ALL -> Math.min(a, b) / 2; default -> a / 2; };
            }
            case Unnest u -> rows(u.in()) * 4;
            case Shared s -> {
                double n = rows(s.def().plan);
                for (int i = 0; i < s.cols().size(); i++) define(s.cols().get(i), s.def().plan.out().get(i), n);
                yield n;
            }
            case Recursive x -> {
                double b = rows(x.base());
                recursive.put(x.id(), b);
                rows(x.step());
                yield b * 10;
            }
            case RecursiveRef x -> recursive.getOrDefault(x.id(), 100.0);
        };
    }
    private void define(Col c, Expr e, double n) {
        if (e instanceof Cast k && k.arg() instanceof Col) e = k.arg();
        if (e instanceof Col k) {
            if (info.get(k) instanceof Info i) info.put(c, i);
        } else {
            info.put(c, new Info(ndv(e, n), 0, null));
        }
    }
    private double joinRows(Join j, double l, double r) {
        double inner = l * r * joinSelectivity(j.on(), l, r);
        return switch (j.kind()) {
            case INNER -> inner;
            case LEFT -> Math.max(l, inner);
            case FULL -> Math.max(Math.max(l, r), inner);
            case SEMI -> l * semi(j, l, r);
            case ANTI -> l * Math.max(0.05, 1 - semi(j, l, r));
            case ASOF -> l * 0.9;
            default -> l;
        };
    }
    private double semi(Join j, double l, double r) {
        double s = 1;
        Set<Col> left = new HashSet<>(j.left().out());
        for (Expr e : Expr.conjuncts(j.on())) {
            if (e instanceof Call c && (c.fn().equals("=") || c.fn().equals("is_not_distinct"))) {
                boolean first = left.containsAll(c.args().get(0).cols());
                Expr a = c.args().get(first ? 0 : 1), b = c.args().get(first ? 1 : 0);
                s = Math.min(s, Math.min(1, ndv(b, r) / ndv(a, l)));
            } else {
                s *= selectivity(e, r);
            }
        }
        return r < 0.5 ? 0.01 : s;
    }
    double joinSelectivity(Expr on, double l, double r) {
        double s = 1;
        for (Expr e : Expr.conjuncts(on)) s *= selectivity(e, Math.max(l, r));
        return s;
    }

    /** The fraction of n rows on which e is TRUE. */
    double selectivity(Expr e, double n) {
        if (e instanceof Const c) return Boolean.TRUE.equals(c.value()) ? 1 : 0;
        if (e instanceof Col) return 0.5;
        if (!(e instanceof Call c)) return 0.33;
        List<Expr> a = c.args();
        switch (c.fn()) {
            case "and" -> {
                double[] s = a.stream().mapToDouble(x -> selectivity(x, n)).sorted().toArray();
                double p = 1, w = 1;
                for (double x : s) { p *= Math.pow(x, w); w /= 2; }
                return p;
            }
            case "or" -> {
                double p = 1;
                for (Expr x : a) p *= 1 - selectivity(x, n);
                return 1 - p;
            }
            case "not" -> { return Math.max(0, 1 - selectivity(a.get(0), n)); }
            case "is_null" -> { return a.get(0) instanceof Col k && info.get(k) instanceof Info i ? i.nulls : 0.05; }
            case "=", "is_not_distinct" -> { return equal(a.get(0), a.get(1), n); }
            case "<>" -> { return 1 - equal(a.get(0), a.get(1), n); }
            case "<", "<=", ">", ">=" -> { return range(c); }
            case "like" -> { return 0.1; }
            default -> { return 0.33; }
        }
    }
    /** One over the distinct count, or the share of histogram buckets a frequent constant fills. */
    private double equal(Expr x, Expr y, double n) {
        double even = 1 / Math.max(1, Math.max(ndv(x, n), ndv(y, n)));
        if (x instanceof Const) { Expr t = x; x = y; y = t; }
        if (x instanceof Cast k) x = k.arg();
        if (!(x instanceof Col k) || !(y instanceof Const v) || !(v.value() instanceof Number num) || !(info.get(k) instanceof Info i) || i.hist == null || i.hist.length < 3) return even;
        int hits = 0;
        for (double b : i.hist) if (b == num.doubleValue()) hits++;
        return hits < 2 ? even : Math.max(even, (hits - 1.0) / (i.hist.length - 1));
    }
    private double range(Call c) {
        Expr x = c.args().get(0), y = c.args().get(1);
        boolean less = c.fn().startsWith("<");
        if (x instanceof Const) { Expr t = x; x = y; y = t; less = !less; }
        if (x instanceof Cast k) x = k.arg();
        if (!(x instanceof Col k) || !(y instanceof Const v) || !(info.get(k) instanceof Info i) || i.hist == null || i.hist.length < 2) return 0.33;
        double q;
        if (v.value() instanceof Number num) q = num.doubleValue(); else return 0.33;
        double[] h = i.hist;
        int b = h.length - 1;
        double below;
        if (q <= h[0]) below = 0;
        else if (q >= h[b]) below = 1;
        else {
            int p = 0;
            while (h[p + 1] < q) p++;
            double w = h[p + 1] - h[p];
            below = (p + (w > 0 ? (q - h[p]) / w : 1)) / b;
        }
        return Math.max(0.0005, (less ? below : 1 - below) * (1 - i.nulls));
    }
}
