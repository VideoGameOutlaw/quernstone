package quernstone.opt;

import static quernstone.opt.RelUtil.*;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import quernstone.exec.expr.Scalars;
import quernstone.plan.Expr;
import quernstone.plan.Expr.*;
import quernstone.plan.Rel;
import quernstone.plan.Rel.*;
import quernstone.type.Type;

/** Local rewrites that never make a plan worse. */
final class Simplify {
    private Simplify() { }

    static Rel foldConstants(Rel r) { return bottomUp(r, n -> n.mapExprs(Simplify::fold)); }

    private static Expr fold(Expr e) {
        switch (e) {
            case Call c when c.fn().equals("and") || c.fn().equals("or") -> {
                boolean and = c.fn().equals("and");
                var args = new LinkedHashSet<Expr>();
                for (Expr a : c.args()) {
                    if (a instanceof Const k && k.value() != null) {
                        if ((Boolean) k.value() != and) return and ? Expr.FALSE : Expr.TRUE;
                    } else {
                        args.add(a);
                    }
                }
                if (args.isEmpty()) return and ? Expr.TRUE : Expr.FALSE;
                return args.size() == 1 ? args.iterator().next() : new Call(c.fn(), List.copyOf(args), Type.BOOLEAN);
            }
            case Call c when c.fn().equals("not") && c.args().get(0) instanceof Call n && n.fn().equals("not") -> { return n.args().get(0); }
            case Call c when !isVolatile(c) && c.args().stream().allMatch(a -> a instanceof Const) -> { return eval(c); }
            case Cast c when c.arg().type().equals(c.type()) -> { return c.arg(); }
            case Cast c when c.arg() instanceof Const -> { return eval(c); }
            case Case c -> {
                var w = new ArrayList<Expr>();
                var t = new ArrayList<Expr>();
                Expr orElse = c.orElse();
                for (int i = 0; i < c.whens().size(); i++) {
                    Expr x = c.whens().get(i);
                    if (Expr.isTrue(x)) { orElse = c.thens().get(i); break; }
                    if (x instanceof Const) continue;
                    w.add(x);
                    t.add(c.thens().get(i));
                }
                return w.isEmpty() ? orElse : new Case(w, t, orElse, c.type());
            }
            default -> { return e; }
        }
    }
    private static Expr eval(Expr e) {
        try {
            return new Const(Scalars.eval(e), e.type());
        } catch (RuntimeException x) {
            return e;
        }
    }

    static Rel mergeFilters(Rel r) {
        return bottomUp(r, n -> {
            if (n instanceof Filter f && Expr.isTrue(f.pred())) return f.in();
            if (n instanceof Filter f && f.in() instanceof Filter g) return filter(g.in(), concat(Expr.conjuncts(g.pred()), Expr.conjuncts(f.pred())));
            return n;
        });
    }
    static Rel mergeProjects(Rel r) {
        return bottomUp(r, n -> {
            if (!(n instanceof Project p) || !(p.in() instanceof Project q)) return n;
            for (int i = 0; i < q.cols().size(); i++) {
                Expr e = q.exprs().get(i);
                if (e instanceof Col || e instanceof Const) continue;
                int uses = 0;
                for (Expr x : p.exprs()) uses += count(x, q.cols().get(i));
                if (uses > 1 || pinned(e)) return n;
            }
            return new Project(q.in(), p.cols(), substAll(p.exprs(), zip(q.cols(), q.exprs())));
        });
    }
    private static int count(Expr e, Col c) {
        int n = e.equals(c) ? 1 : 0;
        for (Expr x : e.children()) n += count(x, c);
        return n;
    }
    /** Projections that change nothing; only safe as the last step because others fix a column order. */
    static Rel dropIdentity(Rel r) {
        return bottomUp(r, n -> n instanceof Project p && p.cols().equals(p.in().out()) && p.exprs().equals(p.cols()) ? p.in() : n);
    }

    /** Order is only observable through a limit, an order-sensitive aggregate or the query result. */
    static Rel dropSorts(Rel r) { return sorts(r, true); }
    private static Rel sorts(Rel r, boolean needed) {
        if (r instanceof Sort s && !needed) return sorts(s.in(), false);
        if (r instanceof Sort s) {
            var keys = new ArrayList<SortKey>();
            var seen = new HashSet<Expr>();
            for (SortKey k : s.keys()) if (!(k.e() instanceof Const) && seen.add(k.e())) keys.add(k);
            Rel in = sorts(s.in(), false);
            return keys.isEmpty() ? in : new Sort(in, keys);
        }
        boolean below = switch (r) {
            case Filter f -> needed;
            case Project p -> needed;
            case Limit l -> true;
            case Unnest u -> needed;
            case Aggregate a -> a.aggs().stream().anyMatch(c -> !ORDER_FREE.contains(c.fn()));
            case Window w -> w.calls().stream().anyMatch(c -> c.order().isEmpty());
            case SetOp s -> needed;
            default -> false;
        };
        return r.mapInputs(i -> sorts(i, below));
    }
    private static final Set<String> ORDER_FREE = Set.of("sum", "count", "count_star", "min", "max", "bool_and", "bool_or", "approx_count_distinct");

    static Rel limits(Rel r) {
        return bottomUp(r, n -> {
            if (!(n instanceof Limit l)) return n;
            if (l.count() < 0 && l.offset() == 0) return l.in();
            if (l.in() instanceof Limit m) {
                long c = m.count() < 0 ? l.count() : l.count() < 0 ? Math.max(0, m.count() - l.offset()) : Math.max(0, Math.min(l.count(), m.count() - l.offset()));
                return new Limit(m.in(), c, m.offset() + l.offset());
            }
            return n;
        });
    }
    static Rel topN(Rel r) {
        Rel n = r;
        if (n instanceof Limit l && l.in() instanceof Project p && p.exprs().stream().noneMatch(RelUtil::pinned)) {
            n = new Project(new Limit(p.in(), l.count(), l.offset()), p.cols(), p.exprs());
        } else if (n instanceof Limit l && l.count() >= 0 && l.in() instanceof SetOp s && s.kind() == SetKind.UNION_ALL && !(s.left() instanceof Limit)) {
            long k = l.count() + l.offset();
            if (k >= 0) n = new Limit(new SetOp(s.kind(), s.cols(), new Limit(s.left(), k, 0), new Limit(s.right(), k, 0)), l.count(), l.offset());
        }
        return n.mapInputs(Simplify::topN);
    }

    static Rel pruneEmpty(Rel r) {
        return bottomUp(r, n -> {
            if (n instanceof Values) return n;
            boolean e = switch (n) {
                case Scan s -> s.filter() instanceof Const c && !Boolean.TRUE.equals(c.value());
                case Filter f -> isEmpty(f.in()) || f.pred() instanceof Const c && !Boolean.TRUE.equals(c.value());
                case Project p -> isEmpty(p.in());
                case Sort s -> isEmpty(s.in());
                case Window w -> isEmpty(w.in());
                case Unnest u -> isEmpty(u.in());
                case Limit l -> l.count() == 0 || isEmpty(l.in());
                case Aggregate a -> !a.keys().isEmpty() && isEmpty(a.in());
                case Join j -> switch (j.kind()) {
                    case INNER, ASOF, SEMI -> isEmpty(j.left()) || isEmpty(j.right());
                    case FULL -> isEmpty(j.left()) && isEmpty(j.right());
                    default -> isEmpty(j.left());
                };
                case SetOp s -> switch (s.kind()) {
                    case UNION_ALL -> isEmpty(s.left()) && isEmpty(s.right());
                    case INTERSECT, INTERSECT_ALL -> isEmpty(s.left()) || isEmpty(s.right());
                    default -> isEmpty(s.left());
                };
                default -> false;
            };
            if (e) return empty(n.out());
            if (n instanceof Join j && isEmpty(j.right())) {
                if (j.kind() == JoinKind.ANTI) return j.left();
                if (j.kind() == JoinKind.MARK) return extend(j.left(), List.of(j.mark()), List.of(Expr.FALSE));
                if (j.kind() == JoinKind.LEFT || j.kind() == JoinKind.SINGLE || j.kind() == JoinKind.ASOF_LEFT) {
                    var nulls = new ArrayList<Expr>();
                    for (Col c : j.right().out()) nulls.add(Expr.nullOf(c.type()));
                    return extend(j.left(), j.right().out(), nulls);
                }
            }
            if (n instanceof SetOp s && s.kind() == SetKind.UNION_ALL && (isEmpty(s.left()) || isEmpty(s.right()))) {
                Rel k = isEmpty(s.left()) ? s.right() : s.left();
                return new Project(k, s.cols(), List.copyOf(k.out()));
            }
            return n;
        });
    }
    private static Rel extend(Rel in, List<Col> cols, List<Expr> exprs) {
        return new Project(in, concat(in.out(), cols), concat(in.out(), exprs));
    }

    /** DISTINCT over rows that are already distinct on those columns. */
    static Rel distinct(Rel r) {
        return bottomUp(r, n -> {
            if (!isDistinct(n)) return n;
            Aggregate a = (Aggregate) n;
            Set<Expr> keys = new HashSet<>(a.keyExprs());
            return unique(a.in(), keys) ? new Project(a.in(), a.keys(), a.keyExprs()) : n;
        });
    }
    private static boolean unique(Rel r, Set<Expr> keys) {
        return switch (r) {
            case Aggregate a -> keys.containsAll(a.keys());
            case Filter f -> unique(f.in(), keys);
            case Sort s -> unique(s.in(), keys);
            case Limit l -> unique(l.in(), keys);
            case Window w -> unique(w.in(), keys);
            case Join j when j.kind() == JoinKind.SEMI || j.kind() == JoinKind.ANTI || j.kind() == JoinKind.MARK -> unique(j.left(), keys);
            case Project p -> {
                var below = new HashSet<Expr>();
                for (int i = 0; i < p.cols().size(); i++) if (keys.contains(p.cols().get(i))) below.add(p.exprs().get(i));
                yield unique(p.in(), below);
            }
            case Values v -> v.rows().size() <= 1;
            default -> false;
        };
    }
    /** Whether a match exists does not depend on duplicates: DISTINCT under the right of SEMI, ANTI and MARK is dropped. */
    static Rel semiReduction(Rel r) {
        return bottomUp(r, n -> {
            if (!(n instanceof Join j) || !isDistinct(j.right())) return n;
            if (j.kind() != JoinKind.SEMI && j.kind() != JoinKind.ANTI && j.kind() != JoinKind.MARK) return n;
            Aggregate a = (Aggregate) j.right();
            return new Join(j.kind(), j.left(), new Project(a.in(), a.keys(), a.keyExprs()), j.on(), j.mark(), false);
        });
    }
    /** The scan evaluates the filter itself and may skip whole morsels by it. */
    static Rel scanFilters(Rel r) {
        return bottomUp(r, n -> n instanceof Filter f && f.in() instanceof Scan s
            ? new Scan(s.table(), s.cols(), s.idx(), Expr.and(s.filter(), f.pred())) : n);
    }
}
