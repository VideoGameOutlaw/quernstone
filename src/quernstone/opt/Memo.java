package quernstone.opt;

import static quernstone.opt.RelUtil.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import quernstone.exec.Settings;
import quernstone.plan.Expr;
import quernstone.plan.Expr.*;
import quernstone.plan.Ids;
import quernstone.plan.Rel;
import quernstone.plan.Rel.*;
import quernstone.type.Type;

/**
 * A Cascades-style memo. A group holds logically equal expressions and the cheapest implementation found for them.
 * Outside join regions a group is found by structural equality of its plan; inside a region it is a set of relations whose
 * expressions are the csg-cmp pairs DPhyp seeds. Exploration rules add expressions, implementation rules cost them.
 */
final class Memo {
    /** A costed plan. */
    record Winner(Rel plan, double cost) { }
    /** One logical join of two groups. */
    private record Expression(long left, long right) { }
    private static final class Group {
        final List<Expression> expressions = new ArrayList<>();
        Winner winner;
        double rows;
    }

    private final Settings settings;
    private final List<String> trace;
    final Cardinality card = new Cardinality();
    private final Map<Rel, Winner> groups = new HashMap<>();

    Memo(Settings s, List<String> trace) { this.settings = s; this.trace = trace; }

    private boolean on(String rule) { return !settings.disabledRules.contains(rule); }

    Winner optimize(Rel r) {
        Winner w = groups.get(r);
        if (w != null) return w;
        w = implement(r);
        if (on("cascades")) {
            for (Rel alt : explore(r)) {
                Winner a = implement(alt);
                if (a.cost < w.cost * 0.95) {
                    trace.add("cascades: chose an alternative for " + r.getClass().getSimpleName() + ", cost " + Math.round(w.cost) + " -> " + Math.round(a.cost));
                    w = a;
                }
            }
        }
        groups.put(r, w);
        return w;
    }
    private Winner implement(Rel r) {
        if (r instanceof Join j && j.kind() == JoinKind.INNER) return region(j);
        double c = 0;
        var in = new ArrayList<Rel>();
        for (Rel i : r.inputs()) {
            Winner w = optimize(i);
            in.add(w.plan);
            c += w.cost;
        }
        Rel n = in.isEmpty() ? r : r.withInputs(in);
        return new Winner(n, c + local(n));
    }

    /** Cost of one operator, in units of roughly one row touched by a vectorised primitive. */
    private double local(Rel r) {
        double out = card.rows(r);
        return switch (r) {
            case Scan s -> s.table().stats().rows() * (0.2 + 0.1 * s.cols().size());
            case Filter f -> card.rows(f.in()) * 0.3;
            case Project p -> out * 0.1 * p.exprs().stream().filter(e -> !(e instanceof Col)).count();
            case Join j -> joinCost(j, card.rows(j.left()), card.rows(j.right()), out);
            case Aggregate a -> card.rows(a.in()) * (a.keys().isEmpty() ? 0.5 : 2) + out * 2;
            case Window w -> sortCost(card.rows(w.in())) * 2;
            case Sort s -> sortCost(out);
            case Shared s -> out * 0.2;
            default -> out * 0.5;
        };
    }
    private static double sortCost(double n) { return n * Math.max(1, Math.log(n + 2)) * 0.6; }
    /** Implementation choice: hash join when some conjunct equates the two sides, nested loops otherwise. */
    private double joinCost(Join j, double l, double r, double out) {
        Set<Col> lc = set(j.left().out()), rc = set(j.right().out());
        boolean hash = false;
        for (Expr e : Expr.conjuncts(j.on())) hash |= equi(e, lc, rc);
        return hash ? r * 2 + Math.max(0, r - 50_000) * 2 + l + out * 0.5 : r * 0.5 + l * r * 0.3 + out * 0.5;
    }
    private static boolean equi(Expr e, Set<Col> l, Set<Col> r) {
        if (!(e instanceof Call c) || !c.fn().equals("=") && !c.fn().equals("is_not_distinct")) return false;
        Expr a = c.args().get(0), b = c.args().get(1);
        return !a.cols().isEmpty() && !b.cols().isEmpty() && (within(a, l) && within(b, r) || within(a, r) && within(b, l));
    }

    private Winner region(Join root) {
        var leaves = new ArrayList<Rel>();
        var preds = new ArrayList<Expr>();
        JoinOrder.collect(root, leaves, preds);
        boolean fixed = preds.stream().anyMatch(RelUtil::pinned);
        if (fixed || !on("join_ordering") || leaves.size() > 62) return syntactic(root, fixed);
        JoinOrder.absorb(leaves, preds);
        var base = new ArrayList<Winner>();
        var plans = new ArrayList<Rel>();
        for (Rel l : leaves) {
            Winner w = optimize(l);
            base.add(w);
            plans.add(w.plan);
            card.rows(w.plan);
        }
        var graph = new JoinOrder(plans, preds);
        var memo = new LinkedHashMap<Long, Group>();
        for (int i = 0; i < plans.size(); i++) {
            Group g = new Group();
            g.winner = base.get(i);
            g.rows = card.rows(g.winner.plan);
            memo.put(1L << i, g);
        }
        long all = (1L << plans.size()) - 1;
        boolean done = plans.size() <= 12 && graph.enumerate(memo::containsKey, (a, b) -> {
            Group g = memo.computeIfAbsent(a | b, k -> new Group());
            g.expressions.add(new Expression(a, b));
            if (on("cascades")) g.expressions.add(new Expression(b, a));
        });
        if (done && memo.containsKey(all)) {
            if (plans.size() > 2) trace.add("join_ordering: " + plans.size() + " relations, " + memo.size() + " groups");
            solve(memo, graph, all);
            return memo.get(all).winner;
        }
        return greedy(graph, base);
    }
    /** Top-down search for the cheapest implementation of a group of relations. */
    private void solve(Map<Long, Group> memo, JoinOrder graph, long key) {
        Group g = memo.get(key);
        if (g.winner != null) return;
        g.rows = -1;
        for (Expression e : g.expressions) {
            if (!memo.containsKey(e.left) || !memo.containsKey(e.right)) continue;
            solve(memo, graph, e.left);
            solve(memo, graph, e.right);
            Group l = memo.get(e.left), r = memo.get(e.right);
            if (g.rows < 0) g.rows = setRows(memo, graph, key);
            Winner w = combine(l.winner, r.winner, l.rows, r.rows, g.rows, graph.between(e.left, e.right));
            if (g.winner == null || w.cost < g.winner.cost) g.winner = w;
        }
        card.all().put(g.winner.plan, g.rows);
    }
    private Winner combine(Winner l, Winner r, double lr, double rr, double out, List<Expr> on) {
        Join j = join(JoinKind.INNER, l.plan, r.plan, Expr.and(on));
        return new Winner(j, l.cost + r.cost + joinCost(j, lr, rr, out));
    }
    /** Rows of a relation set, independent of the join tree. Equalities implied by others are not counted twice. */
    private double setRows(Map<Long, Group> memo, JoinOrder graph, long key) {
        double n = 1;
        for (long m = key; m != 0; m &= m - 1) n *= memo.get(m & -m).rows;
        var same = new HashMap<Col, Col>();
        for (JoinOrder.Pred p : graph.preds) {
            if ((p.rels() & ~key) != 0 || Long.bitCount(p.rels()) < 2) continue;
            if (p.e() instanceof Call c && c.fn().equals("=") && c.args().get(0) instanceof Col a && c.args().get(1) instanceof Col b) {
                Col x = find(same, a), y = find(same, b);
                if (x.equals(y)) continue;
                same.put(x, y);
            }
            n *= card.selectivity(p.e(), 1e18);
        }
        return n;
    }
    private static Col find(Map<Col, Col> m, Col c) {
        while (m.get(c) instanceof Col p) c = p;
        return c;
    }
    private Winner greedy(JoinOrder graph, List<Winner> base) {
        var parts = new LinkedHashMap<Long, Winner>();
        for (int i = 0; i < base.size(); i++) parts.put(1L << i, base.get(i));
        while (parts.size() > 1) {
            var keys = List.copyOf(parts.keySet());
            double best = Double.MAX_VALUE;
            long ba = 0, bb = 0;
            Winner bw = null;
            for (long a : keys) {
                for (long b : keys) {
                    if (a == b) continue;
                    var preds = graph.between(a, b);
                    Join j = join(JoinKind.INNER, parts.get(a).plan, parts.get(b).plan, Expr.and(preds));
                    double out = card.rows(j) * (preds.isEmpty() ? 1e6 : 1) + card.rows(j.right()) * 1e-3;
                    if (out < best) {
                        best = out;
                        ba = a;
                        bb = b;
                        bw = combine(parts.get(a), parts.get(b), card.rows(j.left()), card.rows(j.right()), card.rows(j), preds);
                    }
                }
            }
            parts.remove(ba);
            parts.remove(bb);
            parts.put(ba | bb, bw);
        }
        return parts.values().iterator().next();
    }
    /** Keeps the written tree; the only choice left is which side to build the hash table on. */
    private Winner syntactic(Join j, boolean fixed) {
        Winner l = optimize(j.left()), r = optimize(j.right());
        double lr = card.rows(l.plan), rr = card.rows(r.plan);
        Join a = join(JoinKind.INNER, l.plan, r.plan, j.on());
        double out = card.rows(a);
        Winner w = new Winner(a, l.cost + r.cost + joinCost(a, lr, rr, out));
        if (on("cascades") && !fixed) {
            Join b = join(JoinKind.INNER, r.plan, l.plan, j.on());
            double c = l.cost + r.cost + joinCost(b, rr, lr, out);
            if (c < w.cost) return new Winner(b, c);
        }
        return w;
    }

    /** Exploration rules: other logical plans for the same rows. */
    private List<Rel> explore(Rel r) {
        var alts = new ArrayList<Rel>();
        if (r instanceof Aggregate a && on("eager_aggregation")) eager(a, alts);
        if (r instanceof Join j && j.kind() == JoinKind.SEMI && on("semi_to_inner")) semiToInner(j, alts);
        return alts;
    }
    /** SEMI over plain equalities is an inner join with the distinct keys of the right side. */
    private void semiToInner(Join j, List<Rel> alts) {
        Set<Col> lc = set(j.left().out()), rc = set(j.right().out());
        var keys = new ArrayList<Col>();
        var exprs = new ArrayList<Expr>();
        var on = new ArrayList<Expr>();
        for (Expr e : Expr.conjuncts(j.on())) {
            if (!(e instanceof Call c) || !c.fn().equals("=") || pinned(e)) return;
            Expr a = c.args().get(0), b = c.args().get(1);
            if (!within(a, lc)) { Expr t = a; a = b; b = t; }
            if (!within(a, lc) || !within(b, rc) || b.cols().isEmpty()) return;
            Col k = Ids.col("k", b.type());
            keys.add(k);
            exprs.add(b);
            on.add(Expr.bool("=", a, k));
        }
        if (keys.isEmpty()) return;
        Rel d = new Aggregate(j.right(), keys, exprs, List.of(), List.of());
        alts.add(new Project(join(JoinKind.INNER, j.left(), d, Expr.and(on)), j.out(), List.copyOf(j.out())));
    }
    /**
     * Aggregates one side of a join before joining. Groups keep every column of that side that the join or the final
     * grouping reads, so each partial row meets exactly the partners its input rows would have met.
     */
    private void eager(Aggregate a, List<Rel> alts) {
        if (a.keys().isEmpty() || a.aggs().isEmpty() || !(a.in() instanceof Join top) || top.kind() != JoinKind.INNER) return;
        var leaves = new ArrayList<Rel>();
        var preds = new ArrayList<Expr>();
        JoinOrder.collect(top, leaves, preds);
        if (preds.stream().anyMatch(RelUtil::pinned)) return;
        Set<Col> used = new java.util.LinkedHashSet<>();
        for (AggCall c : a.aggs()) {
            boolean ok = !c.distinct() && c.order().isEmpty() && switch (c.fn()) {
                case "sum" -> c.type().kind() != Type.Kind.DOUBLE && c.type().phys() == Type.Phys.LONG;
                case "min", "max" -> true;
                default -> false;
            };
            if (!ok || c.args().size() != 1 || hasVolatileArg(c)) return;
            c.args().get(0).collect(used);
            if (c.filter() != null) c.filter().collect(used);
        }
        for (int i = 0; i < leaves.size(); i++) {
            Rel leaf = leaves.get(i);
            Set<Col> lc = set(leaf.out());
            if (used.isEmpty() || !lc.containsAll(used)) continue;
            Set<Col> keep = new java.util.LinkedHashSet<>();
            for (Expr e : preds) e.collect(keep);
            for (Expr e : a.keyExprs()) e.collect(keep);
            keep.retainAll(lc);
            if (keep.isEmpty()) continue;
            var partCols = new ArrayList<Col>();
            var outer = new ArrayList<AggCall>();
            for (AggCall c : a.aggs()) {
                Col p = Ids.col("part", c.type());
                partCols.add(p);
                outer.add(new AggCall(c.fn(), false, List.of(p), null, List.of(), c.type()));
            }
            var keys = new ArrayList<Col>();
            var m = new HashMap<Col, Expr>();
            for (Col c : keep) {
                Col k = Ids.copy(c);
                keys.add(k);
                m.put(c, k);
            }
            Rel part = new Aggregate(leaf, keys, List.copyOf(keep), partCols, a.aggs());
            Rel tree = part;
            for (int k = 0; k < leaves.size(); k++) if (k != i) tree = join(JoinKind.INNER, leaves.get(k), tree, Expr.TRUE);
            if (!(tree instanceof Join t)) return;
            tree = join(JoinKind.INNER, t.left(), t.right(), Expr.and(substAll(preds, m)));
            alts.add(new Aggregate(tree, a.keys(), substAll(a.keyExprs(), m), a.aggCols(), outer));
        }
    }
    private static boolean hasVolatileArg(AggCall c) { return pinned(c.args().get(0)) || c.filter() != null && pinned(c.filter()); }
}
