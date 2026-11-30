package quernstone.plan;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import quernstone.db.Catalog;
import quernstone.db.TableData;
import quernstone.plan.Expr.*;
import quernstone.plan.Rel.*;
import quernstone.sql.Ast;
import quernstone.type.SqlException;
import quernstone.type.Type;

/** Turns a parsed query into a bound plan. One binder handles one statement. */
public final class Binder extends BinderFrom {
    /** plan.out() is exactly the result columns, in order. */
    public record Bound(Rel plan, List<String> names) { }

    public Binder(Catalog catalog, Map<String, Ast.Query> views) { super(catalog, views); }

    public Bound bind(Ast.Query q) {
        Bound b = subquery(q, null);
        return new Bound(BinderCopy.inlineSingleUse(b.plan()), b.names());
    }
    /** Output: the row id, then (when sets is not null) every column of the table with its new value. */
    public Rel bindUpdate(TableData t, String alias, Ast.Expr where, Map<String, Ast.Expr> sets) {
        Bound b = scan(t);
        Scan s = (Scan) b.plan();
        Col rid = Ids.col("rowid", Type.BIGINT);
        var cols = new ArrayList<Col>(s.cols());
        cols.add(rid);
        int[] idx = java.util.Arrays.copyOf(s.idx(), cols.size());
        idx[idx.length - 1] = -1;
        Rel r = new Scan(t, cols, idx, Expr.TRUE);
        Scope sc = Scope.of(null, alias == null ? t.name() : alias, b.names(), s.cols());
        if (where != null) r = new Filter(r, bool(bind(where, Ctx.plain(sc))));
        var out = new ArrayList<Col>(List.of(rid));
        var ex = new ArrayList<Expr>(List.of(rid));
        if (sets != null) {
            for (String n : sets.keySet()) if (!b.names().contains(n)) throw new SqlException("unknown column " + n);
            for (int i = 0; i < b.names().size(); i++) {
                Ast.Expr set = sets.get(b.names().get(i));
                Col c = s.cols().get(i);
                out.add(set == null ? c : Ids.copy(c));
                ex.add(set == null ? c : cast(bind(set, Ctx.plain(sc)), c.type()));
            }
        }
        return BinderCopy.inlineSingleUse(new Project(r, out, ex));
    }
    /** The plan with its columns cast to the given types, for INSERT. */
    public static Rel coerce(Rel r, List<Type> types) {
        if (r.out().size() != types.size()) throw new SqlException("expected " + types.size() + " values per row, got " + r.out().size());
        var cols = new ArrayList<Col>();
        var ex = new ArrayList<Expr>();
        boolean same = true;
        for (int i = 0; i < types.size(); i++) {
            Col c = r.out().get(i);
            Expr e = cast(c, types.get(i));
            same &= e == c;
            cols.add(e == c ? c : Ids.col(c.name(), types.get(i)));
            ex.add(e);
        }
        return same ? r : new Project(r, cols, ex);
    }

    // Queries

    @Override Bound subquery(Ast.Query q, Scope parent) {
        Map<String, Cte> save = ctes;
        try {
            for (Ast.Cte c : q.with()) {
                var env = new HashMap<>(ctes);
                var cte = new Cte(c, q.recursive() ? env : ctes, parent, q.recursive());
                env.put(c.name(), cte);
                ctes = env;
            }
            return switch (q.body()) {
                case Ast.Select s -> select(s, q, parent);
                case Ast.SetBody s -> orderLimit(s.op().equals("paren") ? subquery(s.l(), parent) : setOp(s, subquery(s.l(), parent), subquery(s.r(), parent)), q, parent);
                case Ast.ValuesBody v -> orderLimit(values(v, parent), q, parent);
            };
        } finally { ctes = save; }
    }
    private Bound values(Ast.ValuesBody v, Scope parent) {
        int w = v.rows().get(0).size();
        var cells = new ArrayList<List<Expr>>();
        for (var row : v.rows()) {
            if (row.size() != w) throw new SqlException("VALUES rows differ in length");
            cells.add(bindAll(row, Ctx.plain(new Scope(parent))));
        }
        var names = new ArrayList<String>();
        var cols = new ArrayList<Col>();
        var columns = new ArrayList<List<Expr>>();
        for (int i = 0; i < w; i++) {
            int k = i;
            var u = unify(cells.stream().map(r -> r.get(k)).toList(), false);
            columns.add(u);
            names.add("column" + (i + 1));
            cols.add(Ids.col(names.get(i), u.get(0).type()));
        }
        var rows = new ArrayList<List<Expr>>();
        for (int r = 0; r < cells.size(); r++) {
            int k = r;
            rows.add(columns.stream().map(c -> c.get(k)).toList());
        }
        // Rows with subqueries become projections so that only Filter, Project, Join and friends ever hold one.
        if (cells.stream().anyMatch(r -> r.stream().anyMatch(Expr::hasSubquery))) {
            Rel all = null;
            for (var row : rows) {
                Rel one = new Project(UNIT, cols.stream().map(Ids::copy).toList(), row);
                all = all == null ? one : new SetOp(SetKind.UNION_ALL, cols.stream().map(Ids::copy).toList(), all, one);
            }
            return new Bound(all, names);
        }
        return new Bound(new Values(cols, rows), names);
    }
    private Bound setOp(Ast.SetBody s, Bound l, Bound r) {
        int n = l.plan().out().size();
        if (n != r.plan().out().size()) throw new SqlException(s.op().toUpperCase() + " sides have " + n + " and " + r.plan().out().size() + " columns");
        var types = new ArrayList<Type>();
        for (int i = 0; i < n; i++) types.add(unify(List.of(l.plan().out().get(i), r.plan().out().get(i)), false).get(0).type());
        Rel a = coerce(l.plan(), types), b = coerce(r.plan(), types);
        var cols = l.plan().out().stream().map(c -> c).toList();
        var out = new ArrayList<Col>();
        for (int i = 0; i < n; i++) out.add(Ids.col(cols.get(i).name(), types.get(i)));
        SetKind k = switch (s.op()) {
            case "union" -> SetKind.UNION_ALL;
            case "intersect" -> s.all() ? SetKind.INTERSECT_ALL : SetKind.INTERSECT;
            default -> s.all() ? SetKind.EXCEPT_ALL : SetKind.EXCEPT;
        };
        Rel u = new SetOp(k, out, a, b);
        if (s.op().equals("union") && !s.all()) u = distinct(u);
        return new Bound(u, l.names());
    }
    private static Rel distinct(Rel r) {
        return new Aggregate(r, r.out().stream().map(Ids::copy).toList(), new ArrayList<>(r.out()), List.of(), List.of());
    }
    private Long constant(Ast.Expr e, String what) {
        if (e == null) return null;
        Expr b = bind(e, Ctx.plain(new Scope(null)));
        if (b instanceof Const c && c.value() == null) return null;
        if (b instanceof Const c && c.value() instanceof Long l) return l;
        throw new SqlException(what + " must be an integer constant");
    }
    private Rel limit(Rel r, Ast.Query q) {
        Long l = constant(q.limit(), "LIMIT"), o = constant(q.offset(), "OFFSET");
        if (l == null && o == null) return r;
        return new Limit(r, l == null || l < 0 ? -1 : l, o == null ? 0 : Math.max(0, o));
    }
    private static Integer ordinal(Ast.Expr e, int n) {
        if (!(e instanceof Ast.Lit l) || !(l.value() instanceof Long k)) return null;
        if (k < 1 || k > n) throw new SqlException("position " + k + " is not in the select list");
        return (int) (k - 1);
    }
    /** ORDER BY and LIMIT over finished output columns. */
    private Bound orderLimit(Bound b, Ast.Query q, Scope parent) {
        Rel r = b.plan();
        if (!q.order().isEmpty()) {
            Scope s = Scope.of(parent, null, b.names(), r.out());
            var cols = new ArrayList<Col>(r.out());
            var ex = new ArrayList<Expr>(r.out());
            var keys = new ArrayList<SortKey>();
            for (Ast.Order o : q.order()) {
                Integer k = ordinal(o.e(), b.names().size());
                Expr e = k != null ? r.out().get(k) : bind(o.e(), Ctx.plain(s));
                if (!(e instanceof Col)) {
                    Col c = Ids.col("key", e.type());
                    cols.add(c);
                    ex.add(e);
                    e = c;
                }
                keys.add(key(o, e));
            }
            Rel in = cols.size() == r.out().size() ? r : new Project(r, cols, ex);
            return new Bound(visible(limit(new Sort(in, keys), q), r.out()), b.names());
        }
        return new Bound(limit(r, q), b.names());
    }
    private static Rel visible(Rel r, List<Col> cols) {
        return r.out().size() == cols.size() ? r : new Project(r, List.copyOf(cols), new ArrayList<>(cols));
    }

    @Override Bound bindCte(Cte c) {
        Ast.Query q = c.ast.q();
        if (!c.recursive || !(q.body() instanceof Ast.SetBody s) || !s.op().equals("union")) {
            Bound b = subquery(q, c.parent);
            return new Bound(b.plan(), rename(b.names(), c.ast.cols()));
        }
        Map<String, Cte> save = ctes;
        try {
            for (Ast.Cte w : q.with()) {
                var env = new HashMap<>(ctes);
                env.put(w.name(), new Cte(w, q.recursive() ? env : ctes, c.parent, q.recursive()));
                ctes = env;
            }
            List<Type> types = null;
            for (int round = 0; ; round++) {
                Bound base = subquery(s.l(), c.parent);
                c.names = rename(base.names(), c.ast.cols());
                if (types == null) types = base.plan().out().stream().map(Col::type).toList();
                Rel baseRel = coerce(base.plan(), types);
                c.recId = Ids.next();
                var rec = new ArrayList<Col>();
                for (int i = 0; i < types.size(); i++) rec.add(Ids.col(c.names.get(i), types.get(i)));
                c.recCols = rec;
                activeRecursions.add(c.recId);
                Bound step;
                try { step = subquery(s.r(), c.parent); } finally { activeRecursions.remove(c.recId); c.recCols = null; }
                int id = c.recId;
                if (!BinderCopy.readsRecursion(step.plan(), i -> i == id)) {
                    Bound b = orderLimit(setOp(s, base, step), q, c.parent);
                    return new Bound(b.plan(), c.names);
                }
                if (step.plan().out().size() != types.size()) throw new SqlException("the recursive step returns a different number of columns");
                var common = new ArrayList<Type>();
                for (int i = 0; i < types.size(); i++) common.add(unify(List.of(Expr.nullOf(types.get(i)), step.plan().out().get(i)), false).get(0).type());
                if (!common.equals(types) && round < 4) { types = common; continue; }
                var out = rec.stream().map(Ids::copy).toList();
                Rel r = new Recursive(id, out, baseRel, coerce(step.plan(), types), !s.all());
                return orderLimit(new Bound(r, c.names), q, c.parent);
            }
        } finally { ctes = save; }
    }

    // SELECT

    static String nameOf(Ast.Expr e) {
        return switch (e) {
            case Ast.Name n -> n.parts().get(n.parts().size() - 1);
            case Ast.Fn f -> f.name();
            case Ast.Field f -> f.name();
            case Ast.Cast c -> nameOf(c.e());
            default -> "column";
        };
    }
    private Bound select(Ast.Select s, Ast.Query q, Scope parent) {
        Source src = s.from() == null ? new Source(UNIT, new Scope(parent)) : from(s.from(), parent, parent);
        Scope scope = src.scope().withParent(parent);
        Rel in = src.rel();
        if (s.where() != null) in = new Filter(in, bool(bind(s.where(), Ctx.plain(scope))));
        Collect c = new Collect();
        Ctx cx = new Ctx(scope, c, Map.of(), s.windows());

        var names = new ArrayList<String>();
        var items = new ArrayList<Expr>();
        for (Ast.Item it : s.items()) {
            if (it.e() instanceof Ast.Star st) star(st, scope, cx, names, items);
            else {
                items.add(bind(it.e(), cx));
                names.add(it.alias() != null ? it.alias() : nameOf(it.e()));
            }
        }
        Map<String, Expr> aliases = aliasMap(names, items);
        Ctx late = new Ctx(scope, c, aliases, s.windows());
        Expr having = s.having() == null ? null : bool(bind(s.having(), late));
        Expr qualify = s.qualify() == null ? null : bool(bind(s.qualify(), late));
        var distinctOn = bindAll(s.distinctOn(), late);
        var sortExprs = new ArrayList<Expr>();
        for (Ast.Order o : q.order()) {
            Integer k = ordinal(o.e(), items.size());
            if (k != null) sortExprs.add(items.get(k));
            else if (o.e() instanceof Ast.Name n && n.parts().size() == 1 && aliases.containsKey(n.parts().get(0))) sortExprs.add(aliases.get(n.parts().get(0)));
            else sortExprs.add(bind(o.e(), late));
        }

        Rel r = in;
        boolean grouped = !c.aggs.isEmpty() || s.groupSets() != null || s.groupAll() || having != null || !c.groupingCols.isEmpty();
        if (grouped) {
            List<List<Expr>> sets = groupSets(s, scope, names, items, aliases, c);
            var m = new HashMap<Expr, Expr>();
            r = aggregate(in, sets, c, m);
            items.replaceAll(e -> BinderCopy.subst(e, m));
            sortExprs.replaceAll(e -> BinderCopy.subst(e, m));
            distinctOn.replaceAll(e -> BinderCopy.subst(e, m));
            if (having != null) having = BinderCopy.subst(having, m);
            if (qualify != null) qualify = BinderCopy.subst(qualify, m);
            c.unnests.replaceAll(e -> BinderCopy.subst(e, m));
            c.wins.replaceAll(w -> new WinCall(w.fn(), w.agg(), BinderCopy.substAll(w.args(), m), w.filter() == null ? null : BinderCopy.subst(w.filter(), m),
                BinderCopy.substAll(w.partition(), m), w.order().stream().map(k -> new SortKey(BinderCopy.subst(k.e(), m), k.desc(), k.nullsFirst())).toList(), w.frame(), w.ignoreNulls(), w.type()));
            if (having != null) r = new Filter(r, having);
        }
        r = windows(r, c);
        if (qualify != null) r = new Filter(r, qualify);
        if (!c.unnests.isEmpty()) r = new Unnest(r, List.copyOf(c.unnests), List.copyOf(c.unnestCols), null, false);
        if (grouped) {
            var gone = new HashSet<>(in.out());
            for (List<Expr> l : List.of(items, sortExprs, distinctOn))
                for (Expr e : l) for (Col k : e.cols()) if (gone.contains(k)) throw new SqlException("column " + k.name() + " must appear in GROUP BY or inside an aggregate");
            for (Rel n = r; n != in && !n.inputs().isEmpty() && !(n instanceof Aggregate) && !(n instanceof SetOp) && !(n instanceof Project); n = n.inputs().get(0))
                for (Expr e : n.exprs()) for (Col k : e.cols()) if (gone.contains(k)) throw new SqlException("column " + k.name() + " must appear in GROUP BY or inside an aggregate");
        }

        // Projection: the visible columns, then whatever sorting still needs.
        var available = new HashSet<>(r.out());
        var cols = new ArrayList<Col>();
        var exprs = new ArrayList<Expr>();
        var taken = new HashSet<Col>();
        for (int i = 0; i < items.size(); i++) add(items.get(i), names.get(i), available, taken, cols, exprs);
        int visible = cols.size();
        var keys = new ArrayList<SortKey>();
        for (int i = 0; i < sortExprs.size(); i++) {
            int at = exprs.indexOf(sortExprs.get(i));
            if (at < 0 || at >= visible) {
                if (s.distinct()) throw new SqlException("with DISTINCT, ORDER BY must use selected expressions");
                if (at < 0) { at = cols.size(); add(sortExprs.get(i), "key", available, taken, cols, exprs); }
            }
            keys.add(key(q.order().get(i), cols.get(at)));
        }
        var onCols = new ArrayList<Expr>();
        for (Expr e : distinctOn) {
            int at = exprs.indexOf(e);
            if (at < 0) { at = cols.size(); add(e, "on", available, taken, cols, exprs); }
            onCols.add(cols.get(at));
        }
        r = new Project(r, List.copyOf(cols), List.copyOf(exprs));
        List<Col> shown = List.copyOf(cols.subList(0, visible));
        if (s.distinct()) {
            Aggregate d = (Aggregate) distinct(r);
            var m = new HashMap<Expr, Col>();
            for (int i = 0; i < cols.size(); i++) m.put(cols.get(i), d.keys().get(i));
            keys.replaceAll(k -> new SortKey(m.get(k.e()), k.desc(), k.nullsFirst()));
            shown = d.keys();
            r = d;
        }
        if (!onCols.isEmpty()) {
            Col rn = Ids.col("rn", Type.BIGINT);
            r = new Window(r, List.of(rn), List.of(new WinCall("row_number", false, List.of(), null, onCols, List.copyOf(keys), Frame.DEFAULT, false, Type.BIGINT)));
            r = new Filter(r, Expr.bool("=", rn, new Const(1L, Type.BIGINT)));
        }
        if (!keys.isEmpty()) r = new Sort(r, keys);
        return new Bound(visible(limit(r, q), shown), names);
    }
    /** A column may be passed through once; repeats and outer references get an id of their own. */
    private static void add(Expr e, String name, HashSet<Col> available, HashSet<Col> taken, List<Col> cols, List<Expr> exprs) {
        cols.add(e instanceof Col c && available.contains(c) && taken.add(c) ? c : Ids.col(name, e.type()));
        exprs.add(e);
    }
    private void star(Ast.Star st, Scope scope, Ctx cx, List<String> names, List<Expr> items) {
        var left = new HashSet<>(st.exclude());
        left.addAll(st.replace().keySet());
        boolean any = false;
        for (Scope.Entry e : scope.entries) {
            if (st.qualifier() == null ? e.hidden() : !st.qualifier().equals(e.alias())) continue;
            any = true;
            left.remove(e.name());
            if (st.exclude().contains(e.name())) continue;
            names.add(e.name());
            Ast.Expr rep = st.replace().get(e.name());
            items.add(rep == null ? e.col() : bind(rep, cx));
        }
        if (!any) throw new SqlException(st.qualifier() == null ? "* needs a FROM clause" : "unknown table " + st.qualifier());
        if (!left.isEmpty()) throw new SqlException("unknown column " + left.iterator().next());
    }
    private List<List<Expr>> groupSets(Ast.Select s, Scope scope, List<String> names, List<Expr> items, Map<String, Expr> aliases, Collect c) {
        var computed = new HashSet<Col>(c.aggCols);
        computed.addAll(c.winCols);
        computed.addAll(c.unnestCols);
        computed.addAll(c.groupingCols);
        if (s.groupAll()) {
            var l = new ArrayList<Expr>();
            for (Expr e : items) if (e.cols().stream().noneMatch(computed::contains)) l.add(e);
            return List.of(l);
        }
        if (s.groupSets() == null) return List.of(List.of());
        var r = new ArrayList<List<Expr>>();
        for (var set : s.groupSets()) {
            var l = new ArrayList<Expr>();
            for (Ast.Expr e : set) {
                Integer k = ordinal(e, items.size());
                Expr b = k != null ? items.get(k) : bind(e, new Ctx(scope, null, aliases, Map.of()));
                if (b.cols().stream().anyMatch(computed::contains)) throw new SqlException("GROUP BY cannot use an aggregate or window function");
                l.add(b);
            }
            r.add(l);
        }
        return r;
    }
    /** Fills m with the replacement of every grouping expression by its key column. */
    private Rel aggregate(Rel in, List<List<Expr>> sets, Collect c, Map<Expr, Expr> m) {
        var distinctKeys = new LinkedHashSet<Expr>();
        for (var s : sets) distinctKeys.addAll(s);
        var keyExprs = new ArrayList<>(distinctKeys);
        var keys = new ArrayList<Col>();
        for (Expr e : keyExprs) {
            Col k = Ids.col(e instanceof Col x ? x.name() : "key", e.type());
            keys.add(k);
            if (!(e instanceof Const)) m.put(e, k);
        }
        for (var g : c.groupings) for (Expr e : g) if (!distinctKeys.contains(e)) throw new SqlException("GROUPING needs grouping expressions");
        if (sets.size() == 1) {
            Rel r = new Aggregate(in, keys, keyExprs, List.copyOf(c.aggCols), List.copyOf(c.aggs));
            if (c.groupingCols.isEmpty()) return r;
            var cols = new ArrayList<Col>(r.out());
            var ex = new ArrayList<Expr>(r.out());
            for (Col g : c.groupingCols) { cols.add(g); ex.add(new Const(0L, Type.BIGINT)); }
            return new Project(r, cols, ex);
        }
        // Each grouping set is an aggregate of its own over one shared input.
        SharedDef def = in.free().isEmpty() && !BinderCopy.readsRecursion(in, activeRecursions::contains) ? new SharedDef(Ids.next(), in) : null;
        var finalCols = new ArrayList<Col>(keys);
        finalCols.addAll(c.aggCols);
        finalCols.addAll(c.groupingCols);
        Rel all = null;
        for (int n = 0; n < sets.size(); n++) {
            BinderCopy copy = new BinderCopy();
            Rel input;
            if (def != null) {
                var fresh = in.out().stream().map(Ids::copy).toList();
                for (int i = 0; i < fresh.size(); i++) copy.with(in.out().get(i), fresh.get(i));
                input = new Shared(def, fresh);
            } else input = copy.rel(in);
            var setKeys = new LinkedHashMap<Expr, Col>();
            for (Expr e : sets.get(n)) setKeys.computeIfAbsent(e, x -> Ids.col("key", x.type()));
            var aggCols = c.aggCols.stream().map(Ids::copy).toList();
            Rel a = new Aggregate(input, List.copyOf(setKeys.values()), setKeys.keySet().stream().map(copy::expr).toList(), aggCols,
                c.aggs.stream().map(x -> Expr.map(x, y -> y instanceof Col || y instanceof Subquery ? copy.expr(y) : y)).toList());
            var ex = new ArrayList<Expr>();
            for (Expr k : keyExprs) ex.add(setKeys.containsKey(k) ? setKeys.get(k) : Expr.nullOf(k.type()));
            ex.addAll(aggCols);
            for (var g : c.groupings) {
                long bits = 0;
                for (Expr e : g) bits = bits << 1 | (setKeys.containsKey(e) ? 0 : 1);
                ex.add(new Const(bits, Type.BIGINT));
            }
            Rel branch = new Project(a, finalCols.stream().map(Ids::copy).toList(), ex);
            boolean last = n == sets.size() - 1;
            all = all == null ? branch : new SetOp(SetKind.UNION_ALL, last ? List.copyOf(finalCols) : finalCols.stream().map(Ids::copy).toList(), all, branch);
        }
        return all;
    }
    /** One Window node per distinct PARTITION BY / ORDER BY pair. */
    private static Rel windows(Rel r, Collect c) {
        record Spec(List<Expr> part, List<SortKey> order) { }
        var groups = new LinkedHashMap<Spec, List<Integer>>();
        for (int i = 0; i < c.wins.size(); i++) groups.computeIfAbsent(new Spec(c.wins.get(i).partition(), c.wins.get(i).order()), k -> new ArrayList<>()).add(i);
        for (var g : groups.values()) r = new Window(r, g.stream().map(c.winCols::get).toList(), g.stream().map(c.wins::get).toList());
        return r;
    }
}
