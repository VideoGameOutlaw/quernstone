package quernstone.plan;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import quernstone.db.Catalog;
import quernstone.db.TableData;
import quernstone.plan.Expr.*;
import quernstone.plan.Rel.*;
import quernstone.sql.Ast;
import quernstone.type.SqlException;
import quernstone.type.Type;

/** Binds the FROM clause: tables, CTEs, views, joins, table functions, PIVOT and UNPIVOT. */
abstract class BinderFrom extends BinderExpr {
    record Source(Rel rel, Scope scope) { }
    /** A common table expression. def is set once it is bound as a shared plan; recCols while its recursive step is bound. */
    static final class Cte {
        final Ast.Cte ast;
        final Map<String, Cte> env;
        final Scope parent;
        final boolean recursive;
        SharedDef def;
        List<String> names;
        boolean inline, binding;
        int recId;
        List<Col> recCols;
        Cte(Ast.Cte ast, Map<String, Cte> env, Scope parent, boolean recursive) { this.ast = ast; this.env = env; this.parent = parent; this.recursive = recursive; }
    }
    final Catalog catalog;
    final Map<String, Ast.Query> views;
    Map<String, Cte> ctes = Map.of();
    private final HashSet<String> openViews = new HashSet<>();
    final HashSet<Integer> activeRecursions = new HashSet<>();

    BinderFrom(Catalog catalog, Map<String, Ast.Query> views) { this.catalog = catalog; this.views = views; }

    abstract Binder.Bound bindCte(Cte c);

    static final Values UNIT = new Values(List.of(), List.of(List.of()));

    /** lateral is what a LATERAL item may see: the items to its left, then the enclosing query. */
    Source from(Ast.From f, Scope parent, Scope lateral) {
        return switch (f) {
            case Ast.TableRef t -> table(t, parent);
            case Ast.SubFrom s -> {
                Binder.Bound b = subquery(s.q(), s.lateral() ? lateral : parent);
                yield named(b, s.alias(), s.cols(), parent);
            }
            case Ast.FnFrom fn -> function(fn, new Source(UNIT, new Scope(parent)), parent, lateral, false);
            case Ast.JoinFrom j -> join(j, parent, lateral);
            case Ast.PivotFrom p -> pivot(p, parent, lateral);
            case Ast.UnpivotFrom u -> unpivot(u, parent, lateral);
        };
    }
    private static Source named(Binder.Bound b, String alias, List<String> cols, Scope parent) {
        return new Source(b.plan(), Scope.of(parent, alias, rename(b.names(), cols), b.plan().out()));
    }
    static List<String> rename(List<String> names, List<String> cols) {
        if (cols.size() > names.size()) throw new SqlException(cols.size() + " column names given for " + names.size() + " columns");
        var r = new ArrayList<String>(cols);
        for (int i = cols.size(); i < names.size(); i++) r.add(names.get(i));
        return r;
    }
    private Source table(Ast.TableRef t, Scope parent) {
        String alias = t.alias() == null ? t.name() : t.alias();
        Cte c = t.version() == null ? ctes.get(t.name()) : null;
        if (c != null) return named(cte(c), alias, t.cols(), parent);
        Ast.Query v = t.version() == null ? views.get(t.name()) : null;
        if (v != null) {
            if (!openViews.add(t.name())) throw new SqlException("view " + t.name() + " refers to itself");
            Map<String, Cte> save = ctes;
            ctes = Map.of();
            try { return named(subquery(v, null), alias, t.cols(), parent); }
            finally { ctes = save; openViews.remove(t.name()); }
        }
        Long version = null;
        if (t.version() != null) {
            if (!(bind(t.version(), Ctx.plain(new Scope(null))) instanceof Const k) || !(k.value() instanceof Long n)) throw new SqlException("a table version must be an integer");
            version = n;
        }
        TableData d = catalog.table(t.name(), version);
        if (d == null) throw new SqlException("unknown table " + t.name());
        return named(scan(d), alias, t.cols(), parent);
    }
    static Binder.Bound scan(TableData d) {
        var cols = new ArrayList<Col>();
        int[] idx = new int[d.names().size()];
        for (int i = 0; i < idx.length; i++) { idx[i] = i; cols.add(Ids.col(d.names().get(i), d.types().get(i))); }
        return new Binder.Bound(new Scan(d, cols, idx, Expr.TRUE), d.names().stream().map(n -> n.toLowerCase(java.util.Locale.ROOT)).toList());
    }
    private Binder.Bound cte(Cte c) {
        if (c.recCols != null) return new Binder.Bound(new RecursiveRef(c.recId, c.recCols.stream().map(Ids::copy).toList()), c.names);
        if (c.binding) throw new SqlException("common table expression " + c.ast.name() + " refers to itself outside a recursive step");
        if (c.def == null) {
            Map<String, Cte> save = ctes;
            ctes = c.env;
            c.binding = true;
            Binder.Bound b;
            try { b = bindCte(c); } finally { ctes = save; c.binding = false; }
            c.names = b.names();
            c.inline = !b.plan().free().isEmpty() || BinderCopy.readsRecursion(b.plan(), activeRecursions::contains);
            if (c.inline) return b;
            c.def = new SharedDef(Ids.next(), b.plan());
        }
        return new Binder.Bound(new Shared(c.def, c.def.plan.out().stream().map(Ids::copy).toList()), c.names);
    }

    private Source function(Ast.FnFrom f, Source left, Scope parent, Scope lateral, boolean outer) {
        String alias = f.alias() == null ? f.fn() : f.alias();
        if (f.fn().startsWith("read_")) {
            if (f.args().size() != 1 || !(f.args().get(0) instanceof Ast.Lit l) || !(l.value() instanceof String path)) throw new SqlException(f.fn() + " takes one file name");
            TableData d = catalog.tableFunction(f.fn(), path);
            if (d == null) throw new SqlException("unknown table function " + f.fn());
            Source s = named(scan(d), alias, f.cols(), parent);
            return s;
        }
        var args = bindAll(f.args(), Ctx.plain(lateral));
        List<Expr> lists = switch (f.fn()) {
            case "unnest" -> args;
            case "generate_series" -> List.of(series(args));
            case "range" -> List.of(fn("range", args));
            default -> throw new SqlException("unknown table function " + f.fn());
        };
        Rel in = left.rel;
        if (lists.stream().anyMatch(Expr::hasSubquery)) {
            var cols = new ArrayList<Col>(in.out());
            var ex = new ArrayList<Expr>(in.out());
            var refs = new ArrayList<Expr>();
            for (Expr e : lists) { Col c = Ids.col("list", e.type()); cols.add(c); ex.add(e); refs.add(c); }
            in = new Project(in, cols, ex);
            lists = refs;
        }
        var out = new ArrayList<Col>();
        var names = new ArrayList<String>();
        for (Expr e : lists) {
            switch (e.type().kind()) {
                case LIST -> { out.add(Ids.col(f.fn(), e.type().elem())); names.add(lists.size() == 1 ? alias : f.fn() + out.size()); }
                case MAP -> {
                    if (lists.size() > 1) throw new SqlException("a map is unnested alone");
                    out.add(Ids.col("key", e.type().fields().get(0).type()));
                    out.add(Ids.col("value", e.type().fields().get(1).type()));
                    names.addAll(List.of("key", "value"));
                }
                default -> throw new SqlException("cannot unnest " + e.type());
            }
        }
        Col ord = f.ordinality() ? Ids.col("ordinality", Type.BIGINT) : null;
        if (ord != null) names.add("ordinality");
        var all = new ArrayList<Col>(out);
        if (ord != null) all.add(ord);
        Scope s = Scope.of(parent, alias, rename(names, f.cols()), all);
        return new Source(new Unnest(in, lists, out, ord, outer), s);
    }

    private Source join(Ast.JoinFrom j, Scope parent, Scope lateral) {
        Source l = from(j.l(), parent, lateral);
        Scope leftLateral = l.scope.withParent(lateral);
        boolean cross = j.kind().equals("CROSS") || j.kind().equals("INNER");
        boolean plainOn = j.on() == null || j.on() instanceof Ast.Lit t && Boolean.TRUE.equals(t.value());
        if (j.r() instanceof Ast.FnFrom f && !f.fn().startsWith("read_") && !j.natural() && j.using().isEmpty()
            && (cross || j.kind().equals("LEFT") && plainOn)) {
            Source u = function(f, l, parent, leftLateral, j.kind().equals("LEFT"));
            Source all = new Source(u.rel, Scope.concat(parent, l.scope, u.scope));
            return plainOn ? all : new Source(new Filter(all.rel, bool(bind(j.on(), Ctx.plain(all.scope.withParent(lateral))))), all.scope);
        }
        Source r = from(j.r(), parent, leftLateral);
        var using = j.using();
        if (j.natural()) {
            using = new ArrayList<>();
            for (Scope.Entry e : l.scope.entries)
                if (!e.hidden() && !using.contains(e.name()) && r.scope.entries.stream().anyMatch(x -> !x.hidden() && x.name().equals(e.name()))) using.add(e.name());
        }
        Scope both = Scope.concat(lateral, l.scope, r.scope);
        Expr on = Expr.TRUE;
        if (!using.isEmpty()) {
            var eq = new ArrayList<Expr>();
            for (int i = 0; i < using.size(); i++)
                eq.add(compare(j.kind().startsWith("ASOF") && i == using.size() - 1 ? ">=" : "=", side(l, using.get(i)), side(r, using.get(i))));
            on = Expr.and(eq);
        } else if (j.on() != null) on = bool(bind(j.on(), Ctx.plain(both)));
        var leftCols = new HashSet<>(l.rel.out());
        boolean dependent = r.rel.free().stream().anyMatch(leftCols::contains);
        JoinKind kind = switch (j.kind()) {
            case "CROSS", "INNER" -> JoinKind.INNER;
            case "LEFT", "RIGHT" -> JoinKind.LEFT;
            default -> JoinKind.valueOf(j.kind());
        };
        boolean right = j.kind().equals("RIGHT");
        if (dependent && (right || kind != JoinKind.INNER && kind != JoinKind.LEFT && kind != JoinKind.SEMI && kind != JoinKind.ANTI))
            throw new SqlException("a lateral item cannot be on this side of a " + j.kind() + " join");
        if (kind == JoinKind.ASOF || kind == JoinKind.ASOF_LEFT) {
            long ineq = Expr.conjuncts(on).stream().filter(e -> e instanceof Call c && List.of("<", "<=", ">", ">=").contains(c.fn())).count();
            if (ineq != 1 || Expr.conjuncts(on).stream().anyMatch(e -> !(e instanceof Call c) || !List.of("=", "is_not_distinct", "<", "<=", ">", ">=").contains(c.fn())))
                throw new SqlException("an ASOF join needs equalities and exactly one inequality");
        }
        Rel rel = right ? new Join(kind, r.rel, l.rel, on, null, false) : new Join(kind, l.rel, r.rel, on, null, dependent);
        if (kind == JoinKind.SEMI || kind == JoinKind.ANTI) return new Source(rel, l.scope);
        if (using.isEmpty()) return new Source(rel, Scope.concat(parent, l.scope, r.scope));
        Scope s = new Scope(parent);
        if (kind == JoinKind.FULL) {
            var cols = new ArrayList<Col>(rel.out());
            var ex = new ArrayList<Expr>(rel.out());
            for (String n : using) {
                var u = unify(List.of(side(l, n), side(r, n)), false);
                Col m = Ids.col(n, u.get(0).type());
                cols.add(m);
                ex.add(new Call("coalesce", u, m.type()));
                s.entries.add(new Scope.Entry(null, n, m, false));
            }
            rel = new Project(rel, cols, ex);
        } else for (String n : using) s.entries.add(new Scope.Entry(null, n, side(right ? r : l, n), false));
        for (Source x : List.of(l, r))
            for (Scope.Entry e : x.scope.entries) s.entries.add(new Scope.Entry(e.alias(), e.name(), e.col(), e.hidden() || using.contains(e.name())));
        return new Source(rel, s);
    }
    private static Col side(Source s, String name) {
        Scope.Found f = s.scope.local(List.of(name));
        if (f == null) throw new SqlException("USING column " + name + " is missing from one side");
        return f.col();
    }

    private Source pivot(Ast.PivotFrom p, Scope parent, Scope lateral) {
        Source in = from(p.in(), parent, lateral);
        Expr on = bind(p.on(), Ctx.plain(in.scope));
        Collect c = new Collect();
        var used = new HashSet<Col>(on.cols());
        for (Ast.Item a : p.aggs()) {
            if (!(bind(a.e(), new Ctx(in.scope, c, Map.of(), Map.of())) instanceof Col k) || !c.aggCols.contains(k)) throw new SqlException("PIVOT needs plain aggregate calls");
        }
        if (c.aggs.size() != p.aggs().size()) throw new SqlException("PIVOT repeats an aggregate");
        for (AggCall a : c.aggs) { for (Expr e : a.args()) used.addAll(e.cols()); if (a.filter() != null) used.addAll(a.filter().cols()); }
        var keyExprs = new ArrayList<Expr>();
        var names = new ArrayList<String>();
        if (!p.groupBy().isEmpty()) for (Ast.Expr e : p.groupBy()) { keyExprs.add(bind(e, Ctx.plain(in.scope))); names.add(Binder.nameOf(e)); }
        else for (Scope.Entry e : in.scope.entries) if (!e.hidden() && !used.contains(e.col())) { keyExprs.add(e.col()); names.add(e.name()); }
        var keys = new ArrayList<Col>();
        for (int i = 0; i < names.size(); i++) keys.add(Ids.col(names.get(i), keyExprs.get(i).type()));
        var calls = new ArrayList<AggCall>();
        var cols = new ArrayList<Col>();
        for (Ast.Item v : p.values()) {
            Expr value = bind(v.e(), Ctx.plain(new Scope(null)));
            for (int i = 0; i < c.aggs.size(); i++) {
                AggCall a = c.aggs.get(i);
                Expr match = compare("=", on, value);
                String n = v.alias() != null ? v.alias() : value instanceof Const k ? String.valueOf(k.value()).toLowerCase(java.util.Locale.ROOT) : "col" + cols.size();
                if (c.aggs.size() > 1) n += "_" + (p.aggs().get(i).alias() != null ? p.aggs().get(i).alias() : a.fn());
                calls.add(new AggCall(a.fn(), a.distinct(), a.args(), a.filter() == null ? match : Expr.and(a.filter(), match), a.order(), a.type()));
                cols.add(Ids.col(n, a.type()));
                names.add(n);
            }
        }
        Rel r = new Aggregate(in.rel, keys, keyExprs, cols, calls);
        return new Source(r, Scope.of(parent, p.alias(), names, r.out()));
    }
    private Source unpivot(Ast.UnpivotFrom u, Scope parent, Scope lateral) {
        Source in = from(u.in(), parent, lateral);
        var vals = new ArrayList<Expr>();
        var labels = new ArrayList<Expr>();
        for (String c : u.cols()) { vals.add(side(in, c)); labels.add(new Const(c, Type.VARCHAR)); }
        vals = new ArrayList<>(unify(vals, false));
        Col v = Ids.col(u.value(), vals.get(0).type()), n = Ids.col(u.name(), Type.VARCHAR);
        Rel r = new Unnest(in.rel, List.of(new Call("list_value", vals, Type.list(v.type())), new Call("list_value", labels, Type.list(Type.VARCHAR))), List.of(v, n), null, false);
        r = new Filter(r, not(Expr.bool("is_null", v)));
        Scope s = new Scope(parent);
        for (Scope.Entry e : in.scope.entries) if (!e.hidden() && !u.cols().contains(e.name())) s.entries.add(new Scope.Entry(u.alias(), e.name(), e.col(), false));
        s.entries.add(new Scope.Entry(u.alias(), u.name(), n, false));
        s.entries.add(new Scope.Entry(u.alias(), u.value(), v, false));
        return new Source(r, s);
    }
}
