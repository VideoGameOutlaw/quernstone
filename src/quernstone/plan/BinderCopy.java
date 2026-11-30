package quernstone.plan;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntPredicate;
import quernstone.plan.Expr.*;
import quernstone.plan.Rel.*;

/** Copies plans with fresh column ids, so that the same subplan can appear twice, and substitutes expressions. */
public final class BinderCopy {
    private final Map<Integer, Col> cols = new HashMap<>();
    private final Map<Integer, Integer> recursions = new HashMap<>();

    public BinderCopy() { }
    /** Occurrences of from become to. */
    public BinderCopy with(Col from, Col to) { cols.put(from.id(), to); return this; }

    public Col col(Col c) { return cols.getOrDefault(c.id(), c); }
    private Col define(Col c) { return cols.computeIfAbsent(c.id(), k -> Ids.copy(c)); }
    private List<Col> define(List<Col> l) { return l.stream().map(this::define).toList(); }

    public Expr expr(Expr e) {
        return e.map(x -> switch (x) {
            case Col c -> col(c);
            case Subquery s -> new Subquery(s.kind(), rel(s.plan()), s.lhs(), s.op(), s.type());
            default -> x;
        });
    }
    public Rel rel(Rel r) {
        if (r instanceof Recursive c) {
            int id = Ids.next();
            recursions.put(c.id(), id);
            Rel base = rel(c.base()), step = rel(c.step());
            return new Recursive(id, define(c.cols()), base, step, c.distinct());
        }
        Rel n = r.mapInputs(this::rel);
        if (n instanceof Scan s) n = new Scan(s.table(), define(s.cols()), s.idx(), s.filter());
        n = n.mapExprs(x -> switch (x) {
            case Col c -> col(c);
            case Subquery s -> new Subquery(s.kind(), rel(s.plan()), s.lhs(), s.op(), s.type());
            default -> x;
        });
        return switch (n) {
            case Values v -> new Values(define(v.cols()), v.rows());
            case Project p -> new Project(p.in(), define(p.cols()), p.exprs());
            case Join j -> j.mark() == null ? j : new Join(j.kind(), j.left(), j.right(), j.on(), define(j.mark()), j.dependent());
            case Aggregate a -> new Aggregate(a.in(), define(a.keys()), a.keyExprs(), define(a.aggCols()), a.aggs());
            case Window w -> new Window(w.in(), define(w.cols()), w.calls());
            case SetOp s -> new SetOp(s.kind(), define(s.cols()), s.left(), s.right());
            case Unnest u -> new Unnest(u.in(), u.lists(), define(u.cols()), u.ordinality() == null ? null : define(u.ordinality()), u.outer());
            case Shared s -> new Shared(s.def(), define(s.cols()));
            case RecursiveRef f -> new RecursiveRef(recursions.getOrDefault(f.id(), f.id()), define(f.cols()));
            default -> n;
        };
    }

    /** Replaces whole subtrees top-down, also inside subquery plans. */
    static Expr subst(Expr e, Map<Expr, Expr> m) {
        Expr hit = m.get(e);
        if (hit != null) return hit;
        return switch (e) {
            case Call c -> new Call(c.fn(), substAll(c.args(), m), c.type());
            case Case c -> new Case(substAll(c.whens(), m), substAll(c.thens(), m), subst(c.orElse(), m), c.type());
            case Cast c -> new Cast(subst(c.arg(), m), c.type(), c.lenient());
            case Subquery s -> new Subquery(s.kind(), substRel(s.plan(), m), substAll(s.lhs(), m), s.op(), s.type());
            case Col c -> c;
            case Const c -> c;
        };
    }
    static List<Expr> substAll(List<Expr> es, Map<Expr, Expr> m) { return es.stream().map(x -> subst(x, m)).toList(); }
    private static Rel substRel(Rel r, Map<Expr, Expr> m) {
        // Only columns can be free in a nested plan, so a per-node substitution is enough there.
        return r.mapInputs(i -> substRel(i, m)).mapExprs(x -> switch (x) {
            case Col c -> m.getOrDefault(c, c);
            case Subquery s -> new Subquery(s.kind(), substRel(s.plan(), m), s.lhs(), s.op(), s.type());
            default -> x;
        });
    }

    /** True when the plan reads a recursive reference whose id satisfies p. */
    static boolean readsRecursion(Rel r, IntPredicate p) {
        if (r instanceof RecursiveRef f && p.test(f.id())) return true;
        if (r instanceof Shared s && readsRecursion(s.def().plan, p)) return true;
        for (Rel i : r.inputs()) if (readsRecursion(i, p)) return true;
        for (Expr e : r.exprs()) if (readsRecursion(e, p)) return true;
        return false;
    }
    private static boolean readsRecursion(Expr e, IntPredicate p) {
        if (e instanceof Subquery s && readsRecursion(s.plan(), p)) return true;
        for (Expr c : e.children()) if (readsRecursion(c, p)) return true;
        return false;
    }

    /** Replaces every shared subplan that is read only once by the subplan itself. */
    static Rel inlineSingleUse(Rel root) {
        var count = new HashMap<SharedDef, Integer>();
        countUses(root, count);
        return inline(root, count, new HashMap<>());
    }
    private static void countUses(Rel r, Map<SharedDef, Integer> n) {
        if (r instanceof Shared s && n.merge(s.def(), 1, Integer::sum) == 1) countUses(s.def().plan, n);
        for (Rel i : r.inputs()) countUses(i, n);
        for (Expr e : r.exprs()) countUses(e, n);
    }
    private static void countUses(Expr e, Map<SharedDef, Integer> n) {
        if (e instanceof Subquery s) countUses(s.plan(), n);
        for (Expr c : e.children()) countUses(c, n);
    }
    private static Rel inline(Rel r, Map<SharedDef, Integer> n, Map<SharedDef, Boolean> done) {
        if (r instanceof Shared s) {
            if (done.putIfAbsent(s.def(), true) == null) s.def().plan = inline(s.def().plan, n, done);
            if (n.get(s.def()) != 1) return s;
            return new Project(s.def().plan, s.cols(), new ArrayList<>(s.def().plan.out()));
        }
        return r.mapInputs(i -> inline(i, n, done)).mapExprs(x ->
            x instanceof Subquery q ? new Subquery(q.kind(), inline(q.plan(), n, done), q.lhs(), q.op(), q.type()) : x);
    }
}
