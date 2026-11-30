package quernstone.opt;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import quernstone.exec.Settings;
import quernstone.plan.Expr;
import quernstone.plan.Expr.*;
import quernstone.plan.Rel;
import quernstone.plan.Rel.*;

/** Turns a bound plan into an executable one. Every rule named here can be switched off through Settings.disabledRules. */
public final class Optimizer {
    /** estimates is keyed by node identity. */
    public record Optimized(Rel plan, Map<Rel, Double> estimates, List<String> trace) { }

    public static final List<String> RULES = List.of("constant_folding", "filter_merge", "project_merge", "filter_pushdown", "outer_join_simplification",
        "predicate_transitivity", "column_pruning", "empty_prune", "redundant_sort", "redundant_limit", "topn_pushdown", "distinct_elimination",
        "semi_join_reduction", "common_subplan", "join_ordering", "cascades", "eager_aggregation", "semi_to_inner", "scan_filter", "unnest_substitute", "inline_shared");

    private final Settings settings;
    private final List<String> trace = new ArrayList<>();

    private Optimizer(Settings s) { settings = s; }

    public static Optimized optimize(Rel bound, Settings s) {
        var o = new Optimizer(s);
        List<Col> out = bound.out();
        Rel p = Unnester.unnest(bound, !s.disabledRules.contains("unnest_substitute"));
        p = new Project(p, out, List.copyOf(out));
        p = o.apply("inline_shared", p, Optimizer::inlineShared);
        p = o.rewrite(p);
        if (o.on("common_subplan")) {
            p = CommonSubplan.share(p, o.trace);
            assert Validator.check(p);
        }
        var done = new LinkedHashSet<SharedDef>();
        var memo = new Memo(s, o.trace);
        o.definitions(p, done, memo);
        p = o.physical(p, memo);
        assert Validator.check(p) && p.out().equals(out);
        var est = new IdentityHashMap<Rel, Double>();
        o.estimate(p, memo.card, est);
        for (SharedDef d : done) o.estimate(d.plan, memo.card, est);
        return new Optimized(p, est, o.trace);
    }
    private boolean on(String rule) { return !settings.disabledRules.contains(rule); }

    /** A subplan read once needs no materialisation, and inlining it lets filters and columns move into it. */
    private static Rel inlineShared(Rel p) {
        var all = new LinkedHashSet<SharedDef>();
        RelUtil.defs(p, all);
        var uses = new HashMap<SharedDef, Integer>();
        count(p, 1, uses);
        for (SharedDef d : all) count(d.plan, 1, uses);
        for (SharedDef d : all) d.plan = replace(d.plan, uses);
        return replace(p, uses);
    }
    /** A use inside a recursive step counts double: it is read once per round. */
    private static void count(Rel r, int weight, Map<SharedDef, Integer> uses) {
        if (r instanceof Shared s) uses.merge(s.def(), weight, Integer::sum);
        for (int i = 0; i < r.inputs().size(); i++) count(r.inputs().get(i), r instanceof Recursive && i == 1 ? 2 : weight, uses);
    }
    private static Rel replace(Rel r, Map<SharedDef, Integer> uses) {
        return RelUtil.bottomUp(r, n -> n instanceof Shared s && uses.getOrDefault(s.def(), 0) == 1
            ? new Project(s.def().plan, s.cols(), List.copyOf(s.def().plan.out())) : n);
    }

    private void definitions(Rel r, LinkedHashSet<SharedDef> done, Memo memo) {
        var all = new LinkedHashSet<SharedDef>();
        RelUtil.defs(r, all);
        for (SharedDef d : all) {
            if (!done.add(d)) continue;
            List<Col> out = d.plan.out();
            Rel p = rewrite(new Project(d.plan, out, List.copyOf(out)));
            definitions(p, done, memo);
            d.plan = physical(p, memo);
            assert d.plan.out().equals(out);
        }
    }
    private void estimate(Rel r, Cardinality c, Map<Rel, Double> into) {
        for (Rel i : r.inputs()) estimate(i, c, into);
        into.put(r, c.rows(r));
    }

    private Rel apply(String rule, Rel r, UnaryOperator<Rel> f) {
        if (!on(rule)) return r;
        Rel n = f.apply(r);
        assert Validator.check(n) : rule;
        if (!n.equals(r) && !trace.contains(rule)) trace.add(rule);
        return n;
    }
    private Rel rewrite(Rel p) {
        p = Prune.pinOrder(p);
        for (int round = 0; round < 2; round++) {
            p = apply("constant_folding", p, Simplify::foldConstants);
            p = apply("empty_prune", p, Simplify::pruneEmpty);
            p = apply("filter_merge", p, Simplify::mergeFilters);
            p = apply("project_merge", p, Simplify::mergeProjects);
            p = apply("redundant_limit", p, Simplify::limits);
            p = apply("redundant_sort", p, Simplify::dropSorts);
            p = apply("outer_join_simplification", p, Pushdown::simplifyOuter);
            p = apply("filter_pushdown", p, Pushdown::push);
            p = apply("predicate_transitivity", p, Pushdown::transitivity);
            p = apply("filter_pushdown", p, Pushdown::push);
            p = apply("semi_join_reduction", p, Simplify::semiReduction);
            p = apply("distinct_elimination", p, Simplify::distinct);
            p = apply("column_pruning", p, Prune::prune);
        }
        return p;
    }
    private Rel physical(Rel p, Memo memo) {
        p = apply("scan_filter", p, Simplify::scanFilters);
        p = memo.optimize(p).plan();
        p = apply("project_merge", p, Simplify::mergeProjects);
        p = apply("topn_pushdown", p, Simplify::topN);
        p = apply("column_pruning", p, Prune::prune);
        return Simplify.dropIdentity(p);
    }
    /** A readable plan with estimates, for EXPLAIN and for debugging. */
    public static String explain(Rel r, Map<Rel, Double> est) {
        var sb = new StringBuilder();
        explain(r, est, "", sb, new LinkedHashSet<>());
        return sb.toString();
    }
    private static void explain(Rel r, Map<Rel, Double> est, String pad, StringBuilder sb, LinkedHashSet<SharedDef> seen) {
        sb.append(pad).append(title(r));
        Double e = est == null ? null : est.get(r);
        if (e != null) sb.append("  ~").append(Math.round(e)).append(" rows");
        sb.append('\n');
        for (Rel i : r.inputs()) explain(i, est, pad + "  ", sb, seen);
        if (r instanceof Shared s && seen.add(s.def())) explain(s.def().plan, est, pad + "  ", sb, seen);
    }
    public static String title(Rel r) {
        return switch (r) {
            case Scan s -> "Scan " + s.table().name() + (Expr.isTrue(s.filter()) ? "" : " where " + s.filter());
            case Values v -> "Values " + v.rows().size();
            case Filter f -> "Filter " + f.pred();
            case Project p -> "Project " + p.cols();
            case Join j -> "Join " + j.kind() + " on " + j.on();
            case Aggregate a -> "Aggregate by " + a.keyExprs() + " " + a.aggs().stream().map(c -> c.fn() + c.args()).toList();
            case Window w -> "Window " + w.calls().stream().map(WinCall::fn).toList();
            case Sort s -> "Sort " + s.keys().stream().map(k -> k.e() + (k.desc() ? " desc" : "")).toList();
            case Limit l -> "Limit " + l.count() + (l.offset() > 0 ? " offset " + l.offset() : "");
            case SetOp s -> s.kind().name();
            case Unnest u -> "Unnest " + u.lists();
            case Shared s -> "Shared " + s.def().id;
            case Recursive x -> "Recursive " + x.id();
            case RecursiveRef x -> "RecursiveRef " + x.id();
        };
    }
}
