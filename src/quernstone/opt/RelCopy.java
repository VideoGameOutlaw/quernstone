package quernstone.opt;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import quernstone.plan.Expr;
import quernstone.plan.Expr.*;
import quernstone.plan.Ids;
import quernstone.plan.Rel;
import quernstone.plan.Rel.*;

/** Copies a plan so that every column it defines gets a fresh id; columns it merely uses stay as they are. */
final class RelCopy {
    final Map<Col, Col> map = new HashMap<>();
    private final Map<Integer, Integer> recursive = new HashMap<>();

    static Rel fresh(Rel r) { return new RelCopy().copy(r); }

    Rel copy(Rel r) {
        var d = new LinkedHashSet<Col>();
        defined(r, d);
        for (Col c : d) map.computeIfAbsent(c, Ids::copy);
        return rewrite(r);
    }
    private static void defined(Rel r, Set<Col> into) {
        for (Rel i : r.inputs()) defined(i, into);
        into.addAll(r.out());
        for (Expr e : r.exprs()) inSubqueries(e, into);
    }
    private static void inSubqueries(Expr e, Set<Col> into) {
        if (e instanceof Subquery s) defined(s.plan(), into);
        for (Expr c : e.children()) inSubqueries(c, into);
    }
    private Col c(Col c) { return c == null ? null : map.getOrDefault(c, c); }
    private List<Col> cs(List<Col> l) { return l.stream().map(this::c).toList(); }
    private Expr expr(Expr e) {
        return switch (e) {
            case Col c -> c(c);
            case Subquery s -> new Subquery(s.kind(), rewrite(s.plan()), s.lhs(), s.op(), s.type());
            default -> e;
        };
    }
    private Rel rewrite(Rel r) {
        if (r instanceof Recursive x) recursive.put(x.id(), Ids.next());
        Rel n = r.mapInputs(this::rewrite).mapExprs(this::expr);
        return switch (n) {
            case Scan s -> new Scan(s.table(), cs(s.cols()), s.idx(), s.filter());
            case Values v -> new Values(cs(v.cols()), v.rows());
            case Project p -> new Project(p.in(), cs(p.cols()), p.exprs());
            case Join j -> new Join(j.kind(), j.left(), j.right(), j.on(), c(j.mark()), j.dependent());
            case Aggregate a -> new Aggregate(a.in(), cs(a.keys()), a.keyExprs(), cs(a.aggCols()), a.aggs());
            case Window w -> new Window(w.in(), cs(w.cols()), w.calls());
            case SetOp s -> new SetOp(s.kind(), cs(s.cols()), s.left(), s.right());
            case Unnest u -> new Unnest(u.in(), u.lists(), cs(u.cols()), c(u.ordinality()), u.outer());
            case Shared s -> new Shared(s.def(), cs(s.cols()));
            case Recursive x -> new Recursive(recursive.get(x.id()), cs(x.cols()), x.base(), x.step(), x.distinct());
            case RecursiveRef x -> new RecursiveRef(recursive.getOrDefault(x.id(), x.id()), cs(x.cols()));
            case Filter f -> f;
            case Sort s -> s;
            case Limit l -> l;
        };
    }

    /** Gives a plan private shared definitions, writing out those that depend on an enclosing query. */
    static Rel isolate(Rel r, Map<SharedDef, SharedDef> defs) {
        Rel n = r.mapInputs(i -> isolate(i, defs)).mapExprs(e -> e instanceof Subquery s
            ? new Subquery(s.kind(), isolate(s.plan(), defs), s.lhs(), s.op(), s.type()) : e);
        if (!(n instanceof Shared s)) return n;
        SharedDef d = defs.get(s.def());
        if (d == null) {
            d = new SharedDef(Ids.next(), isolate(s.def().plan, defs));
            defs.put(s.def(), d);
        }
        if (d.plan.free().isEmpty() && !hasRecursiveRef(d.plan)) return new Shared(d, s.cols());
        Rel c = fresh(d.plan);
        return new Project(c, s.cols(), List.copyOf(c.out()));
    }
    static boolean hasRecursiveRef(Rel r) {
        if (r instanceof RecursiveRef) return true;
        for (Rel i : r.inputs()) if (hasRecursiveRef(i)) return true;
        return false;
    }
}
