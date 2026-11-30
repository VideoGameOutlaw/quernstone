package quernstone.opt;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import quernstone.plan.Expr;
import quernstone.plan.Expr.*;
import quernstone.plan.Rel;
import quernstone.plan.Rel.*;
import quernstone.type.Type;

/** Small questions about expressions and plans that several rules ask. */
final class RelUtil {
    private RelUtil() { }
    private static final Set<String> VOLATILE = Set.of("random", "rand", "uuid", "gen_random_uuid", "setseed");
    private static final Set<String> STRICT = Set.of("=", "<>", "<", "<=", ">", ">=", "+", "-", "*", "/", "%", "neg", "like", "not", "||", "abs", "lower", "upper", "length");
    private static final Set<String> COMPARISONS = Set.of("=", "<>", "<", "<=", ">", ">=");

    static boolean isCmp(String fn) { return COMPARISONS.contains(fn); }
    static boolean call(Expr e, String fn) { return e instanceof Call c && c.fn().equals(fn); }
    static Expr indf(Expr a, Expr b) { return Expr.bool("is_not_distinct", a, b); }
    static Expr notNull(Expr e) { return Expr.bool("not", Expr.bool("is_null", e)); }
    static String flip(String op) {
        return switch (op) { case "<" -> ">"; case "<=" -> ">="; case ">" -> "<"; case ">=" -> "<="; default -> op; };
    }
    static boolean isVolatile(Expr e) {
        if (e instanceof Call c && VOLATILE.contains(c.fn())) return true;
        for (Expr x : e.children()) if (isVolatile(x)) return true;
        return false;
    }
    /** True when evaluating e on a row it was not meant for could raise an error. Integer overflow is not considered. */
    static boolean canFail(Expr e) {
        if (e instanceof Cast c && !c.lenient() && !safeCast(c.arg().type(), c.type())) return true;
        if (e instanceof Call c && c.fn().equals("error")) return true;
        for (Expr x : e.children()) if (canFail(x)) return true;
        return false;
    }
    private static boolean safeCast(Type f, Type t) {
        if (f.equals(t) || f.kind() == Type.Kind.NULL || t.kind() == Type.Kind.VARCHAR) return true;
        if (f.kind() == Type.Kind.BOOLEAN && t.isInt()) return true;
        if (f.kind() == Type.Kind.INTEGER && t.kind() == Type.Kind.BIGINT) return true;
        if (f.isNumeric() && t.kind() == Type.Kind.DOUBLE) return true;
        if ((f.isInt() || f.isDecimal()) && t.isDecimal()) {
            Type d = f.asDecimal();
            return t.s() >= d.s() && t.p() - t.s() >= d.p() - d.s();
        }
        return f.isTime() && t.isTime();
    }
    static boolean pinned(Expr e) { return isVolatile(e) || canFail(e); }
    static boolean hasVolatile(Rel r) {
        for (Expr e : r.exprs()) if (isVolatile(e)) return true;
        for (Rel i : r.inputs()) if (hasVolatile(i)) return true;
        return r instanceof Shared s && hasVolatile(s.def().plan);
    }
    static Expr subst(Expr e, Map<Col, ? extends Expr> m) {
        if (m.isEmpty()) return e;
        return e.map(x -> x instanceof Col c && m.containsKey(c) ? m.get(c) : x);
    }
    static List<Expr> substAll(Collection<? extends Expr> es, Map<Col, ? extends Expr> m) {
        var r = new ArrayList<Expr>();
        for (Expr e : es) r.add(subst(e, m));
        return r;
    }
    static boolean within(Expr e, Collection<Col> cols) { return cols.containsAll(e.cols()); }
    static Set<Col> set(Collection<Col> c) { return new LinkedHashSet<>(c); }
    static Rel filter(Rel in, List<Expr> preds) {
        Expr p = Expr.and(new ArrayList<>(new LinkedHashSet<>(preds)));
        return Expr.isTrue(p) ? in : new Filter(in, p);
    }
    static Rel project(Rel in, List<Col> cols) { return in.out().equals(cols) ? in : new Project(in, List.copyOf(cols), List.copyOf(cols)); }
    static Join join(JoinKind k, Rel l, Rel r, Expr on) { return new Join(k, l, r, on, null, false); }
    static Values empty(List<Col> cols) { return new Values(List.copyOf(cols), List.of()); }
    static boolean isEmpty(Rel r) { return r instanceof Values v && v.rows().isEmpty(); }
    /** One row without columns. */
    static Values unit() { return new Values(List.of(), List.of(List.of())); }
    static <T> List<T> concat(List<? extends T> a, List<? extends T> b) {
        var r = new ArrayList<T>(a);
        r.addAll(b);
        return r;
    }
    static Map<Col, Expr> zip(List<Col> from, List<? extends Expr> to) {
        var m = new HashMap<Col, Expr>();
        for (int i = 0; i < from.size(); i++) m.put(from.get(i), to.get(i));
        return m;
    }
    /** True when e is certainly NULL on rows where every column in s is NULL. */
    static boolean strict(Expr e, Set<Col> s) {
        return switch (e) {
            case Col c -> s.contains(c);
            case Const c -> c.value() == null;
            case Cast c -> strict(c.arg(), s);
            case Call c when STRICT.contains(c.fn()) -> c.args().stream().anyMatch(a -> strict(a, s));
            default -> false;
        };
    }
    /** True when pred certainly is not TRUE on rows where every column in s is NULL. */
    static boolean rejectsNull(Expr pred, Set<Col> s) {
        if (pred instanceof Const c) return !Boolean.TRUE.equals(c.value());
        if (strict(pred, s)) return true;
        if (pred instanceof Call c) {
            if (c.fn().equals("and")) return c.args().stream().anyMatch(a -> rejectsNull(a, s));
            if (c.fn().equals("or")) return c.args().stream().allMatch(a -> rejectsNull(a, s));
            if (c.fn().equals("not") && c.args().get(0) instanceof Call n && n.fn().equals("is_null")) return strict(n.args().get(0), s);
            if (c.fn().equals("is_not_null")) return strict(c.args().get(0), s);
        }
        return false;
    }
    /** Rewrites every node bottom-up, not entering shared definitions. */
    static Rel bottomUp(Rel r, UnaryOperator<Rel> f) { return f.apply(r.mapInputs(i -> bottomUp(i, f))); }
    /** Shared definitions reachable from r, innermost first. */
    static void defs(Rel r, LinkedHashSet<SharedDef> into) {
        for (Rel i : r.inputs()) defs(i, into);
        if (r instanceof Shared s && !into.contains(s.def())) {
            defs(s.def().plan, into);
            into.add(s.def());
        }
    }
    static boolean isScalarAgg(Rel r) {
        return r instanceof Aggregate a && a.keys().isEmpty() || r instanceof Project p && isScalarAgg(p.in());
    }
    static boolean isDistinct(Rel r) { return r instanceof Aggregate a && a.aggs().isEmpty() && !a.keys().isEmpty(); }
    static List<Join> regionJoins(Rel r, List<Join> into) {
        if (r instanceof Join j && j.kind() == JoinKind.INNER && !j.dependent()) {
            into.add(j);
            regionJoins(j.left(), into);
            regionJoins(j.right(), into);
        }
        return into;
    }
    /** Free columns, also looking into shared definitions. */
    static Set<Col> freeDeep(Rel r) {
        var f = new LinkedHashSet<Col>(r.free());
        var ds = new LinkedHashSet<SharedDef>();
        defs(r, ds);
        for (SharedDef d : ds) f.addAll(d.plan.free());
        return f;
    }
}
