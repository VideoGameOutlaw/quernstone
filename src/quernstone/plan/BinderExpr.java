package quernstone.plan;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import quernstone.exec.expr.Functions;
import quernstone.plan.Expr.*;
import quernstone.sql.Ast;
import quernstone.type.Interval;
import quernstone.type.SqlException;
import quernstone.type.Type;
import quernstone.type.Type.Kind;

/** Binds scalar expressions: names to columns, implicit casts, aggregates and window calls to placeholder columns. */
abstract class BinderExpr {
    /** Aggregates, windows and set-returning calls found while binding one SELECT; each is replaced by a placeholder column. */
    static final class Collect {
        final List<Col> aggCols = new ArrayList<>(), winCols = new ArrayList<>(), unnestCols = new ArrayList<>(), groupingCols = new ArrayList<>();
        final List<AggCall> aggs = new ArrayList<>();
        final List<WinCall> wins = new ArrayList<>();
        final List<Expr> unnests = new ArrayList<>();
        final List<List<Expr>> groupings = new ArrayList<>();
    }
    /** collect is null where aggregates are not allowed; aliases are output names usable when no column matches. */
    record Ctx(Scope scope, Collect collect, Map<String, Expr> aliases, Map<String, Ast.WinSpec> windows) {
        static Ctx plain(Scope s) { return new Ctx(s, null, Map.of(), Map.of()); }
        Ctx noCollect() { return new Ctx(scope, null, aliases, windows); }
    }
    /** UTC time of the statement, so that every mention of the clock agrees. */
    private final long statementMicros = java.time.temporal.ChronoUnit.MICROS.between(java.time.Instant.EPOCH, java.time.Instant.now());

    abstract Binder.Bound subquery(Ast.Query q, Scope parent);

    Expr bind(Ast.Expr e, Ctx cx) {
        return switch (e) {
            case Ast.Lit l -> new Const(l.value(), l.type());
            case Ast.Name n -> name(n, cx);
            case Ast.Star s -> throw new SqlException("* is not allowed here");
            case Ast.Un u -> unary(u, cx);
            case Ast.Bin b -> binary(b, cx);
            case Ast.In i -> in(i, cx);
            case Ast.Quant q -> quant(q, cx);
            case Ast.AnyList a -> {
                Expr list = bind(a.list(), cx);
                if (list.type().kind() != Kind.LIST) throw new SqlException("ANY needs a list or a subquery");
                Expr x = bind(a.e(), cx);
                if (!a.op().equals("=")) throw new SqlException("only = ANY(list) is supported");
                yield fn("list_contains", List.of(list, x));
            }
            case Ast.Exists x -> new Subquery(SubKind.EXISTS, subquery(x.q(), cx.scope).plan(), List.of(), null, Type.BOOLEAN);
            case Ast.Sub s -> {
                Rel p = subquery(s.q(), cx.scope).plan();
                if (p.out().size() != 1) throw new SqlException("a scalar subquery must return one column, this one returns " + p.out().size());
                yield new Subquery(SubKind.SCALAR, p, List.of(), null, p.out().get(0).type());
            }
            case Ast.Case c -> caseExpr(c, cx);
            case Ast.Cast c -> cast(bind(c.e(), cx), c.type(), c.lenient());
            case Ast.ListLit l -> {
                var items = unify(bindAll(l.items(), cx), false);
                yield new Call("list_value", items, Type.list(items.isEmpty() ? Type.NULL : items.get(0).type()));
            }
            case Ast.StructLit s -> struct(s.names(), bindAll(s.values(), cx));
            case Ast.RowLit r -> {
                var names = new ArrayList<String>();
                for (int i = 1; i <= r.items().size(); i++) names.add("f" + i);
                yield struct(names, bindAll(r.items(), cx));
            }
            case Ast.MapLit m -> {
                var k = unify(bindAll(m.keys(), cx), false);
                var v = unify(bindAll(m.values(), cx), false);
                Type kt = k.isEmpty() ? Type.NULL : k.get(0).type(), vt = v.isEmpty() ? Type.NULL : v.get(0).type();
                yield Expr.call("map_from_lists", Type.map(kt, vt), new Call("list_value", k, Type.list(kt)), new Call("list_value", v, Type.list(vt)));
            }
            case Ast.Index i -> index(bind(i.e(), cx), bind(i.i(), cx));
            case Ast.Slice s -> {
                Expr x = bind(s.e(), cx);
                Expr a = s.from() == null ? Expr.nullOf(Type.BIGINT) : cast(bind(s.from(), cx), Type.BIGINT);
                Expr b = s.to() == null ? Expr.nullOf(Type.BIGINT) : cast(bind(s.to(), cx), Type.BIGINT);
                if (x.type().kind() != Kind.LIST) throw new SqlException("cannot slice " + x.type());
                yield Expr.call("list_slice", x.type(), x, a, b);
            }
            case Ast.Field f -> field(bind(f.e(), cx), f.name());
            case Ast.Fn f -> call(f, cx);
        };
    }
    List<Expr> bindAll(List<Ast.Expr> es, Ctx cx) {
        var r = new ArrayList<Expr>(es.size());
        for (Ast.Expr e : es) r.add(bind(e, cx));
        return r;
    }
    private Expr name(Ast.Name n, Ctx cx) {
        Scope.Found f = cx.scope.local(n.parts());
        if (f == null && n.parts().size() == 1 && cx.aliases.containsKey(n.parts().get(0))) return cx.aliases.get(n.parts().get(0));
        if (f == null) f = cx.scope.find(n.parts());
        if (f == null) throw new SqlException("unknown column " + String.join(".", n.parts()));
        Expr r = f.col();
        for (String p : f.rest()) r = field(r, p);
        return r;
    }
    private static Expr field(Expr e, String name) {
        if (e.type().kind() == Kind.STRUCT)
            for (Type.Field f : e.type().fields())
                if (f.name().equalsIgnoreCase(name)) return Expr.call("struct_extract", f.type(), e, new Const(f.name(), Type.VARCHAR));
        throw new SqlException(e.type() + " has no field " + name);
    }
    private static Expr struct(List<String> names, List<Expr> vals) {
        var f = new ArrayList<Type.Field>();
        for (int i = 0; i < names.size(); i++) f.add(new Type.Field(names.get(i), vals.get(i).type()));
        return new Call("struct_pack", List.copyOf(vals), Type.struct(f));
    }
    private static Expr index(Expr e, Expr i) {
        return switch (e.type().kind()) {
            case LIST -> Expr.call("element_at", e.type().elem(), e, cast(i, Type.BIGINT));
            case MAP -> Expr.call("element_at", e.type().fields().get(1).type(), e, cast(i, e.type().fields().get(0).type()));
            case STRUCT -> {
                if (i instanceof Const c && c.value() instanceof String s) yield field(e, s);
                throw new SqlException("a struct field name must be a constant");
            }
            case VARCHAR -> fn("substring", List.of(e, cast(i, Type.BIGINT), new Const(1L, Type.BIGINT)));
            default -> throw new SqlException("cannot subscript " + e.type());
        };
    }

    // Casts and common types

    static Expr cast(Expr e, Type t) { return cast(e, t, false); }
    static Expr cast(Expr e, Type t, boolean lenient) {
        if (e.type().equals(t)) return e;
        if (e instanceof Const c) {
            if (c.value() == null) return Expr.nullOf(t);
            if (c.type().kind() == Kind.INTEGER && t.kind() == Kind.BIGINT) return new Const(c.value(), t);
        }
        return new Cast(e, t, lenient);
    }
    static Expr bool(Expr e) {
        return switch (e.type().kind()) {
            case BOOLEAN -> e;
            case INTEGER, BIGINT, DOUBLE, DECIMAL -> Expr.bool("<>", e, cast(new Const(0L, Type.INTEGER), e.type()));
            case NULL, VARCHAR -> cast(e, Type.BOOLEAN);
            default -> throw new SqlException("expected a condition, not " + e.type());
        };
    }
    /** forComparison: a string meeting a number is read as a number; otherwise the number becomes text. */
    private static Type common(Expr a, Type at, Expr b, boolean forComparison) {
        Type bt = b.type();
        if (at.kind() == Kind.BOOLEAN && bt.isNumeric()) return bt.kind() == Kind.INTEGER ? Type.BIGINT : bt;
        if (bt.kind() == Kind.BOOLEAN && at.isNumeric()) return at.kind() == Kind.INTEGER ? Type.BIGINT : at;
        if (at.kind() == Kind.VARCHAR && (bt.isNumeric() || bt.kind() == Kind.BOOLEAN)) return forComparison ? textAs(a, bt) : Type.VARCHAR;
        if (bt.kind() == Kind.VARCHAR && (at.isNumeric() || at.kind() == Kind.BOOLEAN)) return forComparison ? textAs(b, at) : Type.VARCHAR;
        return Type.common(at, bt);
    }
    private static Type textAs(Expr text, Type other) {
        if (other.kind() == Kind.BOOLEAN) return other;
        if (text instanceof Const c && c.value() instanceof String s && s.trim().matches("-?\\d{1,18}")) return other.isDecimal() || other.kind() == Kind.DOUBLE ? other : Type.BIGINT;
        return Type.DOUBLE;
    }
    static List<Expr> unify(List<Expr> es, boolean forComparison) {
        if (es.isEmpty()) return List.of();
        Type t = es.get(0).type();
        for (int i = 1; i < es.size(); i++) t = common(es.get(0), t, es.get(i), forComparison);
        Type to = t;
        return es.stream().map(e -> cast(e, to)).toList();
    }
    static Expr compare(String op, Expr a, Expr b) {
        var u = unify(List.of(a, b), true);
        if (u.get(0).type().kind() == Kind.NULL) return op.equals("is_not_distinct") ? Expr.TRUE : Expr.nullOf(Type.BOOLEAN);
        return new Call(op, u, Type.BOOLEAN);
    }
    static Expr not(Expr e) { return Expr.bool("not", e); }
    static Expr fn(String name, List<Expr> args) {
        var sig = Functions.scalar(name, args.stream().map(Expr::type).toList());
        return new Call(name, castAll(args, sig.args()), sig.result());
    }
    private static List<Expr> castAll(List<Expr> a, List<Type> t) {
        var r = new ArrayList<Expr>();
        for (int i = 0; i < a.size(); i++) r.add(cast(a.get(i), t.get(i)));
        return List.copyOf(r);
    }

    // Operators

    private Expr unary(Ast.Un u, Ctx cx) {
        Expr e = bind(u.e(), cx);
        return switch (u.op()) {
            case "not" -> not(bool(e));
            case "is_null" -> Expr.bool("is_null", e);
            case "is_true" -> Expr.bool("coalesce", bool(e), Expr.FALSE);
            case "is_false" -> Expr.bool("coalesce", not(bool(e)), Expr.FALSE);
            default -> {
                if (e instanceof Const c && c.value() != null) {
                    if (c.value() instanceof Long l && c.type().isInt() && l != Long.MIN_VALUE) yield new Const(-l, c.type());
                    if (c.value() instanceof Double d) yield new Const(-d, c.type());
                    if (c.value() instanceof BigDecimal d) {
                        BigDecimal n = d.negate();
                        if (d.scale() == 0 && n.compareTo(BigDecimal.valueOf(Long.MIN_VALUE)) == 0) yield new Const(Long.MIN_VALUE, Type.BIGINT);
                        yield new Const(n, c.type());
                    }
                }
                yield fn("neg", List.of(number(e, null, "neg")));
            }
        };
    }
    private static Expr number(Expr e, Type other, String op) {
        if (e.type().kind() == Kind.BOOLEAN) return cast(e, Type.BIGINT);
        if (e.type().kind() != Kind.VARCHAR) return e;
        if (other != null && (other.isTime() || other.kind() == Kind.INTERVAL)) return cast(e, op.equals("-") && other.isTime() ? other : Type.INTERVAL);
        return cast(e, Type.DOUBLE);
    }
    private Expr binary(Ast.Bin b, Ctx cx) {
        String op = b.op();
        if (op.equals("and") || op.equals("or")) return Expr.bool(op, bool(bind(b.l(), cx)), bool(bind(b.r(), cx)));
        if ((op.equals("=") || op.equals("<>")) && b.l() instanceof Ast.RowLit x && b.r() instanceof Ast.RowLit y) {
            Expr eq = rowEquals(bindAll(x.items(), cx), bindAll(y.items(), cx));
            return op.equals("=") ? eq : not(eq);
        }
        Expr l = bind(b.l(), cx), r = bind(b.r(), cx);
        return switch (op) {
            case "=", "<>", "<", "<=", ">", ">=", "is_not_distinct" -> compare(op, l, r);
            case "||" -> fn(op, List.of(l, r));
            default -> fn(op, List.of(number(l, r.type(), op), number(r, l.type(), op)));
        };
    }
    private static Expr rowEquals(List<Expr> a, List<Expr> b) {
        if (a.size() != b.size()) throw new SqlException("rows of " + a.size() + " and " + b.size() + " values cannot be compared");
        var c = new ArrayList<Expr>();
        for (int i = 0; i < a.size(); i++) c.add(compare("=", a.get(i), b.get(i)));
        return c.size() == 1 ? c.get(0) : new Call("and", List.copyOf(c), Type.BOOLEAN);
    }
    private Expr in(Ast.In i, Ctx cx) {
        if (i.list().isEmpty()) return Expr.FALSE;
        if (i.e() instanceof Ast.RowLit row) {
            var l = bindAll(row.items(), cx);
            var any = new ArrayList<Expr>();
            for (Ast.Expr e : i.list()) {
                if (!(e instanceof Ast.RowLit r)) throw new SqlException("expected a row of " + l.size() + " values");
                any.add(rowEquals(l, bindAll(r.items(), cx)));
            }
            return any.size() == 1 ? any.get(0) : new Call("or", any, Type.BOOLEAN);
        }
        var all = new ArrayList<Expr>();
        all.add(bind(i.e(), cx));
        all.addAll(bindAll(i.list(), cx));
        var u = unify(all, true);
        if (u.get(0).type().kind() == Kind.NULL) return Expr.nullOf(Type.BOOLEAN);
        return u.size() == 2 ? new Call("=", u, Type.BOOLEAN) : new Call("in", u, Type.BOOLEAN);
    }
    private Expr quant(Ast.Quant q, Ctx cx) {
        List<Expr> lhs = q.e() instanceof Ast.RowLit r ? bindAll(r.items(), cx) : List.of(bind(q.e(), cx));
        Rel p = subquery(q.q(), cx.scope).plan();
        if (p.out().size() != lhs.size()) throw new SqlException("the subquery returns " + p.out().size() + " columns, expected " + lhs.size());
        if (lhs.size() > 1 && !q.op().equals("=")) throw new SqlException("rows can only be compared with = in a subquery");
        var cl = new ArrayList<Expr>();
        var cols = new ArrayList<Col>();
        var ex = new ArrayList<Expr>();
        boolean same = true;
        for (int i = 0; i < lhs.size(); i++) {
            Col o = p.out().get(i);
            var u = unify(List.of(lhs.get(i), o), true);
            cl.add(u.get(0));
            ex.add(u.get(1));
            boolean keep = u.get(1) == o;
            same &= keep;
            cols.add(keep ? o : Ids.col(o.name(), u.get(1).type()));
        }
        if (!same) p = new Rel.Project(p, cols, ex);
        return new Subquery(SubKind.ANY, p, List.copyOf(cl), q.op(), Type.BOOLEAN);
    }
    private Expr caseExpr(Ast.Case c, Ctx cx) {
        Expr operand = c.operand() == null ? null : bind(c.operand(), cx);
        var w = new ArrayList<Expr>();
        for (Ast.Expr e : c.whens()) w.add(operand == null ? bool(bind(e, cx)) : compare("=", operand, bind(e, cx)));
        var t = bindAll(c.thens(), cx);
        t.add(c.orElse() == null ? Expr.nullOf(Type.NULL) : bind(c.orElse(), cx));
        return makeCase(w, t);
    }
    private static Expr makeCase(List<Expr> whens, List<Expr> thensAndElse) {
        var u = unify(thensAndElse, false);
        return new Case(List.copyOf(whens), List.copyOf(u.subList(0, u.size() - 1)), u.get(u.size() - 1), u.get(0).type());
    }

    // Functions

    private static final Map<String, String> SYNONYMS = Map.of("percentile_cont", "quantile_cont", "quantile", "quantile_cont", "percentile_disc", "quantile_disc", "every", "bool_and");

    private Expr call(Ast.Fn f, Ctx cx) {
        String n = SYNONYMS.getOrDefault(f.name(), f.name());
        if (!n.equals(f.name())) f = new Ast.Fn(n, f.args(), f.distinct(), f.order(), f.within(), f.filter(), f.ignoreNulls(), f.over());
        boolean multi = f.args().size() > 1 && f.over() == null && (n.equals("min") || n.equals("max"));
        if (f.over() != null) return window(f, cx);
        if (!multi && Functions.isAggregate(n)) return aggregate(f, cx);
        if (f.distinct() || f.filter() != null || !f.order().isEmpty() || !f.within().isEmpty()) throw new SqlException(n + " is not an aggregate");
        if (Functions.isWindow(n)) throw new SqlException(n + " needs an OVER clause");
        if (n.equals("grouping") || n.equals("grouping_id")) {
            if (cx.collect == null) throw new SqlException("GROUPING is not allowed here");
            Col c = Ids.col("grouping", Type.BIGINT);
            cx.collect.groupingCols.add(c);
            cx.collect.groupings.add(bindAll(f.args(), cx.noCollect()));
            return c;
        }
        var a = bindAll(f.args(), cx);
        switch (n) {
            case "unnest" -> {
                if (cx.collect == null || a.size() != 1 || a.get(0).type().kind() != Kind.LIST) throw new SqlException("unnest takes one list, in SELECT or FROM");
                Col c = Ids.col("unnest", a.get(0).type().elem());
                cx.collect.unnestCols.add(c);
                cx.collect.unnests.add(a.get(0));
                return c;
            }
            case "coalesce", "ifnull", "nvl" -> {
                if (a.isEmpty()) throw new SqlException("coalesce needs an argument");
                var u = unify(a, false);
                return u.size() == 1 ? u.get(0) : new Call("coalesce", u, u.get(0).type());
            }
            case "nullif" -> {
                arity(n, a, 2);
                var u = unify(a, true);
                return cast(new Call("nullif", u, u.get(0).type()), a.get(0).type());
            }
            case "if", "iif" -> {
                if (a.size() == 2) a.add(Expr.nullOf(Type.NULL));
                arity(n, a, 3);
                return makeCase(List.of(bool(a.get(0))), a.subList(1, 3));
            }
            case "list_value", "array" -> {
                var u = unify(a, false);
                return new Call("list_value", u, Type.list(u.isEmpty() ? Type.NULL : u.get(0).type()));
            }
            case "element_at", "list_extract" -> { arity(n, a, 2); return index(a.get(0), a.get(1)); }
            case "struct_extract" -> { arity(n, a, 2); return index(a.get(0), a.get(1)); }
            case "map", "map_from_lists" -> {
                arity(n, a, 2);
                if (a.get(0).type().kind() != Kind.LIST || a.get(1).type().kind() != Kind.LIST) throw new SqlException("map takes a list of keys and a list of values");
                return Expr.call("map_from_lists", Type.map(a.get(0).type().elem(), a.get(1).type().elem()), a.get(0), a.get(1));
            }
            case "generate_series" -> { return series(a); }
            case "current_date" -> { arity(n, a, 0); return new Const(statementMicros / Interval.DAY, Type.DATE); }
            case "current_timestamp", "now" -> { arity(n, a, 0); return new Const(statementMicros, Type.TIMESTAMPTZ); }
            case "localtimestamp" -> { arity(n, a, 0); return new Const(statementMicros, Type.TIMESTAMP); }
            default -> { return fn(multi ? n.equals("min") ? "least" : "greatest" : n, a); }
        }
    }
    /** Like range, but the end is included. */
    static Expr series(List<Expr> a) {
        if (a.size() != 2 && a.size() != 3) throw new SqlException("generate_series takes a start, an end and an optional step");
        long by = 1;
        if (a.size() == 3) {
            if (!(a.get(2) instanceof Const c) || !(c.value() instanceof Long l) || l == 0) throw new SqlException("the step of generate_series must be a non-zero integer constant");
            by = l < 0 ? -1 : 1;
        }
        var r = new ArrayList<Expr>(a);
        r.set(1, fn("+", List.of(cast(a.get(1), Type.BIGINT), new Const(by, Type.BIGINT))));
        return fn("range", r);
    }
    private static void arity(String n, List<Expr> a, int k) { if (a.size() != k) throw new SqlException(n + " takes " + k + " arguments, got " + a.size()); }

    private static List<Expr> forAggregate(String n, List<Expr> a) {
        if ((n.equals("sum") || n.equals("avg")) && a.size() == 1) {
            if (a.get(0).type().kind() == Kind.BOOLEAN) return List.of(cast(a.get(0), Type.BIGINT));
            if (a.get(0).type().kind() == Kind.VARCHAR) return List.of(cast(a.get(0), Type.DOUBLE));
        }
        return a;
    }
    private Expr aggregate(Ast.Fn f, Ctx cx) {
        if (cx.collect == null) throw new SqlException("aggregate " + f.name() + " is not allowed here");
        Ctx in = cx.noCollect();
        List<Expr> args = bindAll(f.args(), in);
        List<SortKey> order = keys(f.order(), in);
        if (!f.within().isEmpty()) {
            order = keys(f.within(), in);
            if (f.name().equals("mode") || f.name().equals("approx_quantile") || f.name().startsWith("quantile")) {
                args.add(0, order.get(0).e());
                if (order.get(0).desc() && !f.name().equals("mode")) {
                    if (f.name().equals("quantile_disc")) throw new SqlException("percentile_disc over a descending order is not supported");
                    args.set(1, fn("-", List.of(new Const(1.0, Type.DOUBLE), args.get(1))));
                }
                order = List.of();
            }
        }
        args = forAggregate(f.name(), args);
        var sig = Functions.aggregate(f.name(), args.stream().map(Expr::type).toList());
        Expr filter = f.filter() == null ? null : bool(bind(f.filter(), in));
        AggCall call = new AggCall(f.name(), f.distinct(), castAll(args, sig.args()), filter, List.copyOf(order), sig.result());
        int at = cx.collect.aggs.indexOf(call);
        if (at >= 0) return cx.collect.aggCols.get(at);
        Col c = Ids.col(f.name(), sig.result());
        cx.collect.aggs.add(call);
        cx.collect.aggCols.add(c);
        return c;
    }
    List<SortKey> keys(List<Ast.Order> o, Ctx cx) {
        var r = new ArrayList<SortKey>();
        for (Ast.Order k : o) r.add(key(k, bind(k.e(), cx)));
        return r;
    }
    /** NULL sorts as the smallest value unless the query says otherwise. */
    static SortKey key(Ast.Order o, Expr e) { return new SortKey(e, o.desc(), o.nullsFirst() == null ? !o.desc() : o.nullsFirst()); }

    private Expr window(Ast.Fn f, Ctx cx) {
        if (cx.collect == null) throw new SqlException("window function " + f.name() + " is not allowed here");
        if (f.distinct()) throw new SqlException("DISTINCT is not supported in a window function");
        Ast.WinSpec w = resolve(f.over(), cx.windows, 0);
        int winsBefore = cx.collect.wins.size();
        List<Expr> args = bindAll(f.args(), cx);
        boolean agg = !Functions.isWindow(f.name());
        if (agg && !Functions.isAggregate(f.name())) throw new SqlException("unknown window function " + f.name());
        if (agg) args = forAggregate(f.name(), args);
        var types = args.stream().map(Expr::type).toList();
        var sig = agg ? Functions.aggregate(f.name(), types) : Functions.window(f.name(), types);
        Expr filter = f.filter() == null ? null : bool(bind(f.filter(), cx));
        List<Expr> part = bindAll(w.partition(), cx);
        List<SortKey> order = keys(w.order(), cx);
        Frame fr = frame(w.frame(), order, cx);
        if (cx.collect.wins.size() != winsBefore) throw new SqlException("window functions cannot be nested");
        WinCall call = new WinCall(f.name(), agg, castAll(args, sig.args()), filter, List.copyOf(part), List.copyOf(order), fr, f.ignoreNulls(), sig.result());
        int at = cx.collect.wins.indexOf(call);
        if (at >= 0) return cx.collect.winCols.get(at);
        Col c = Ids.col(f.name(), sig.result());
        cx.collect.wins.add(call);
        cx.collect.winCols.add(c);
        return c;
    }
    private Ast.WinSpec resolve(Ast.WinSpec w, Map<String, Ast.WinSpec> named, int depth) {
        if (w.name() == null) return w;
        Ast.WinSpec b = named.get(w.name());
        if (b == null || depth > 20) throw new SqlException("unknown window " + w.name());
        b = resolve(b, named, depth + 1);
        return new Ast.WinSpec(null, w.partition().isEmpty() ? b.partition() : w.partition(), w.order().isEmpty() ? b.order() : w.order(), w.frame() == null ? b.frame() : w.frame());
    }
    private Frame frame(Ast.Frame f, List<SortKey> order, Ctx cx) {
        if (f == null) return Frame.DEFAULT;
        Bound a = bound(f.start(), f.mode(), order, cx), b = bound(f.end(), f.mode(), order, cx);
        if (f.mode() == FrameMode.GROUPS && order.isEmpty()) throw new SqlException("a GROUPS frame needs ORDER BY");
        if (f.mode() == FrameMode.RANGE && (a.offset() != null || b.offset() != null) && order.size() != 1) throw new SqlException("a RANGE offset needs exactly one ORDER BY key");
        return new Frame(f.mode(), a, b, f.exclude());
    }
    private Bound bound(Ast.FBound b, FrameMode mode, List<SortKey> order, Ctx cx) {
        if (b.offset() == null) return new Bound(b.kind(), null);
        if (!(bind(b.offset(), cx.noCollect()) instanceof Const c) || c.value() == null) throw new SqlException("a frame offset must be a constant");
        if (mode != FrameMode.RANGE && !(c.value() instanceof Long)) throw new SqlException("a " + mode + " offset must be an integer");
        boolean negative = c.value() instanceof Long l && l < 0 || c.value() instanceof Double d && d < 0 || c.value() instanceof BigDecimal d2 && d2.signum() < 0;
        if (negative) throw new SqlException("a frame offset must not be negative");
        return new Bound(b.kind(), c);
    }
    static Map<String, Expr> aliasMap(List<String> names, List<Expr> es) {
        var m = new HashMap<String, Expr>();
        for (int i = 0; i < names.size(); i++) m.putIfAbsent(names.get(i), es.get(i));
        return m;
    }
}
