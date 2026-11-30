package quernstone.opt;

import static quernstone.opt.RelUtil.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import quernstone.plan.Expr;
import quernstone.plan.Expr.*;
import quernstone.plan.Ids;
import quernstone.plan.Rel;
import quernstone.opt.UnnestPush.Pushed;
import quernstone.plan.Rel.*;
import quernstone.type.SqlException;
import quernstone.type.Type;

/**
 * Removes every subquery and dependent join (Neumann and Kemper, "Unnesting Arbitrary Queries"). A dependent input is
 * evaluated once for the distinct outer bindings it needs, carrying the bindings as ordinary columns, and joined back.
 */
public final class Unnester {
    private final boolean substitute;

    private Unnester(boolean substitute) { this.substitute = substitute; }

    /** The plan is copied first, so the input and its shared definitions stay as they are. */
    public static Rel unnest(Rel r) { return unnest(r, true); }
    static Rel unnest(Rel r, boolean substitute) {
        Rel p = new Unnester(substitute).node(RelCopy.isolate(r, new HashMap<>()));
        var defs = new LinkedHashSet<SharedDef>();
        defs(p, defs);
        for (SharedDef d : defs) d.plan = new Unnester(substitute).node(d.plan);
        return p;
    }

    private Rel node(Rel r0) {
        Rel r = r0.mapInputs(this::node);
        if (r instanceof Join j && j.dependent() && j.on().hasSubquery()) {
            if (j.kind() != JoinKind.INNER) throw new SqlException("a subquery in the ON clause of a lateral outer join is not supported");
            return filterNode(new Filter(dependent(j.kind(), j.left(), j.right(), Expr.TRUE, null), j.on()));
        }
        if (r instanceof Join j && j.dependent()) r = dependent(j.kind(), j.left(), j.right(), j.on(), j.mark());
        boolean sub = false;
        for (Expr e : r.exprs()) sub |= e.hasSubquery();
        if (!sub) return r;
        return switch (r) {
            case Filter f -> filterNode(f);
            case Join j -> joinNode(j);
            case Values v -> valuesNode(v);
            case Scan s -> filterNode(new Filter(new Scan(s.table(), s.cols(), s.idx(), Expr.TRUE), s.filter()));
            case Aggregate a -> attachAll(a);
            default -> project(attachAll(r), r.out());
        };
    }
    /** Replaces the subqueries of a single-input node by columns computed below it. */
    private Rel attachAll(Rel r) {
        Rel[] in = {r.inputs().get(0)};
        Rel n = r.mapExprs(e -> replace(e, in));
        return n.withInputs(List.of(in[0]));
    }
    private Expr replace(Expr e, Rel[] in) { return e instanceof Subquery s ? attach(s, in) : e; }

    private Rel filterNode(Filter f) {
        Rel[] in = {f.in()};
        var rest = new ArrayList<Expr>();
        for (Expr c : Expr.conjuncts(f.pred())) {
            boolean neg = call(c, "not");
            Expr x = neg ? ((Call) c).args().get(0) : c;
            if (x instanceof Subquery s && s.kind() == SubKind.EXISTS) {
                in[0] = dependent(neg ? JoinKind.ANTI : JoinKind.SEMI, in[0], node(s.plan()), Expr.TRUE, null);
            } else if (!neg && x instanceof Subquery s && s.kind() == SubKind.ANY && s.lhs().stream().noneMatch(Expr::hasSubquery)) {
                Rel p = node(s.plan());
                in[0] = dependent(JoinKind.SEMI, in[0], p, any(s, p), null);
            } else {
                rest.add(c.map(e -> replace(e, in)));
            }
        }
        return project(filter(in[0], rest), f.out());
    }
    private static Expr any(Subquery s, Rel p) {
        var cs = new ArrayList<Expr>();
        for (int i = 0; i < s.lhs().size(); i++) cs.add(Expr.bool(s.op(), s.lhs().get(i), p.out().get(i)));
        return Expr.and(cs);
    }
    private Rel joinNode(Join j) {
        if (j.kind() == JoinKind.INNER) return node(new Filter(join(JoinKind.INNER, j.left(), j.right(), Expr.TRUE), j.on()));
        Rel[] l = {j.left()}, r = {j.right()};
        Expr on = j.on().map(e -> {
            if (!(e instanceof Subquery s)) return e;
            Set<Col> used = new LinkedHashSet<>(s.plan().free());
            for (Expr x : s.lhs()) x.collect(used);
            boolean left = used.stream().anyMatch(new LinkedHashSet<>(l[0].out())::contains);
            boolean right = used.stream().anyMatch(new LinkedHashSet<>(r[0].out())::contains);
            if (left && right) throw new SqlException("a subquery in the ON clause of an outer, semi or anti join may refer to one side only");
            return attach(s, left ? l : r);
        });
        return project(new Join(j.kind(), l[0], r[0], on, j.mark(), false), j.out());
    }
    private Rel valuesNode(Values v) {
        Rel u = null;
        for (List<Expr> row : v.rows()) {
            var cols = v.cols().stream().map(Ids::copy).toList();
            Rel p = node(new Project(unit(), cols, row));
            u = u == null ? p : new SetOp(SetKind.UNION_ALL, v.cols().stream().map(Ids::copy).toList(), u, p);
        }
        return new Project(u, v.cols(), List.copyOf(u.out()));
    }

    private Expr attach(Subquery s, Rel[] in) {
        Rel p = node(s.plan());
        switch (s.kind()) {
            case EXISTS, ANY -> {
                Col mark = Ids.col("mark", Type.BOOLEAN);
                in[0] = dependent(JoinKind.MARK, in[0], p, s.kind() == SubKind.ANY ? any(s, p) : Expr.TRUE, mark);
                return mark;
            }
            default -> {
                Set<Col> fv = correlated(in[0], p);
                if (isScalarAgg(p)) {
                    if (fv.isEmpty()) {
                        in[0] = join(JoinKind.INNER, in[0], p, Expr.TRUE);
                        return p.out().get(0);
                    }
                    Expr e = p.out().get(0);
                    Rel q = p;
                    while (q instanceof Project pr) {
                        e = subst(e, zip(pr.cols(), pr.exprs()));
                        q = pr.in();
                    }
                    Aggregate a = (Aggregate) q;
                    if (!correlated(in[0], a.in()).isEmpty()) {
                        in[0] = twice(in[0]);
                        Pushed x = new UnnestPush(in[0], fv, substitute).keyed(a);
                        in[0] = join(JoinKind.LEFT, in[0], x.rel(), Expr.and(back(fv, x)));
                        return subst(e, zeroCounts(a));
                    }
                }
                in[0] = dependent(JoinKind.SINGLE, in[0], p, Expr.TRUE, null);
                return p.out().get(0);
            }
        }
    }
    private static Set<Col> correlated(Rel outer, Rel inner) {
        var f = freeDeep(inner);
        f.retainAll(set(outer.out()));
        return f;
    }
    private static List<Expr> back(Set<Col> fv, Pushed x) {
        var r = new ArrayList<Expr>();
        for (Col c : fv) r.add(indf(c, x.m().get(c)));
        return r;
    }
    /** For rows without a group: counts become 0, everything else stays NULL. */
    static Map<Col, Expr> zeroCounts(Aggregate a) {
        var m = new HashMap<Col, Expr>();
        for (int i = 0; i < a.aggs().size(); i++) {
            Col c = a.aggCols().get(i);
            if (zeroWhenEmpty(a.aggs().get(i).fn())) {
                m.put(c, new Case(List.of(Expr.bool("is_null", c)), List.of(new Const(0L, c.type())), c, c.type()));
            }
        }
        return m;
    }
    static boolean zeroWhenEmpty(String fn) { return fn.startsWith("count") || fn.equals("approx_count_distinct") || fn.equals("regr_count"); }

    private Rel dependent(JoinKind kind, Rel l, Rel r, Expr on, Col mark) {
        Set<Col> fv = correlated(l, r);
        if (fv.isEmpty()) return new Join(kind, l, r, on, mark, false);
        if (kind == JoinKind.FULL) throw new SqlException("FULL JOIN cannot be LATERAL");
        l = twice(l);
        Pushed x = new UnnestPush(l, fv, substitute).push(r);
        var cs = new ArrayList<Expr>(Expr.conjuncts(on));
        cs.addAll(back(fv, x));
        Rel j = new Join(kind, l, x.rel(), Expr.and(cs), mark, false);
        return kind == JoinKind.SEMI || kind == JoinKind.ANTI || kind == JoinKind.MARK ? j : project(j, concat(l.out(), r.out()));
    }

    /**
     * The outer input is read twice, by the join and by the set of its distinct bindings. Unless it is cheap and certain to
     * give the same rows twice, both read one materialised copy.
     */
    private static Rel twice(Rel outer) {
        if (RelCopy.hasRecursiveRef(outer) || repeatable(outer) || !freeDeep(outer).isEmpty()) return outer;
        return new Shared(new SharedDef(Ids.next(), RelCopy.fresh(outer)), outer.out());
    }
    private static boolean repeatable(Rel r) {
        boolean kind = r instanceof Scan || r instanceof Filter || r instanceof Project || r instanceof Values || r instanceof Shared;
        for (Expr e : r.exprs()) if (isVolatile(e)) return false;
        return kind && r.inputs().stream().allMatch(Unnester::repeatable);
    }
}
