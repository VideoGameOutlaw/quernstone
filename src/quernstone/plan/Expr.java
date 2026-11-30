package quernstone.plan;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;
import quernstone.type.Type;

/** A bound scalar expression. Columns are identified by a plan-wide unique id. */
public sealed interface Expr {
    Type type();

    record Col(int id, String name, Type type) implements Expr {
        @Override public boolean equals(Object o) { return o instanceof Col c && c.id == id; }
        @Override public int hashCode() { return id; }
        @Override public String toString() { return name + "#" + id; }
    }
    record Const(Object value, Type type) implements Expr {
        @Override public String toString() { return value == null ? "NULL" : value instanceof String s ? "'" + s.replace("'", "''") + "'" : value.toString(); }
    }
    /** Operators and functions by lower-case name: and or not = <> < <= > >= is_null is_not_distinct + - * / % neg || like ... */
    record Call(String fn, List<Expr> args, Type type) implements Expr {
        @Override public String toString() {
            if (args.size() == 2 && !Character.isLetter(fn.charAt(0)) || fn.equals("and") || fn.equals("or")) {
                var s = new ArrayList<String>();
                for (Expr a : args) s.add(a.toString());
                return "(" + String.join(" " + fn + " ", s) + ")";
            }
            return fn + args.toString().replaceFirst("^\\[", "(").replaceFirst("]$", ")");
        }
    }
    /** Searched CASE; orElse is never null (a NULL constant when the query has no ELSE). */
    record Case(List<Expr> whens, List<Expr> thens, Expr orElse, Type type) implements Expr { }
    record Cast(Expr arg, Type type, boolean lenient) implements Expr {
        @Override public String toString() { return "cast(" + arg + " as " + type + ")"; }
    }
    enum SubKind { SCALAR, EXISTS, ANY }
    /** Exists only before unnesting. ANY means: lhs[i] op plan.out[i], AND-ed over i, OR-ed over rows, in ternary logic. */
    record Subquery(SubKind kind, Rel plan, List<Expr> lhs, String op, Type type) implements Expr { }

    record SortKey(Expr e, boolean desc, boolean nullsFirst) { }
    record AggCall(String fn, boolean distinct, List<Expr> args, Expr filter, List<SortKey> order, Type type) { }
    enum FrameMode { ROWS, RANGE, GROUPS }
    enum BoundKind { UNBOUNDED_PRECEDING, PRECEDING, CURRENT, FOLLOWING, UNBOUNDED_FOLLOWING }
    enum Exclude { NONE, CURRENT_ROW, GROUP, TIES }
    /** offset is a constant (Long, Double, BigDecimal or Interval) for PRECEDING and FOLLOWING, else null. */
    record Bound(BoundKind kind, Const offset) { }
    record Frame(FrameMode mode, Bound start, Bound end, Exclude exclude) {
        public static final Frame DEFAULT = new Frame(FrameMode.RANGE, new Bound(BoundKind.UNBOUNDED_PRECEDING, null), new Bound(BoundKind.CURRENT, null), Exclude.NONE);
    }
    /** agg is true when fn is an aggregate used as a window function. Without ORDER BY the default frame is the whole partition (all rows are peers). */
    record WinCall(String fn, boolean agg, List<Expr> args, Expr filter, List<Expr> partition, List<SortKey> order, Frame frame, boolean ignoreNulls, Type type) { }

    Const TRUE = new Const(true, Type.BOOLEAN), FALSE = new Const(false, Type.BOOLEAN);
    static Const nullOf(Type t) { return new Const(null, t); }
    static Expr call(String fn, Type t, Expr... a) { return new Call(fn, List.of(a), t); }
    static Expr bool(String fn, Expr... a) { return new Call(fn, List.of(a), Type.BOOLEAN); }
    static boolean isTrue(Expr e) { return e instanceof Const c && Boolean.TRUE.equals(c.value()); }

    /** Flattens nested ANDs, dropping TRUE. */
    static List<Expr> conjuncts(Expr e) {
        var r = new ArrayList<Expr>();
        split(e, r);
        return r;
    }
    private static void split(Expr e, List<Expr> r) {
        if (e instanceof Call c && c.fn().equals("and")) for (Expr a : c.args()) split(a, r);
        else if (e != null && !isTrue(e)) r.add(e);
    }
    static Expr and(List<Expr> es) {
        var r = new ArrayList<Expr>();
        for (Expr e : es) split(e, r);
        return r.isEmpty() ? TRUE : r.size() == 1 ? r.get(0) : new Call("and", List.copyOf(r), Type.BOOLEAN);
    }
    static Expr and(Expr... es) { return and(List.of(es)); }

    /** Direct children; a subquery's lhs but not its plan. */
    default List<Expr> children() {
        return switch (this) {
            case Call c -> c.args();
            case Case c -> {
                var r = new ArrayList<Expr>(c.whens());
                r.addAll(c.thens());
                r.add(c.orElse());
                yield r;
            }
            case Cast c -> List.of(c.arg());
            case Subquery s -> s.lhs();
            case Col c -> List.of();
            case Const c -> List.of();
        };
    }
    /** Rebuilds bottom-up, applying f to every node after its children. */
    default Expr map(UnaryOperator<Expr> f) {
        return f.apply(switch (this) {
            case Call c -> new Call(c.fn(), mapAll(c.args(), f), c.type());
            case Case c -> new Case(mapAll(c.whens(), f), mapAll(c.thens(), f), c.orElse().map(f), c.type());
            case Cast c -> new Cast(c.arg().map(f), c.type(), c.lenient());
            case Subquery s -> new Subquery(s.kind(), s.plan(), mapAll(s.lhs(), f), s.op(), s.type());
            case Col c -> c;
            case Const c -> c;
        });
    }
    static List<Expr> mapAll(List<Expr> es, UnaryOperator<Expr> f) {
        var r = new ArrayList<Expr>(es.size());
        for (Expr e : es) r.add(e.map(f));
        return List.copyOf(r);
    }
    static SortKey map(SortKey k, UnaryOperator<Expr> f) { return new SortKey(k.e().map(f), k.desc(), k.nullsFirst()); }
    static List<SortKey> mapKeys(List<SortKey> ks, UnaryOperator<Expr> f) { return ks.stream().map(k -> map(k, f)).toList(); }
    static AggCall map(AggCall a, UnaryOperator<Expr> f) {
        return new AggCall(a.fn(), a.distinct(), mapAll(a.args(), f), a.filter() == null ? null : a.filter().map(f), mapKeys(a.order(), f), a.type());
    }
    static WinCall map(WinCall w, UnaryOperator<Expr> f) {
        return new WinCall(w.fn(), w.agg(), mapAll(w.args(), f), w.filter() == null ? null : w.filter().map(f), mapAll(w.partition(), f), mapKeys(w.order(), f), w.frame(), w.ignoreNulls(), w.type());
    }
    /** Every column mentioned, including free columns of subquery plans. */
    default Set<Col> cols() {
        var r = new LinkedHashSet<Col>();
        collect(r);
        return r;
    }
    default void collect(Set<Col> into) {
        if (this instanceof Col c) into.add(c);
        if (this instanceof Subquery s) into.addAll(s.plan().free());
        for (Expr e : children()) e.collect(into);
    }
    default boolean hasSubquery() {
        if (this instanceof Subquery) return true;
        for (Expr e : children()) if (e.hasSubquery()) return true;
        return false;
    }
}
