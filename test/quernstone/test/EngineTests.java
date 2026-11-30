package quernstone.test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;
import quernstone.db.TableData;
import quernstone.db.TableStats;
import quernstone.exec.Engine;
import quernstone.exec.Settings;
import quernstone.plan.Expr;
import quernstone.plan.Expr.*;
import quernstone.plan.Ids;
import quernstone.plan.Rel;
import quernstone.plan.Rel.*;
import quernstone.type.Type;
import quernstone.vec.Batch;
import quernstone.vec.Vec;

/** Hand-built plans whose answers are computed independently with Java collections. */
final class EngineTests {
    private record Mem(String name, List<String> names, List<Type> types, List<Vec> cols, long rows) implements TableData {
        public int morsels() { return (int) ((rows + 4095) / 4096); }
        public Batch[] morsel(int m, int[] idx, List<ZonePred> preds) {
            var r = new ArrayList<Batch>();
            for (int from = m * 4096; from < Math.min(rows, (m + 1) * 4096L); from += Vec.SIZE) {
                int n = (int) Math.min(Vec.SIZE, rows - from);
                int[] sel = new int[n];
                for (int i = 0; i < n; i++) sel[i] = from + i;
                Vec[] v = new Vec[idx.length];
                for (int c = 0; c < v.length; c++) v[c] = cols.get(idx[c]).take(sel, n);
                r.add(new Batch(v, n));
            }
            return r.toArray(Batch[]::new);
        }
        public TableStats stats() { return null; }
    }
    private static Scan scan(Object[][] rows, Type... types) {
        var cols = new ArrayList<Col>();
        var vecs = new ArrayList<Vec>();
        int[] idx = new int[types.length];
        for (int c = 0; c < types.length; c++) {
            int x = c;
            idx[c] = c;
            cols.add(Ids.col("c" + c, types[c]));
            vecs.add(Vec.fromBoxed(types[c], Arrays.stream(rows).map(r -> r[x]).toList().stream().toList()));
        }
        return new Scan(new Mem("t", cols.stream().map(Col::name).toList(), List.of(types), vecs, rows.length), cols, idx, Expr.TRUE);
    }
    private static Object[][] data(int n, int keys, long seed) {
        var r = new Random(seed);
        Object[][] d = new Object[n][];
        for (int i = 0; i < n; i++) d[i] = new Object[] {r.nextInt(10) == 0 ? null : (Object) (long) r.nextInt(keys), (long) i, "s" + r.nextInt(50)};
        return d;
    }
    private static final Type[] T3 = {Type.BIGINT, Type.BIGINT, Type.VARCHAR};
    private static List<String> rows(Rel plan, Settings s) {
        var r = new ArrayList<String>();
        for (Batch b : Engine.execute(plan, s).batches()) for (int i = 0; i < b.n; i++) {
            var row = new ArrayList<Object>();
            for (Vec v : b.cols) row.add(v.get(i));
            r.add(row.toString());
        }
        return r;
    }
    private static List<String> sorted(List<String> l) { var r = new ArrayList<>(l); r.sort(null); return r; }
    private static Settings small(Path tmp) {
        Settings s = new Settings();
        s.memoryLimit = 200_000;
        s.tempDir = tmp;
        return s;
    }
    private static void temp(java.util.function.Consumer<Path> f) throws Exception {
        Path tmp = Files.createTempDirectory("quern-engine");
        try {
            f.accept(tmp);
            try (var l = Files.list(tmp)) { T.eq(0L, l.count()); }
        } finally { Files.deleteIfExists(tmp); }
    }

    static void all() {
        Object[][] a = data(30_000, 9_000, 1), b = data(25_000, 9_000, 2);
        Scan sa = scan(a, T3), sb = scan(b, T3);
        Expr on = Expr.bool("=", sa.cols().get(0), sb.cols().get(0));
        T.test("engine: hash joins of every kind, in memory and spilled", () -> temp(tmp -> {
            var byKey = new HashMap<Object, List<Object[]>>();
            for (Object[] r : b) if (r[0] != null) byKey.computeIfAbsent(r[0], k -> new ArrayList<>()).add(r);
            for (JoinKind k : List.of(JoinKind.INNER, JoinKind.LEFT, JoinKind.FULL, JoinKind.SEMI, JoinKind.ANTI)) {
                var want = new ArrayList<String>();
                var usedKeys = new HashSet<Object>();
                for (Object[] l : a) {
                    List<Object[]> m = l[0] == null ? List.of() : byKey.getOrDefault(l[0], List.of());
                    usedKeys.add(l[0]);
                    if (k == JoinKind.SEMI || k == JoinKind.ANTI) { if (m.isEmpty() == (k == JoinKind.ANTI)) want.add(Arrays.toString(l)); continue; }
                    for (Object[] r : m) { var x = new ArrayList<>(Arrays.asList(l)); x.addAll(Arrays.asList(r)); want.add(x.toString()); }
                    if (m.isEmpty() && k != JoinKind.INNER) { var x = new ArrayList<>(Arrays.asList(l)); x.addAll(Arrays.asList(null, null, null)); want.add(x.toString()); }
                }
                if (k == JoinKind.FULL) for (Object[] r : b) if (r[0] == null || !usedKeys.contains(r[0])) {
                    var x = new ArrayList<Object>(Arrays.asList(null, null, null));
                    x.addAll(Arrays.asList(r));
                    want.add(x.toString());
                }
                Rel j = new Join(k, sa, sb, on, null, false);
                T.eq(sorted(want), sorted(rows(j, new Settings())));
                var res = Engine.execute(j, small(tmp));
                T.check(res.profile().spilledBytes.sum() > 0, k + " did not spill");
                T.eq(sorted(want), sorted(rows(j, small(tmp))));
            }
        }));
        T.test("engine: one dominating join key still joins under the limit", () -> temp(tmp -> {
            Object[][] d = new Object[20_000][], e = new Object[40][];
            for (int i = 0; i < d.length; i++) d[i] = new Object[] {7L, (long) i, "pad" + i};
            for (int i = 0; i < e.length; i++) e[i] = new Object[] {7L, (long) i, "x"};
            Scan sd = scan(d, T3), se = scan(e, T3);
            Col n = Ids.col("n", Type.BIGINT);
            Rel j = new Aggregate(new Join(JoinKind.INNER, se, sd, Expr.bool("=", se.cols().get(0), sd.cols().get(0)), null, false), List.of(), List.of(), List.of(n),
                List.of(new AggCall("count_star", false, List.of(), null, List.of(), Type.BIGINT)));
            T.eq(List.of("[800000]"), rows(j, small(tmp)));
        }));
        T.test("engine: aggregates agree with a map, in memory and spilled", () -> temp(tmp -> {
            var want = new HashMap<Object, long[]>();
            var distinct = new HashMap<Object, HashSet<Object>>();
            for (Object[] r : a) {
                long[] w = want.computeIfAbsent(r[0], k -> new long[] {0, 0, Long.MIN_VALUE});
                w[0]++;
                w[1] += (Long) r[1];
                w[2] = Math.max(w[2], (Long) r[1]);
                distinct.computeIfAbsent(r[0], k -> new HashSet<>()).add(r[2]);
            }
            var expect = new ArrayList<String>();
            want.forEach((k, w) -> expect.add("[" + k + ", " + w[0] + ", " + w[1] + ", " + w[2] + ", " + distinct.get(k).size() + "]"));
            Col k = Ids.col("k", Type.BIGINT);
            List<Expr> arg = List.of(sa.cols().get(1));
            var calls = List.of(new AggCall("count_star", false, List.of(), null, List.of(), Type.BIGINT), new AggCall("sum", false, arg, null, List.of(), Type.BIGINT),
                new AggCall("max", false, arg, null, List.of(), Type.BIGINT), new AggCall("count", true, List.of(sa.cols().get(2)), null, List.of(), Type.BIGINT));
            Rel g = new Aggregate(sa, List.of(k), List.of(sa.cols().get(0)), calls.stream().map(c -> Ids.col(c.fn(), Type.BIGINT)).toList(), calls);
            T.eq(sorted(expect), sorted(rows(g, new Settings())));
            T.check(Engine.execute(g, small(tmp)).profile().spilledBytes.sum() > 0, "did not spill");
            T.eq(sorted(expect), sorted(rows(g, small(tmp))));
        }));
        T.test("engine: sort and top-N, in memory and spilled", () -> temp(tmp -> {
            var keys = List.of(new SortKey(sa.cols().get(0), true, false), new SortKey(sa.cols().get(1), false, false));
            var want = new ArrayList<>(Arrays.asList(a));
            want.sort((x, y) -> {
                if (x[0] == null || y[0] == null) { if (x[0] != y[0]) return x[0] == null ? 1 : -1; } else if (!x[0].equals(y[0])) return ((Long) y[0]).compareTo((Long) x[0]);
                return ((Long) x[1]).compareTo((Long) y[1]);
            });
            List<String> w = want.stream().map(Arrays::toString).toList();
            Rel s = new Sort(sa, keys);
            T.eq(w, rows(s, new Settings()));
            T.check(Engine.execute(s, small(tmp)).profile().spilledBytes.sum() > 0, "did not spill");
            T.eq(w, rows(s, small(tmp)));
            T.eq(w.subList(5, 105), rows(new Limit(s, 100, 5), new Settings()));
        }));
        T.test("engine: ternary mark, single and as-of joins", () -> {
            Scan l = scan(new Object[][] {{1L}, {2L}, {null}}, Type.BIGINT);
            for (var c : List.of(List.of(1L, 3L), Arrays.asList(1L, null), List.<Long>of())) {
                Object[][] d = new Object[c.size()][];
                for (int i = 0; i < d.length; i++) d[i] = new Object[] {c.get(i)};
                Scan r = scan(d, Type.BIGINT);
                Rel m = new Join(JoinKind.MARK, l, r, Expr.bool("=", l.cols().get(0), r.cols().get(0)), Ids.col("m", Type.BOOLEAN), false);
                String no = c.stream().anyMatch(v -> v == null) ? "null" : "false", unknown = c.isEmpty() ? "false" : "null";
                T.eq(List.of("[1, " + (c.isEmpty() ? "false" : "true") + "]", "[2, " + no + "]", "[null, " + unknown + "]"), rows(m, new Settings()));
                Rel lt = new Join(JoinKind.MARK, l, r, Expr.bool("<", l.cols().get(0), r.cols().get(0)), Ids.col("m", Type.BOOLEAN), false);
                String one = c.isEmpty() ? "false" : c.stream().anyMatch(v -> v == null) ? "null" : "true";
                T.eq(List.of("[1, " + one + "]", "[2, " + one + "]", "[null, " + unknown + "]"), rows(lt, new Settings()));
            }
            Scan two = scan(new Object[][] {{1L}, {1L}}, Type.BIGINT);
            T.fails("more than one row", () -> rows(new Join(JoinKind.SINGLE, l, two, Expr.bool("=", l.cols().get(0), two.cols().get(0)), null, false), new Settings()));
            Object[][] big = data(3000, 20, 5);
            Scan p = scan(a, T3), q = scan(big, T3);
            var trees = new HashMap<Object, TreeMap<Long, Object[]>>();
            for (Object[] x : big) if (x[0] != null) trees.computeIfAbsent(x[0], k -> new TreeMap<>()).put((Long) x[1], x);
            var want = new ArrayList<String>();
            for (Object[] x : a) {
                var tree = x[0] == null ? null : trees.get(x[0]);
                var e = tree == null ? null : tree.floorEntry((Long) x[1]);
                var row = new ArrayList<>(Arrays.asList(x));
                row.addAll(e == null ? Arrays.asList(null, null, null) : Arrays.asList(e.getValue()));
                want.add(row.toString());
            }
            Rel as = new Join(JoinKind.ASOF_LEFT, p, q, Expr.and(Expr.bool("=", p.cols().get(0), q.cols().get(0)), Expr.bool(">=", p.cols().get(1), q.cols().get(1))), null, false);
            T.eq(sorted(want), sorted(rows(as, new Settings())));
        });
        T.test("engine: window frames agree with brute force", () -> {
            var rnd = new Random(9);
            Object[][] d = new Object[300][];
            for (int i = 0; i < d.length; i++) d[i] = new Object[] {(long) rnd.nextInt(6), rnd.nextInt(8) == 0 ? null : (Object) (long) rnd.nextInt(20), (long) i};
            Scan s = scan(d, Type.BIGINT, Type.BIGINT, Type.BIGINT);
            SortKey key = new SortKey(s.cols().get(2), false, false);
            for (int back = 0; back < 4; back++) for (Exclude ex : List.of(Exclude.NONE, Exclude.CURRENT_ROW)) {
                Frame f = new Frame(FrameMode.ROWS, new Bound(BoundKind.PRECEDING, new Const((long) back, Type.BIGINT)), new Bound(BoundKind.FOLLOWING, new Const(1L, Type.BIGINT)), ex);
                List<Expr> arg = List.of(s.cols().get(1));
                var calls = new ArrayList<WinCall>();
                for (String fn : List.of("sum", "min", "count")) calls.add(new WinCall(fn, true, arg, null, List.of(s.cols().get(0)), List.of(key), f, false, Type.BIGINT));
                calls.add(new WinCall("row_number", false, List.of(), null, List.of(s.cols().get(0)), List.of(key), null, false, Type.BIGINT));
                var want = new ArrayList<String>();
                for (Object[] r : d) {
                    var part = Arrays.stream(d).filter(x -> x[0].equals(r[0])).toList();
                    int at = part.indexOf(r);
                    var in = new ArrayList<Long>();
                    for (int j = Math.max(0, at - back); j <= Math.min(part.size() - 1, at + 1); j++) if ((ex == Exclude.NONE || j != at) && part.get(j)[1] != null) in.add((Long) part.get(j)[1]);
                    var row = new ArrayList<>(Arrays.asList(r));
                    row.add(in.isEmpty() ? null : (Object) in.stream().mapToLong(x -> x).sum());
                    row.add(in.isEmpty() ? null : (Object) in.stream().mapToLong(x -> x).min().getAsLong());
                    row.add((long) in.size());
                    row.add((long) at + 1);
                    want.add(row.toString());
                }
                Rel w = new Window(s, calls.stream().map(c -> Ids.col(c.fn(), Type.BIGINT)).toList(), calls);
                T.eq(want, rows(w, new Settings()));
            }
        });
        T.test("engine: recursion, set operations, unnest and limit", () -> {
            Col n = Ids.col("n", Type.BIGINT), ref = Ids.col("n", Type.BIGINT), next = Ids.col("n", Type.BIGINT);
            int id = Ids.next();
            Rel base = new Values(List.of(Ids.col("n", Type.BIGINT)), List.of(List.of(new Const(1L, Type.BIGINT))));
            Rel step = new Project(new Filter(new RecursiveRef(id, List.of(ref)), Expr.bool("<", ref, new Const(1000L, Type.BIGINT))), List.of(next),
                List.of(Expr.call("+", Type.BIGINT, ref, new Const(1L, Type.BIGINT))));
            Rel rec = new Recursive(id, List.of(n), base, step, false);
            Col c = Ids.col("s", Type.BIGINT);
            T.eq(List.of("[500500]"), rows(new Aggregate(rec, List.of(), List.of(), List.of(c), List.of(new AggCall("sum", false, List.of(n), null, List.of(), Type.BIGINT))), new Settings()));
            T.eq(10, rows(new Limit(rec, 10, 0), new Settings()).size());
            Scan x = scan(new Object[][] {{1L}, {1L}, {1L}, {null}, {2L}}, Type.BIGINT), y = scan(new Object[][] {{1L}, {null}, {3L}}, Type.BIGINT);
            List<Col> out = List.of(Ids.col("o", Type.BIGINT));
            T.eq(List.of("[1]", "[null]"), sorted(rows(new SetOp(SetKind.INTERSECT, out, x, y), new Settings())));
            T.eq(List.of("[1]", "[1]", "[2]"), sorted(rows(new SetOp(SetKind.EXCEPT_ALL, out, x, y), new Settings())));
            T.eq(List.of("[2]"), rows(new SetOp(SetKind.EXCEPT, out, x, y), new Settings()));
            Scan ls = scan(new Object[][] {{List.of(4L, 5L)}, {List.of()}, {null}}, Type.list(Type.BIGINT));
            T.eq(List.of("[[4, 5], 4, 1]", "[[4, 5], 5, 2]", "[[], null, null]", "[null, null, null]"),
                rows(new Unnest(ls, List.of(ls.cols().get(0)), List.of(Ids.col("e", Type.BIGINT)), Ids.col("i", Type.BIGINT), true), new Settings()));
        });
        T.test("engine: an error in a worker reaches the caller", () -> {
            Expr bad = new Cast(sa.cols().get(2), Type.BIGINT, false);
            T.fails("", () -> rows(new Project(sa, List.of(Ids.col("x", Type.BIGINT)), List.of(bad)), new Settings()));
        });
    }
}
