package quernstone.ref;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import quernstone.plan.Expr;
import quernstone.plan.Expr.*;
import quernstone.plan.Rel;
import quernstone.type.SqlException;
import quernstone.type.Type;
import quernstone.vec.Batch;

/**
 * Runs a bound plan with no optimisation at all: nested loops, correlated subqueries evaluated once per row, window
 * frames found by testing every row. It exists to say what the right answer is.
 */
public final class Reference {
    final Eval ev = new Eval(this);
    private final Map<Integer, List<Object[]>> working = new HashMap<>();
    private final Map<Integer, List<Object[]>> shared = new HashMap<>();

    private Reference() { }

    public static List<Object[]> run(Rel bound) { return new Reference().run(bound, new Env(null, null, null)); }

    List<Object[]> run(Rel r, Env env) {
        return switch (r) {
            case Rel.Scan s -> scan(s, env);
            case Rel.Values v -> {
                var out = new ArrayList<Object[]>();
                for (List<Expr> row : v.rows()) out.add(ev.all(row, env).toArray());
                yield out;
            }
            case Rel.Filter f -> {
                Env e = Env.of(env, f.in().out());
                var out = new ArrayList<Object[]>();
                for (Object[] row : run(f.in(), env)) if (ev.isTrue(f.pred(), e.with(row))) out.add(row);
                yield out;
            }
            case Rel.Project p -> {
                Env e = Env.of(env, p.in().out());
                var out = new ArrayList<Object[]>();
                for (Object[] row : run(p.in(), env)) out.add(ev.all(p.exprs(), e.with(row)).toArray());
                yield out;
            }
            case Rel.Join j -> join(j, env);
            case Rel.Aggregate a -> aggregate(a, env);
            case Rel.Window w -> Windows.run(this, w, run(w.in(), env), env);
            case Rel.Sort s -> {
                var rows = new ArrayList<>(run(s.in(), env));
                rows.sort(by(s.keys(), Env.of(env, s.out())));
                yield rows;
            }
            case Rel.Limit l -> {
                List<Object[]> rows = run(l.in(), env);
                int from = (int) Math.min(l.offset(), rows.size());
                int to = l.count() < 0 ? rows.size() : (int) Math.min(rows.size(), from + l.count());
                yield rows.subList(from, to);
            }
            case Rel.SetOp s -> setOp(s.kind(), run(s.left(), env), run(s.right(), env));
            case Rel.Unnest u -> unnest(u, env);
            case Rel.Shared s -> {
                List<Object[]> rows = shared.get(s.def().id);
                if (rows == null) {
                    rows = run(s.def().plan, env);
                    if (cacheable(s.def().plan)) shared.put(s.def().id, rows);
                }
                yield rows;
            }
            case Rel.Recursive c -> recursive(c, env);
            case Rel.RecursiveRef c -> working.get(c.id());
        };
    }

    /** A subplan that reads outer columns or the working table of a recursion gives a different answer each time. */
    private static boolean cacheable(Rel r) { return r.free().isEmpty() && !readsRecursion(r); }
    private static boolean readsRecursion(Rel r) {
        if (r instanceof Rel.RecursiveRef) return true;
        if (r instanceof Rel.Shared s && readsRecursion(s.def().plan)) return true;
        for (Expr e : r.exprs()) if (exprReads(e)) return true;
        for (Rel i : r.inputs()) if (readsRecursion(i)) return true;
        return false;
    }
    private static boolean exprReads(Expr e) {
        if (e instanceof Subquery s && readsRecursion(s.plan())) return true;
        for (Expr c : e.children()) if (exprReads(c)) return true;
        return false;
    }

    Comparator<Object[]> by(List<SortKey> keys, Env e) {
        return (a, b) -> {
            for (SortKey k : keys) {
                int c = Order.keyed(ev.eval(k.e(), e.with(a)), ev.eval(k.e(), e.with(b)), k.desc(), k.nullsFirst());
                if (c != 0) return c;
            }
            return 0;
        };
    }

    private List<Object[]> scan(Rel.Scan s, Env env) {
        Env e = Env.of(env, s.cols());
        var out = new ArrayList<Object[]>();
        for (int m = 0; m < s.table().morsels(); m++) for (Batch b : s.table().morsel(m, s.idx(), List.of()))
            for (int i = 0; i < b.n; i++) {
                Object[] row = new Object[s.cols().size()];
                for (int c = 0; c < row.length; c++) row[c] = b.cols[c].get(b.row(i));
                if (ev.isTrue(s.filter(), e.with(row))) out.add(row);
            }
        return out;
    }

    private static Object[] concat(Object[] a, Object[] b) {
        Object[] r = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    private List<Object[]> join(Rel.Join j, Env env) {
        Env le = Env.of(env, j.left().out());
        var pair = new ArrayList<>(j.left().out());
        pair.addAll(j.right().out());
        Env pe = Env.of(env, pair);
        int rw = j.right().out().size();
        List<Object[]> right = j.dependent() ? null : run(j.right(), env);
        boolean[] hit = right == null ? null : new boolean[right.size()];
        var out = new ArrayList<Object[]>();
        for (Object[] l : run(j.left(), env)) {
            List<Object[]> rs = right != null ? right : run(j.right(), le.with(l));
            boolean any = false, unknown = false;
            Object[] best = null;
            for (int i = 0; i < rs.size(); i++) {
                Object[] both = concat(l, rs.get(i));
                Object on = ev.eval(j.on(), pe.with(both));
                if (on == null) unknown = true;
                if (!Boolean.TRUE.equals(on)) continue;
                switch (j.kind()) {
                    case SINGLE -> {
                        if (any) throw new SqlException("scalar subquery returned more than one row");
                        out.add(both);
                    }
                    case INNER, LEFT, FULL -> out.add(both);
                    case ASOF, ASOF_LEFT -> { if (best == null || closer(j, pe, both, best)) best = both; }
                    case SEMI, ANTI, MARK -> { }
                }
                any = true;
                if (hit != null) hit[i] = true;
            }
            switch (j.kind()) {
                case LEFT, SINGLE, FULL -> { if (!any) out.add(concat(l, new Object[rw])); }
                case SEMI -> { if (any) out.add(l); }
                case ANTI -> { if (!any) out.add(l); }
                case MARK -> out.add(concat(l, new Object[] {any ? Boolean.TRUE : unknown ? null : Boolean.FALSE}));
                case ASOF, ASOF_LEFT -> {
                    if (best != null) out.add(best);
                    else if (j.kind() == Rel.JoinKind.ASOF_LEFT) out.add(concat(l, new Object[rw]));
                }
                case INNER -> { }
            }
        }
        if (j.kind() == Rel.JoinKind.FULL) {
            if (right == null) throw new SqlException("FULL JOIN cannot be lateral");
            Object[] none = new Object[j.left().out().size()];
            for (int i = 0; i < hit.length; i++) if (!hit[i]) out.add(concat(none, right.get(i)));
        }
        return out;
    }
    private boolean closer(Rel.Join j, Env pe, Object[] a, Object[] b) {
        var rightCols = new HashSet<>(j.right().out());
        for (Expr e : Expr.conjuncts(j.on())) {
            if (!(e instanceof Call c) || !List.of("<", "<=", ">", ">=").contains(c.fn())) continue;
            boolean rightFirst = rightCols.containsAll(c.args().get(0).cols()) && !c.args().get(0).cols().isEmpty();
            Expr side = c.args().get(rightFirst ? 0 : 1);
            boolean wantLarger = c.fn().startsWith(">") != rightFirst;
            int x = Order.compare(ev.eval(side, pe.with(a)), ev.eval(side, pe.with(b)));
            return wantLarger ? x > 0 : x < 0;
        }
        throw new SqlException("ASOF JOIN needs an inequality");
    }

    private List<Object[]> aggregate(Rel.Aggregate a, Env env) {
        Env e = Env.of(env, a.in().out());
        var groups = new LinkedHashMap<List<Object>, List<Object[]>>();
        var keys = new HashMap<List<Object>, List<Object>>();
        for (Object[] row : run(a.in(), env)) {
            List<Object> k = ev.all(a.keyExprs(), e.with(row));
            List<Object> h = Order.keys(k);
            keys.putIfAbsent(h, k);
            groups.computeIfAbsent(h, x -> new ArrayList<>()).add(row);
        }
        if (a.keys().isEmpty() && groups.isEmpty()) { groups.put(List.of(), List.of()); keys.put(List.of(), List.of()); }
        var out = new ArrayList<Object[]>();
        for (var g : groups.entrySet()) {
            var row = new ArrayList<>(keys.get(g.getKey()));
            for (AggCall c : a.aggs()) row.add(Aggs.run(this, c, g.getValue(), e));
            out.add(row.toArray());
        }
        return out;
    }

    static List<Object[]> setOp(Rel.SetKind kind, List<Object[]> l, List<Object[]> r) {
        var out = new ArrayList<Object[]>();
        if (kind == Rel.SetKind.UNION_ALL) { out.addAll(l); out.addAll(r); return out; }
        var count = new HashMap<List<Object>, Integer>();
        for (Object[] x : r) count.merge(Order.keys(Arrays.asList(x)), 1, Integer::sum);
        var emitted = new HashSet<List<Object>>();
        for (Object[] x : l) {
            List<Object> k = Order.keys(Arrays.asList(x));
            int c = count.getOrDefault(k, 0);
            boolean keep = switch (kind) {
                case INTERSECT -> c > 0 && emitted.add(k);
                case EXCEPT -> c == 0 && emitted.add(k);
                case INTERSECT_ALL -> c > 0;
                case EXCEPT_ALL -> c == 0;
                case UNION_ALL -> true;
            };
            if (c > 0 && (kind == Rel.SetKind.INTERSECT_ALL || kind == Rel.SetKind.EXCEPT_ALL)) count.put(k, c - 1);
            if (keep) out.add(x);
        }
        return out;
    }

    private List<Object[]> unnest(Rel.Unnest u, Env env) {
        Env e = Env.of(env, u.in().out());
        boolean map = u.lists().size() == 1 && u.lists().get(0).type().kind() == Type.Kind.MAP;
        var out = new ArrayList<Object[]>();
        for (Object[] row : run(u.in(), env)) {
            List<Object> vals = ev.all(u.lists(), e.with(row));
            var columns = new ArrayList<List<?>>();
            for (Object v : vals) {
                if (v instanceof Map<?, ?> m) { columns.add(new ArrayList<>(m.keySet())); columns.add(new ArrayList<>(m.values())); }
                else if (v == null && map) { columns.add(List.of()); columns.add(List.of()); }
                else columns.add(v == null ? List.of() : (List<?>) v);
            }
            int n = columns.stream().mapToInt(List::size).max().orElse(0);
            int extra = u.ordinality() == null ? 0 : 1;
            for (int i = 0; i < n; i++) {
                Object[] add = new Object[columns.size() + extra];
                for (int c = 0; c < columns.size(); c++) add[c] = i < columns.get(c).size() ? columns.get(c).get(i) : null;
                if (extra == 1) add[columns.size()] = (long) (i + 1);
                out.add(concat(row, add));
            }
            if (n == 0 && u.outer()) out.add(concat(row, new Object[columns.size() + extra]));
        }
        return out;
    }

    private List<Object[]> recursive(Rel.Recursive c, Env env) {
        var seen = new HashSet<List<Object>>();
        List<Object[]> delta = fresh(c, run(c.base(), env), seen), out = new ArrayList<>(delta);
        List<Object[]> saved = working.get(c.id());
        while (!delta.isEmpty()) {
            working.put(c.id(), delta);
            delta = fresh(c, run(c.step(), env), seen);
            out.addAll(delta);
            if (out.size() > 5_000_000) throw new SqlException("recursive query produced too many rows");
        }
        if (saved != null) working.put(c.id(), saved); else working.remove(c.id());
        return out;
    }
    private static List<Object[]> fresh(Rel.Recursive c, List<Object[]> rows, HashSet<List<Object>> seen) {
        if (!c.distinct()) return rows;
        var r = new ArrayList<Object[]>();
        for (Object[] x : rows) if (seen.add(Order.keys(Arrays.asList(x)))) r.add(x);
        return r;
    }
}
