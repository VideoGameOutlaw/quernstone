package quernstone.opt;

import static quernstone.opt.RelUtil.*;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import quernstone.plan.Expr;
import quernstone.plan.Expr.*;
import quernstone.plan.Rel;
import quernstone.plan.Rel.*;

/** Moves predicates towards the scans. Predicates that are volatile or may raise an error stay where they were written. */
final class Pushdown {
    private Pushdown() { }

    static Rel push(Rel r) { return push(r, List.of()); }

    private static Rel push(Rel r, List<Expr> preds) {
        var stay = new ArrayList<Expr>();
        var go = new ArrayList<Expr>();
        for (Expr p : preds) (pinned(p) ? stay : go).add(p);
        return filter(node(r, go), stay);
    }
    private static Rel node(Rel r, List<Expr> preds) {
        return switch (r) {
            case Filter f -> {
                var all = new ArrayList<Expr>();
                var stay = new ArrayList<Expr>();
                for (Expr c : Expr.conjuncts(f.pred())) (pinned(c) ? stay : all).add(c);
                all.addAll(preds);
                yield filter(push(f.in(), all), stay);
            }
            case Project p -> {
                var m = zip(p.cols(), p.exprs());
                var below = new ArrayList<Expr>();
                var stay = new ArrayList<Expr>();
                for (Expr e : preds) {
                    boolean ok = true;
                    for (Col c : e.cols()) ok &= !pinned(m.get(c));
                    if (ok) below.add(subst(e, m)); else stay.add(e);
                }
                yield filter(new Project(push(p.in(), below), p.cols(), p.exprs()), stay);
            }
            case Join j -> join(j, preds);
            case Aggregate a -> {
                Set<Col> keys = set(a.keys());
                var m = zip(a.keys(), a.keyExprs());
                var below = new ArrayList<Expr>();
                var stay = new ArrayList<Expr>();
                for (Expr e : preds) {
                    boolean ok = !keys.isEmpty() && within(e, keys) && !e.cols().isEmpty();
                    for (Col c : e.cols()) ok = ok && !pinned(m.get(c));
                    if (ok) below.add(subst(e, m)); else stay.add(e);
                }
                yield filter(a.withInputs(List.of(push(a.in(), below))), stay);
            }
            case Window w -> {
                Set<Expr> shared = null;
                for (WinCall c : w.calls()) {
                    if (shared == null) shared = new HashSet<>(c.partition()); else shared.retainAll(c.partition());
                }
                Set<Col> keys = new HashSet<>();
                for (Expr e : shared) if (e instanceof Col c) keys.add(c);
                yield split(w, preds, keys);
            }
            case Sort s -> s.withInputs(List.of(push(s.in(), preds)));
            case Limit l -> filter(l.withInputs(List.of(push(l.in(), List.of()))), preds);
            case SetOp s -> s.withInputs(List.of(push(s.left(), substAll(preds, zip(s.cols(), s.left().out()))),
                push(s.right(), substAll(preds, zip(s.cols(), s.right().out())))));
            case Unnest u -> split(u, preds, set(u.in().out()));
            default -> filter(r.mapInputs(i -> push(i, List.of())), preds);
        };
    }
    /** Predicates that only use the given columns go below a one-input node. */
    private static Rel split(Rel r, List<Expr> preds, Set<Col> passing) {
        var below = new ArrayList<Expr>();
        var stay = new ArrayList<Expr>();
        for (Expr e : preds) (!e.cols().isEmpty() && within(e, passing) ? below : stay).add(e);
        return filter(r.withInputs(List.of(push(r.inputs().get(0), below))), stay);
    }
    private static Rel join(Join j, List<Expr> preds) {
        Set<Col> lc = set(j.left().out()), rc = set(j.right().out());
        var l = new ArrayList<Expr>();
        var r = new ArrayList<Expr>();
        var on = new ArrayList<Expr>();
        var above = new ArrayList<Expr>();
        switch (j.kind()) {
            case INNER -> {
                for (Expr e : concat(Expr.conjuncts(j.on()), preds)) {
                    if (pinned(e)) on.add(e);
                    else if (within(e, lc)) l.add(e);
                    else if (within(e, rc)) r.add(e);
                    else on.add(e);
                }
            }
            case FULL -> {
                on.addAll(Expr.conjuncts(j.on()));
                above.addAll(preds);
            }
            default -> {
                for (Expr e : preds) (within(e, lc) ? l : above).add(e);
                boolean right = j.kind() == JoinKind.LEFT || j.kind() == JoinKind.SINGLE || j.kind() == JoinKind.SEMI || j.kind() == JoinKind.ANTI;
                for (Expr e : Expr.conjuncts(j.on())) {
                    if (pinned(e)) on.add(e);
                    else if (right && within(e, rc)) r.add(e);
                    else if (j.kind() == JoinKind.SEMI && within(e, lc)) l.add(e);
                    else on.add(e);
                }
            }
        }
        // For MARK a constant NULL in ON matters, for the others within(e, {}) put constants on one side, which is equivalent.
        return filter(new Join(j.kind(), push(j.left(), l), push(j.right(), r), Expr.and(on), j.mark(), j.dependent()), above);
    }

    /** Outer joins whose padded rows a later predicate throws away become inner (or one-sided) joins. */
    static Rel simplifyOuter(Rel r) { return outer(r, List.of()); }
    private static Rel outer(Rel r, List<Expr> preds) {
        switch (r) {
            case Filter f -> { return new Filter(outer(f.in(), concat(preds, Expr.conjuncts(f.pred()))), f.pred()); }
            case Project p -> { return p.withInputs(List.of(outer(p.in(), substAll(preds, zip(p.cols(), p.exprs()))))); }
            case Sort s -> { return s.withInputs(List.of(outer(s.in(), preds))); }
            case Aggregate a -> {
                var below = new ArrayList<Expr>();
                for (Expr e : preds) if (!e.cols().isEmpty() && within(e, set(a.keys()))) below.add(e);
                return a.withInputs(List.of(outer(a.in(), substAll(below, zip(a.keys(), a.keyExprs())))));
            }
            case Join j -> {
                JoinKind k = j.kind();
                Set<Col> lc = set(j.left().out()), rc = set(j.right().out());
                Rel left = j.left(), right = j.right();
                boolean rejL = preds.stream().anyMatch(e -> rejectsNull(e, lc)), rejR = preds.stream().anyMatch(e -> rejectsNull(e, rc));
                if (k == JoinKind.LEFT && rejR) k = JoinKind.INNER;
                if (k == JoinKind.ASOF_LEFT && rejR) k = JoinKind.ASOF;
                if (k == JoinKind.FULL && rejL && rejR) k = JoinKind.INNER;
                else if (k == JoinKind.FULL && rejL) k = JoinKind.LEFT;
                else if (k == JoinKind.FULL && rejR) { k = JoinKind.LEFT; left = j.right(); right = j.left(); }
                var on = Expr.conjuncts(j.on());
                List<Expr> toL = k == JoinKind.FULL ? List.of() : k == JoinKind.INNER || k == JoinKind.SEMI || k == JoinKind.ASOF ? concat(preds, on) : preds;
                List<Expr> toR = switch (k) { case INNER -> concat(preds, on); case FULL, MARK -> List.of(); default -> on; };
                return new Join(k, outer(left, toL), outer(right, toR), j.on(), j.mark(), j.dependent());
            }
            default -> { return r.mapInputs(i -> outer(i, List.of())); }
        }
    }

    /** New predicates implied by equalities: a = b and a < 5 give b < 5; a = b and b = c give a = c. */
    static Rel transitivity(Rel r) {
        if (r instanceof Join j && j.kind() == JoinKind.INNER) {
            var preds = new ArrayList<Expr>();
            Rel n = region(j, preds);
            var known = new LinkedHashSet<>(preds);
            var add = new ArrayList<Expr>(derive(known));
            return filter(n, add);
        }
        if (r instanceof Join j && (j.kind() == JoinKind.LEFT || j.kind() == JoinKind.SEMI || j.kind() == JoinKind.ANTI)) {
            Rel l = transitivity(j.left()), n = transitivity(j.right());
            var known = new LinkedHashSet<>(Expr.conjuncts(j.on()));
            leafPreds(j.left(), known);
            var rc = set(j.right().out());
            var on = new ArrayList<>(Expr.conjuncts(j.on()));
            for (Expr e : derive(known)) if (within(e, rc)) on.add(e);
            return new Join(j.kind(), l, n, Expr.and(on), j.mark(), false);
        }
        return r.mapInputs(Pushdown::transitivity);
    }
    private static Rel region(Rel r, List<Expr> preds) {
        if (r instanceof Join j && j.kind() == JoinKind.INNER) {
            preds.addAll(Expr.conjuncts(j.on()));
            return new Join(j.kind(), region(j.left(), preds), region(j.right(), preds), j.on(), null, false);
        }
        var known = new LinkedHashSet<Expr>();
        leafPreds(r, known);
        preds.addAll(known);
        return transitivity(r);
    }
    private static void leafPreds(Rel r, Set<Expr> into) {
        if (r instanceof Filter f) {
            into.addAll(Expr.conjuncts(f.pred()));
            leafPreds(f.in(), into);
        } else if (r instanceof Scan s) {
            into.addAll(Expr.conjuncts(s.filter()));
        }
    }
    private static Set<Expr> derive(Set<Expr> known) {
        var classes = new ArrayList<LinkedHashSet<Col>>();
        for (Expr e : known) {
            if (!(e instanceof Call c) || !c.fn().equals("=") || !(c.args().get(0) instanceof Col a) || !(c.args().get(1) instanceof Col b)) continue;
            if (!a.type().equals(b.type())) continue;
            var merged = new LinkedHashSet<>(List.of(a, b));
            classes.removeIf(k -> {
                if (!k.contains(a) && !k.contains(b)) return false;
                merged.addAll(k);
                return true;
            });
            classes.add(merged);
        }
        var out = new LinkedHashSet<Expr>();
        for (var k : classes) {
            var list = List.copyOf(k);
            for (int i = 0; i < list.size() && list.size() <= 6; i++) {
                for (int j = i + 1; j < list.size(); j++) {
                    Expr e = Expr.bool("=", list.get(i), list.get(j));
                    if (!known.contains(e) && !known.contains(Expr.bool("=", list.get(j), list.get(i)))) out.add(e);
                }
            }
            for (Expr e : known) {
                if (!(e instanceof Call c) || !isCmp(c.fn()) || pinned(e)) continue;
                boolean left = c.args().get(0) instanceof Col x && k.contains(x) && c.args().get(1) instanceof Const;
                boolean right = c.args().get(1) instanceof Col y && k.contains(y) && c.args().get(0) instanceof Const;
                if (!left && !right) continue;
                for (Col col : list) {
                    Expr n = left ? Expr.bool(c.fn(), col, c.args().get(1)) : Expr.bool(c.fn(), c.args().get(0), col);
                    if (!known.contains(n)) out.add(n);
                }
            }
        }
        return out;
    }
}
