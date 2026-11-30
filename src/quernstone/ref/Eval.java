package quernstone.ref;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import quernstone.exec.expr.Casts;
import quernstone.exec.expr.Scalars;
import quernstone.plan.Expr;
import quernstone.type.SqlException;
import quernstone.type.Type;

/** Row-at-a-time expression evaluation, written apart from the vectorised and generated code. */
final class Eval {
    private final Reference ref;
    Eval(Reference ref) { this.ref = ref; }

    boolean isTrue(Expr e, Env env) { return Boolean.TRUE.equals(eval(e, env)); }

    Object eval(Expr e, Env env) {
        return switch (e) {
            case Expr.Const c -> c.value();
            case Expr.Col c -> env.get(c);
            case Expr.Cast c -> {
                Object v = eval(c.arg(), env);
                if (v == null) yield null;
                if (!c.lenient()) yield Casts.cast(v, c.arg().type(), c.type());
                try { yield Casts.cast(v, c.arg().type(), c.type()); } catch (SqlException x) { yield null; }
            }
            case Expr.Case c -> {
                for (int i = 0; i < c.whens().size(); i++) if (isTrue(c.whens().get(i), env)) yield eval(c.thens().get(i), env);
                yield eval(c.orElse(), env);
            }
            case Expr.Subquery s -> subquery(s, env);
            case Expr.Call c -> call(c, env);
        };
    }

    private Object subquery(Expr.Subquery s, Env env) {
        List<Object[]> rows = ref.run(s.plan(), env);
        return switch (s.kind()) {
            case EXISTS -> !rows.isEmpty();
            case SCALAR -> {
                if (rows.size() > 1) throw new SqlException("scalar subquery returned more than one row");
                yield rows.isEmpty() ? null : rows.get(0)[0];
            }
            case ANY -> {
                Object[] lhs = new Object[s.lhs().size()];
                for (int i = 0; i < lhs.length; i++) lhs[i] = eval(s.lhs().get(i), env);
                boolean unknown = false;
                for (Object[] r : rows) {
                    Boolean all = true;
                    for (int i = 0; i < lhs.length && !Boolean.FALSE.equals(all); i++) {
                        Boolean b = lhs[i] == null || r[i] == null ? null : (Boolean) test(s.op(), lhs[i], r[i]);
                        all = b == null ? null : b ? all : Boolean.FALSE;
                    }
                    if (Boolean.TRUE.equals(all)) yield true;
                    if (all == null) unknown = true;
                }
                yield unknown ? null : Boolean.FALSE;
            }
        };
    }

    private static Object test(String op, Object a, Object b) {
        int c = Order.compare(a, b);
        return switch (op) {
            case "=" -> c == 0;
            case "<>" -> c != 0;
            case "<" -> c < 0;
            case "<=" -> c <= 0;
            case ">" -> c > 0;
            case ">=" -> c >= 0;
            default -> throw new SqlException("unknown comparison " + op);
        };
    }

    private Object call(Expr.Call c, Env env) {
        List<Expr> a = c.args();
        switch (c.fn()) {
            case "and", "or" -> {
                boolean stop = c.fn().equals("or"), unknown = false;
                for (Expr x : a) {
                    Object v = eval(x, env);
                    if (v == null) unknown = true;
                    else if ((Boolean) v == stop) return stop;
                }
                return unknown ? null : (Object) !stop;
            }
            case "not" -> { Object v = eval(a.get(0), env); return v == null ? null : (Object) !(Boolean) v; }
            case "is_null" -> { return eval(a.get(0), env) == null; }
            case "is_not_null" -> { return eval(a.get(0), env) != null; }
            case "is_not_distinct" -> { return Order.same(eval(a.get(0), env), eval(a.get(1), env)); }
            case "is_distinct" -> { return !Order.same(eval(a.get(0), env), eval(a.get(1), env)); }
            case "=", "<>", "<", "<=", ">", ">=" -> {
                Object x = eval(a.get(0), env), y = eval(a.get(1), env);
                return x == null || y == null ? null : test(c.fn(), x, y);
            }
            case "coalesce" -> {
                for (Expr x : a) { Object v = eval(x, env); if (v != null) return v; }
                return null;
            }
            default -> { }
        }
        Object[] v = new Object[a.size()];
        Type[] t = new Type[v.length];
        for (int i = 0; i < v.length; i++) { v[i] = eval(a.get(i), env); t[i] = a.get(i).type(); }
        if (v.length == 2 && "+-*/%".contains(c.fn())) {
            if (v[0] == null || v[1] == null) return null;
            Object r = arith(c.fn(), v[0], v[1], t, c.type());
            if (r != NONE) return r == NIL ? null : r;
        }
        return Scalars.eval(c.fn(), v, t, c.type());
    }

    private static final Object NONE = new Object(), NIL = new Object();
    private static Object arith(String op, Object a, Object b, Type[] t, Type out) {
        if (out.isInt() && t[0].isInt() && t[1].isInt()) {
            long x = (Long) a, y = (Long) b;
            try {
                return switch (op) {
                    case "+" -> Math.addExact(x, y);
                    case "-" -> Math.subtractExact(x, y);
                    case "*" -> Math.multiplyExact(x, y);
                    case "/" -> y == 0 ? NIL : y == -1 ? Math.negateExact(x) : x / y;
                    default -> y == 0 ? NIL : y == -1 ? 0L : x % y;
                };
            } catch (ArithmeticException e) {
                throw new SqlException("BIGINT overflow in " + op, e);
            }
        }
        if (a instanceof Double x && b instanceof Double y) return switch (op) {
            case "+" -> x + y;
            case "-" -> x - y;
            case "*" -> x * y;
            case "/" -> y == 0 ? NIL : x / y;
            default -> y == 0 ? NIL : x % y;
        };
        if (a instanceof BigDecimal x && b instanceof BigDecimal y && out.isDecimal() && "+-*".contains(op)) {
            BigDecimal r = op.equals("+") ? x.add(y) : op.equals("-") ? x.subtract(y) : x.multiply(y);
            r = r.setScale(out.s(), RoundingMode.HALF_UP);
            if (r.precision() > out.p() && r.signum() != 0) throw new SqlException("DECIMAL overflow in " + op);
            return r;
        }
        return NONE;
    }

    List<Object> all(List<Expr> es, Env env) {
        var r = new ArrayList<Object>(es.size());
        for (Expr e : es) r.add(eval(e, env));
        return r;
    }
}
