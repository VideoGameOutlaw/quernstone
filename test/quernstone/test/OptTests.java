package quernstone.test;

import java.util.ArrayList;
import java.util.List;
import quernstone.db.TableData;
import quernstone.db.TableStats;
import quernstone.exec.Settings;
import quernstone.opt.JoinOrder;
import quernstone.opt.Optimizer;
import quernstone.opt.Unnester;
import quernstone.opt.Validator;
import quernstone.plan.Expr;
import quernstone.plan.Expr.*;
import quernstone.plan.Ids;
import quernstone.plan.Rel;
import quernstone.plan.Rel.*;
import quernstone.type.Type;
import quernstone.vec.Batch;

/** Plan-shape tests: what the optimiser must and must not do to hand-built plans. */
final class OptTests {
    record Fake(String name, List<String> names, double n) implements TableData {
        public List<Type> types() { return names.stream().map(x -> Type.BIGINT).toList(); }
        public long rows() { return (long) n; }
        public int morsels() { return 0; }
        public Batch[] morsel(int m, int[] cols, List<ZonePred> p) { return new Batch[0]; }
        public TableStats stats() {
            return new TableStats(n, names.stream().map(x -> new TableStats.ColStats(x.equals("k") ? n : Math.min(n, 10), 0, new double[] {0, 25, 50, 75, 100})).toList());
        }
    }
    static Scan scan(String t, double n) {
        var f = new Fake(t, List.of("k", "v"), n);
        return new Scan(f, List.of(Ids.col(t + ".k", Type.BIGINT), Ids.col(t + ".v", Type.BIGINT)), new int[] {0, 1}, Expr.TRUE);
    }
    static Expr eq(Expr a, Expr b) { return Expr.bool("=", a, b); }
    static Const num(long v) { return new Const(v, Type.BIGINT); }
    static Rel inner(Rel l, Rel r, Expr on) { return new Join(JoinKind.INNER, l, r, on, null, false); }
    static int count(Rel r, Class<?> k) {
        int n = k.isInstance(r) ? 1 : 0;
        for (Rel i : r.inputs()) n += count(i, k);
        return n;
    }
    static Rel opt(Rel r, String... off) {
        Settings s = new Settings();
        s.disabledRules.addAll(List.of(off));
        var o = Optimizer.optimize(r, s);
        Validator.check(o.plan());
        T.eq(r.out(), o.plan().out());
        return o.plan();
    }
    static AggCall agg(String fn, Type t, Expr... a) { return new AggCall(fn, false, List.of(a), null, List.of(), t); }

    /** Counts csg-cmp pairs for relations 0..n-1 joined along the given edges. */
    static int pairs(int n, int[][] edges) {
        var leaves = new ArrayList<Rel>();
        for (int i = 0; i < n; i++) leaves.add(scan("r" + i, 10));
        var on = new ArrayList<Expr>();
        for (int[] e : edges) on.add(eq(leaves.get(e[0]).out().get(0), leaves.get(e[1]).out().get(0)));
        var known = new java.util.HashSet<Long>();
        for (int i = 0; i < n; i++) known.add(1L << i);
        var seen = new java.util.HashSet<List<Long>>();
        T.check(new JoinOrder(leaves, on).enumerate(known::contains, (a, b) -> {
            T.check((a & b) == 0 && known.contains(a) && known.contains(b), "parts must exist before their union");
            T.check(seen.add(List.of(Math.min(a, b), Math.max(a, b))), "pair emitted twice");
            known.add(a | b);
        }), "work limit");
        return seen.size();
    }

    static void all() {
        T.test("opt: DPhyp emits exactly the known number of pairs", () -> {
            for (int n = 2; n <= 9; n++) {
                int[][] chain = new int[n - 1][], star = new int[n - 1][];
                var clique = new ArrayList<int[]>();
                for (int i = 0; i + 1 < n; i++) {
                    chain[i] = new int[] {i, i + 1};
                    star[i] = new int[] {0, i + 1};
                    for (int j = i + 1; j < n; j++) clique.add(new int[] {i, j});
                }
                T.eq((n * n * n - n) / 6, pairs(n, chain));
                T.eq((n - 1) * (1 << (n - 2)), pairs(n, star));
                T.eq((int) ((Math.round(Math.pow(3, n)) - (1 << (n + 1)) + 1) / 2), pairs(n, clique.toArray(int[][]::new)));
            }
        });
        T.test("opt: correlated scalar count becomes a left join with zero", () -> {
            Scan a = scan("a", 100), b = scan("b", 100);
            Col c = Ids.col("cnt", Type.BIGINT);
            Rel sub = new Aggregate(new Filter(b, eq(b.cols().get(0), a.cols().get(0))), List.of(), List.of(), List.of(c), List.of(agg("count", Type.BIGINT)));
            Col x = Ids.col("x", Type.BIGINT);
            Rel q = new Project(a, List.of(x), List.of(new Subquery(SubKind.SCALAR, sub, List.of(), null, Type.BIGINT)));
            Rel u = Unnester.unnest(q);
            Validator.check(u);
            T.check(u.free().isEmpty(), "free columns");
            T.eq(1, count(u, Join.class));
            T.eq(JoinKind.LEFT, ((Join) u.inputs().get(0)).kind());
            opt(q);
            opt(q, "unnest_substitute");
        });
        T.test("opt: every correlated operator unnests to a valid plan", () -> {
            for (int kind = 0; kind < 14; kind++) {
                Scan a = scan("a", 100), b = scan("b", 100), d = scan("d", 10);
                Col ak = a.cols().get(0), bk = b.cols().get(0), bv = b.cols().get(1);
                Expr cmp = Expr.bool("<", bk, ak);
                Rel f = new Filter(b, cmp);
                Rel sub = switch (kind) {
                    case 0 -> f;
                    case 1 -> new Limit(new Sort(f, List.of(new SortKey(bv, true, false))), 2, 1);
                    case 2 -> new Join(JoinKind.LEFT, d, f, Expr.TRUE, null, false);
                    case 3 -> new Join(JoinKind.FULL, f, d, eq(bk, d.cols().get(0)), null, false);
                    case 4 -> new Join(JoinKind.ANTI, d, f, eq(bk, d.cols().get(0)), null, false);
                    case 5 -> new Join(JoinKind.MARK, d, f, eq(bk, d.cols().get(0)), Ids.col("m", Type.BOOLEAN), false);
                    case 6 -> new SetOp(SetKind.EXCEPT, List.of(Ids.copy(bk), Ids.copy(bv)), f, d);
                    case 7 -> new Window(f, List.of(Ids.col("w", Type.BIGINT)), List.of(new WinCall("row_number", false, List.of(), null, List.of(bv), List.of(), Frame.DEFAULT, false, Type.BIGINT)));
                    case 8 -> new Values(List.of(Ids.col("p", Type.BIGINT)), List.of(List.<Expr>of(ak), List.<Expr>of(num(3))));
                    case 9 -> new Aggregate(f, List.of(Ids.col("g", Type.BIGINT)), List.of(bv), List.of(Ids.col("s", Type.BIGINT)), List.of(agg("sum", Type.BIGINT, bk)));
                    case 10 -> {
                        int id = Ids.next();
                        Col r = Ids.col("r", Type.BIGINT), p = Ids.col("p", Type.BIGINT), n = Ids.col("n", Type.BIGINT);
                        Rel step = new Project(new Filter(new RecursiveRef(id, List.of(p)), Expr.bool("<", p, ak)), List.of(n), List.of(Expr.call("+", Type.BIGINT, p, num(1))));
                        yield new Recursive(id, List.of(r), new Project(b, List.of(Ids.copy(bk)), List.of(bk)), step, false);
                    }
                    case 11 -> new Shared(new SharedDef(Ids.next(), f), List.of(Ids.copy(bk), Ids.copy(bv)));
                    case 12 -> new Project(new Aggregate(f, List.of(), List.of(), List.of(Ids.col("c", Type.BIGINT)), List.of(agg("count", Type.BIGINT))), List.of(Ids.col("z", Type.BIGINT)), List.of(ak));
                    default -> new Filter(d, new Subquery(SubKind.EXISTS, new Filter(b, Expr.and(cmp, eq(bv, d.cols().get(1)))), List.of(), null, Type.BOOLEAN));
                };
                for (JoinKind k : List.of(JoinKind.INNER, JoinKind.LEFT)) {
                    Rel q = new Join(k, a, sub, Expr.TRUE, null, true);
                    Rel u = Unnester.unnest(q);
                    Validator.check(u);
                    T.check(u.free().isEmpty(), "free columns in " + kind);
                    opt(q);
                    opt(q, Optimizer.RULES.toArray(String[]::new));
                }
            }
        });
        T.test("opt: input plans are left untouched", () -> {
            Scan a = scan("a", 100), b = scan("b", 5);
            var def = new SharedDef(Ids.next(), new Filter(b, eq(b.cols().get(0), num(1))));
            Rel before = def.plan;
            opt(inner(a, new Shared(def, List.of(Ids.col("x", Type.BIGINT), Ids.col("y", Type.BIGINT))), Expr.TRUE));
            T.check(def.plan == before, "shared definition was replaced");
        });
        T.test("opt: transitivity carries a range across an equality", () -> {
            Scan a = scan("a", 1000), b = scan("b", 1000);
            Rel q = new Filter(inner(a, b, eq(a.cols().get(0), b.cols().get(0))), Expr.bool("<", a.cols().get(0), num(5)));
            String p = Optimizer.explain(opt(q), null);
            T.check(p.contains("(b.k#" + b.cols().get(0).id() + " < 5)") && p.contains("(a.k#" + a.cols().get(0).id() + " < 5)"), p);
            T.check(!Optimizer.explain(opt(q, "predicate_transitivity"), null).contains("(b.k#" + b.cols().get(0).id() + " < 5)"), "toggle");
        });
        T.test("opt: outer joins simplify only under null-rejecting predicates", () -> {
            Scan a = scan("a", 100), b = scan("b", 100);
            Rel j = new Join(JoinKind.LEFT, a, b, eq(a.cols().get(0), b.cols().get(0)), null, false);
            T.check(!Optimizer.explain(opt(new Filter(j, Expr.bool(">", b.cols().get(1), num(0)))), null).contains("LEFT"), "should be inner");
            T.check(Optimizer.explain(opt(new Filter(j, Expr.bool("is_null", b.cols().get(1)))), null).contains("LEFT"), "must stay left");
            T.check(Optimizer.explain(opt(new Filter(j, Expr.bool("is_not_distinct", b.cols().get(1), a.cols().get(1)))), null).contains("LEFT"), "must stay left");
        });
        T.test("opt: the small side is built, the selective join comes first", () -> {
            Scan f = scan("fact", 1_000_000), d = scan("dim", 10), e = scan("big", 500_000);
            Rel q = inner(inner(f, e, eq(f.cols().get(0), e.cols().get(0))), d, eq(f.cols().get(1), d.cols().get(0)));
            String p = Optimizer.explain(opt(q), null);
            T.check(p.indexOf("Scan dim") > 0 && p.indexOf("Scan fact") > 0, p);
            Rel small = opt(inner(d, f, eq(f.cols().get(1), d.cols().get(0))));
            Rel n = small;
            while (!(n instanceof Join)) n = n.inputs().get(0);
            T.eq("dim", ((Scan) ((Join) n).right()).table().name());
        });
        T.test("opt: identical aggregates are shared", () -> {
            var fake = new Fake("t", List.of("k", "v"), 100);
            List<Rel> parts = new ArrayList<>();
            List<Col> outs = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                Col k = Ids.col("k", Type.BIGINT), v = Ids.col("v", Type.BIGINT), g = Ids.col("g", Type.BIGINT), s = Ids.col("s", Type.BIGINT);
                parts.add(new Aggregate(new Scan(fake, List.of(k, v), new int[] {0, 1}, Expr.TRUE), List.of(g), List.of(v), List.of(s), List.of(agg("sum", Type.BIGINT, k))));
                outs.add(s);
            }
            Rel q = inner(parts.get(0), parts.get(1), Expr.bool("<", outs.get(0), outs.get(1)));
            T.eq(2, count(opt(q), Shared.class));
            T.eq(0, count(opt(q, "common_subplan"), Shared.class));
        });
        T.test("opt: a failing cast is not evaluated earlier than written", () -> {
            Scan a = scan("a", 100), b = scan("b", 100);
            Expr risky = eq(new Cast(new Cast(a.cols().get(0), Type.VARCHAR, false), Type.BIGINT, false), num(1));
            Rel q = new Filter(inner(a, b, eq(a.cols().get(0), b.cols().get(0))), risky);
            Rel n = opt(q);
            while (!(n instanceof Filter) && !(n instanceof Join)) n = n.inputs().get(0);
            T.check(n instanceof Filter, Optimizer.explain(n, null));
        });
    }
}
