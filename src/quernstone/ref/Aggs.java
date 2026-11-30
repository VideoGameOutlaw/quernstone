package quernstone.ref;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import quernstone.exec.expr.Aggregates;
import quernstone.plan.Expr.AggCall;
import quernstone.type.SqlException;
import quernstone.type.Type;

/** Aggregates over an explicit list of rows. The common ones are computed here; the rest use the engine's own states. */
final class Aggs {
    private Aggs() { }

    static Object run(Reference ref, AggCall a, List<Object[]> in, Env e) {
        var rows = new ArrayList<Object[]>();
        for (Object[] r : in) if (a.filter() == null || ref.ev.isTrue(a.filter(), e.with(r))) rows.add(r);
        if (!a.order().isEmpty()) rows.sort(ref.by(a.order(), e));
        var args = new ArrayList<List<Object>>();
        var seen = new HashSet<List<Object>>();
        for (Object[] r : rows) {
            List<Object> v = ref.ev.all(a.args(), e.with(r));
            if (!a.distinct() || seen.add(Order.keys(v))) args.add(v);
        }
        if (a.args().isEmpty() && a.fn().startsWith("count")) return (long) args.size();
        var vals = new ArrayList<Object>();
        for (List<Object> v : args) if (!v.isEmpty() && v.get(0) != null) vals.add(v.get(0));
        switch (a.fn()) {
            case "count": return (long) vals.size();
            case "min", "max": {
                Object best = null;
                for (Object v : vals) if (best == null || (Order.compare(v, best) < 0) == a.fn().equals("min") && Order.compare(v, best) != 0) best = v;
                return best;
            }
            case "bool_and": return vals.isEmpty() ? null : (Object) !vals.contains(false);
            case "bool_or": return vals.isEmpty() ? null : (Object) vals.contains(true);
            case "sum", "avg": {
                if (vals.isEmpty()) return null;
                boolean avg = a.fn().equals("avg");
                if (vals.get(0) instanceof Double) {
                    double s = 0;
                    for (Object v : vals) s += (Double) v;
                    return avg ? s / vals.size() : s;
                }
                if (!(vals.get(0) instanceof Long) && !(vals.get(0) instanceof BigDecimal)) break;
                BigDecimal s = BigDecimal.ZERO;
                for (Object v : vals) s = s.add(v instanceof Long l ? BigDecimal.valueOf(l) : (BigDecimal) v);
                if (a.type().kind() == Type.Kind.DOUBLE) return avg ? s.doubleValue() / vals.size() : s.doubleValue();
                if (avg) s = s.divide(BigDecimal.valueOf(vals.size()), a.type().s(), RoundingMode.HALF_UP);
                if (a.type().isDecimal()) return s.setScale(a.type().s(), RoundingMode.HALF_UP);
                try { return s.longValueExact(); } catch (ArithmeticException x) { throw new SqlException("BIGINT overflow in sum", x); }
            }
            default: break;
        }
        var f = Aggregates.create(a);
        Object state = f.init();
        for (List<Object> v : args) f.add(state, v.toArray());
        return f.finish(state);
    }
}
