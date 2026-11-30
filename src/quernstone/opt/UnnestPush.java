package quernstone.opt;

import static quernstone.opt.RelUtil.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import quernstone.plan.Expr;
import quernstone.plan.Expr.*;
import quernstone.plan.Ids;
import quernstone.plan.Rel;
import quernstone.plan.Rel.*;
import quernstone.type.Type;

/** Pushes the distinct bindings of one dependent input through each kind of operator. */
final class UnnestPush {
    /** rel outputs everything the original did plus, for every outer column, the column m maps it to. */
    record Pushed(Rel rel, Map<Col, Col> m) { }

    private final List<Col> fv;
    private final Rel source;
    private final boolean substitute;
    /** Columns that recursive references of an already pushed recursion carry. */
    private final Map<Integer, List<Col>> carried = new HashMap<>();

    UnnestPush(Rel outer, Set<Col> fv, boolean substitute) {
        this.source = outer;
        this.fv = List.copyOf(fv);
        this.substitute = substitute;
    }

    /** A fresh reader of the distinct bindings. */
    private Pushed instance() {
        var copy = new RelCopy();
        Rel in = copy.copy(source);
        var keys = freshKeys();
        var exprs = new ArrayList<Expr>();
        for (Col c : fv) exprs.add(copy.map.get(c));
        return new Pushed(new Aggregate(in, List.copyOf(keys.values()), exprs, List.of(), List.of()), keys);
    }
    private Map<Col, Col> freshKeys() {
        var m = new LinkedHashMap<Col, Col>();
        for (Col c : fv) m.put(c, Ids.copy(c));
        return m;
    }
    private boolean depends(Rel r) {
        for (Col c : freeDeep(r)) if (fv.contains(c)) return true;
        return refs(r);
    }
    private boolean refs(Rel r) {
        if (r instanceof RecursiveRef x && carried.containsKey(x.id())) return true;
        for (Rel i : r.inputs()) if (refs(i)) return true;
        return false;
    }
    private boolean depends(Expr e) {
        for (Col c : e.cols()) if (fv.contains(c)) return true;
        return false;
    }
    private List<Col> vals(Map<Col, Col> m) {
        var r = new ArrayList<Col>();
        for (Col c : fv) r.add(m.get(c));
        return r;
    }
    private List<Expr> equal(Map<Col, Col> a, Map<Col, Col> b) {
        var r = new ArrayList<Expr>();
        for (Col c : fv) r.add(indf(a.get(c), b.get(c)));
        return r;
    }
    private static Expr plus(Expr on, List<Expr> more) { return Expr.and(RelUtil.<Expr>concat(Expr.conjuncts(on), more)); }

    Pushed push(Rel r) {
        if (!depends(r)) {
            Pushed d = instance();
            return new Pushed(join(JoinKind.INNER, r, d.rel, Expr.TRUE), d.m);
        }
        return switch (r) {
            case Filter f -> filter(f);
            case Project p -> {
                Pushed x = push(p.in());
                yield new Pushed(new Project(x.rel, concat(p.cols(), vals(x.m)), concat(substAll(p.exprs(), x.m), vals(x.m))), x.m);
            }
            case Scan s -> push(new Filter(new Scan(s.table(), s.cols(), s.idx(), Expr.TRUE), s.filter()));
            case Values v -> values(v);
            case Join j -> joinNode(j);
            case Aggregate a -> a.keys().isEmpty() ? scalar(a) : keyed(a);
            case Window w -> {
                Pushed x = push(w.in());
                var calls = new ArrayList<WinCall>();
                for (WinCall c : w.calls()) {
                    WinCall n = Expr.map(c, e -> e instanceof Col k && x.m.containsKey(k) ? x.m.get(k) : e);
                    calls.add(new WinCall(n.fn(), n.agg(), n.args(), n.filter(), concat(n.partition(), vals(x.m)), n.order(), n.frame(), n.ignoreNulls(), n.type()));
                }
                yield new Pushed(new Window(x.rel, w.cols(), calls), x.m);
            }
            case Sort s -> push(s.in());
            case Limit l -> limit(l);
            case SetOp s -> {
                Pushed a = push(s.left()), b = push(s.right());
                var m = freshKeys();
                yield new Pushed(new SetOp(s.kind(), concat(s.cols(), vals(m)), positional(a, s.left()), positional(b, s.right())), m);
            }
            case Unnest u -> {
                Pushed x = push(u.in());
                yield new Pushed(new Unnest(x.rel, substAll(u.lists(), x.m), u.cols(), u.ordinality(), u.outer()), x.m);
            }
            case Shared s -> {
                Rel c = RelCopy.fresh(s.def().plan);
                yield push(new Project(c, s.cols(), List.copyOf(c.out())));
            }
            case Recursive x -> {
                Pushed base = push(x.base());
                var m = freshKeys();
                carried.put(x.id(), List.copyOf(m.values()));
                Pushed step = push(x.step());
                carried.remove(x.id());
                yield new Pushed(new Recursive(x.id(), concat(x.cols(), vals(m)), positional(base, x.base()), positional(step, x.step()), x.distinct()), m);
            }
            case RecursiveRef x -> {
                var m = freshKeys();
                yield new Pushed(new RecursiveRef(x.id(), concat(x.cols(), vals(m))), m);
            }
        };
    }
    private Rel positional(Pushed x, Rel original) {
        List<Col> c = concat(original.out(), vals(x.m));
        return new Project(x.rel, c, List.copyOf(c));
    }

    private Pushed filter(Filter f) {
        if (substitute && !depends(f.in())) {
            // Every outer column equals something computed here: that replaces the join with the bindings.
            var by = new LinkedHashMap<Col, Expr>();
            Set<Col> here = set(f.in().out());
            for (Expr c : Expr.conjuncts(f.pred())) {
                if (!(c instanceof Call k) || !k.fn().equals("=")) continue;
                Expr a = k.args().get(0), b = k.args().get(1);
                if (a instanceof Col x && fv.contains(x) && within(b, here)) by.putIfAbsent(x, b);
                else if (b instanceof Col x && fv.contains(x) && within(a, here)) by.putIfAbsent(x, a);
            }
            if (by.size() == fv.size()) {
                var preds = new ArrayList<Expr>();
                for (Expr c : Expr.conjuncts(f.pred())) {
                    Expr s = subst(c, by);
                    if (s instanceof Call k && k.fn().equals("=") && k.args().get(0).equals(k.args().get(1))) s = notNull(k.args().get(0));
                    preds.add(s);
                }
                var m = freshKeys();
                var exprs = new ArrayList<Expr>(f.out());
                for (Col c : fv) exprs.add(by.get(c));
                return new Pushed(new Project(RelUtil.filter(f.in(), preds), concat(f.out(), vals(m)), exprs), m);
            }
        }
        Pushed x = push(f.in());
        return new Pushed(new Filter(x.rel, subst(f.pred(), x.m)), x.m);
    }

    private Pushed values(Values v) {
        Pushed all = null;
        for (List<Expr> row : v.rows()) {
            Pushed d = instance();
            var cols = v.cols().stream().map(Ids::copy).toList();
            Pushed p = new Pushed(new Project(d.rel, concat(cols, vals(d.m)), concat(substAll(row, d.m), vals(d.m))), d.m);
            if (all == null) {
                all = p;
            } else {
                var m = freshKeys();
                var out = new ArrayList<Col>();
                for (Col c : v.cols()) out.add(Ids.copy(c));
                all = new Pushed(new SetOp(SetKind.UNION_ALL, concat(out, vals(m)), all.rel, p.rel), m);
            }
        }
        var exprs = new ArrayList<Expr>(all.rel.out());
        return new Pushed(new Project(all.rel, concat(v.cols(), vals(all.m)), exprs), all.m);
    }

    private Pushed joinNode(Join j) {
        boolean dl = depends(j.left()), dr = depends(j.right());
        switch (j.kind()) {
            case INNER -> {
                if (dr && !dl) {
                    Pushed y = push(j.right());
                    return new Pushed(join(JoinKind.INNER, j.left(), y.rel, subst(j.on(), y.m)), y.m);
                }
                Pushed x = push(j.left());
                if (!dr) return new Pushed(join(JoinKind.INNER, x.rel, j.right(), subst(j.on(), x.m)), x.m);
                Pushed y = push(j.right());
                return new Pushed(join(JoinKind.INNER, x.rel, y.rel, plus(subst(j.on(), x.m), equal(x.m, y.m))), x.m);
            }
            case FULL -> {
                Pushed x = push(j.left()), y = push(j.right());
                Rel n = join(JoinKind.FULL, x.rel, y.rel, plus(subst(j.on(), x.m), equal(x.m, y.m)));
                var m = freshKeys();
                var exprs = new ArrayList<Expr>(j.out());
                for (Col c : fv) exprs.add(new Case(List.of(Expr.bool("is_null", x.m.get(c))), List.of(y.m.get(c)), x.m.get(c), c.type()));
                return new Pushed(new Project(n, concat(j.out(), vals(m)), exprs), m);
            }
            default -> {
                Pushed x = push(j.left());
                Expr on = subst(j.on(), x.m);
                if (!dr) return new Pushed(new Join(j.kind(), x.rel, j.right(), on, j.mark(), false), x.m);
                Pushed y = push(j.right());
                return new Pushed(new Join(j.kind(), x.rel, y.rel, plus(on, equal(x.m, y.m)), j.mark(), false), x.m);
            }
        }
    }

    /** The aggregate grouped additionally by the bindings; bindings with no input rows have no group. */
    Pushed keyed(Aggregate a) {
        Pushed x = push(a.in());
        var m = freshKeys();
        var aggs = a.aggs().stream().map(c -> Expr.map(c, e -> e instanceof Col k && x.m.containsKey(k) ? x.m.get(k) : e)).toList();
        return new Pushed(new Aggregate(x.rel, concat(a.keys(), vals(m)), concat(substAll(a.keyExprs(), x.m), vals(x.m)), a.aggCols(), aggs), m);
    }
    private Pushed scalar(Aggregate a) {
        Pushed g = keyed(a), d = instance();
        Rel n = join(JoinKind.LEFT, d.rel, g.rel, Expr.and(equal(d.m, g.m)));
        Map<Col, Expr> zero = Unnester.zeroCounts(a);
        if (zero.isEmpty()) return new Pushed(n, d.m);
        // The project must define new columns, so the aggregate's own are renamed below it.
        var copy = new RelCopy();
        Rel inner = copy.copy(n);
        var cols = new ArrayList<Col>(a.aggCols());
        var exprs = new ArrayList<Expr>();
        for (Col c : a.aggCols()) exprs.add(subst(zero.getOrDefault(c, c), copy.map));
        var m = new LinkedHashMap<Col, Col>();
        for (Col c : fv) m.put(c, copy.map.get(d.m.get(c)));
        return new Pushed(new Project(inner, concat(cols, vals(m)), concat(exprs, vals(m))), m);
    }

    private Pushed limit(Limit l) {
        if (l.in() instanceof Project p) {
            return push(new Project(new Limit(p.in(), l.count(), l.offset()), p.cols(), p.exprs()));
        }
        List<SortKey> keys = l.in() instanceof Sort s ? s.keys() : List.of();
        Pushed x = push(l.in() instanceof Sort s ? s.in() : l.in());
        Col rn = Ids.col("rn", Type.BIGINT);
        var partition = new ArrayList<Expr>(vals(x.m));
        var order = Expr.mapKeys(keys, e -> e instanceof Col c && x.m.containsKey(c) ? x.m.get(c) : e);
        Rel w = new Window(x.rel, List.of(rn), List.of(new WinCall("row_number", false, List.of(), null, partition, order, Frame.DEFAULT, false, Type.BIGINT)));
        var preds = new ArrayList<Expr>();
        if (l.offset() > 0) preds.add(Expr.bool(">", rn, new Const(l.offset(), Type.BIGINT)));
        if (l.count() >= 0) preds.add(Expr.bool("<=", rn, new Const(Math.addExact(l.offset(), l.count()), Type.BIGINT)));
        return new Pushed(project(RelUtil.filter(w, preds), concat(l.out(), vals(x.m))), x.m);
    }
}
