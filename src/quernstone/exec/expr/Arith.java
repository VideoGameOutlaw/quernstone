package quernstone.exec.expr;

import java.math.BigDecimal;
import java.math.RoundingMode;
import quernstone.type.Interval;
import quernstone.type.Type;
import quernstone.type.Type.Kind;

/** Arithmetic on non-null boxed values. Division and remainder by zero give NULL. */
final class Arith {
    private Arith() { }

    static Object binary(String fn, Object a, Object b, Type ta, Type tb, Type r) {
        if (ta.kind() == Kind.INTERVAL || tb.kind() == Kind.INTERVAL || ta.isTime() || tb.isTime()) return time(fn, a, b, ta, tb);
        if (a instanceof Long x) {
            long y = (Long) b;
            return switch (fn) {
                case "+" -> Math.addExact(x, y);
                case "-" -> Math.subtractExact(x, y);
                case "*" -> Math.multiplyExact(x, y);
                case "/" -> y == 0 ? null : (Object) Math.divideExact(x, y);
                default -> y == 0 ? null : y == -1 ? (Object) 0L : (Object) (x % y);
            };
        }
        if (a instanceof Double x) {
            double y = (Double) b;
            return switch (fn) {
                case "+" -> x + y;
                case "-" -> x - y;
                case "*" -> x * y;
                case "/" -> y == 0 ? null : (Object) (x / y);
                default -> y == 0 ? null : (Object) (x % y);
            };
        }
        BigDecimal x = (BigDecimal) a, y = (BigDecimal) b;
        return switch (fn) {
            case "+" -> Casts.fit(x.add(y), r);
            case "-" -> Casts.fit(x.subtract(y), r);
            case "*" -> Casts.fit(x.multiply(y), r);
            case "/" -> y.signum() == 0 ? null : Casts.fit(x.divide(y, r.s(), RoundingMode.HALF_UP), r);
            default -> y.signum() == 0 ? null : Casts.fit(x.remainder(y), r);
        };
    }
    private static Object time(String fn, Object a, Object b, Type ta, Type tb) {
        if (a instanceof Interval i && b instanceof Interval j) return fn.equals("+") ? i.plus(j) : i.plus(j.negate());
        if (fn.equals("*")) return a instanceof Interval i ? i.times((Long) b) : ((Interval) b).times((Long) a);
        if (a instanceof Interval i) return Dates.shift((Long) b, i);
        if (b instanceof Interval i) return Dates.shift((Long) a, fn.equals("+") ? i : i.negate());
        long x = (Long) a, y = (Long) b;
        if (ta.isTime() && tb.isTime()) {
            if (ta.kind() == Kind.DATE) return Math.subtractExact(x, y);
            long d = Math.subtractExact(x, y);
            return new Interval(0, Math.toIntExact(d / Interval.DAY), d % Interval.DAY);
        }
        long v = fn.equals("+") ? Math.addExact(x, y) : Math.subtractExact(x, y);
        Casts.date(v);
        return v;
    }
    static Object negate(Object a) {
        if (a instanceof Long x) return Math.negateExact(x);
        if (a instanceof Double x) return -x;
        if (a instanceof Interval i) return i.negate();
        return ((BigDecimal) a).negate();
    }
    static Object round(String fn, Object a, int n, Type r) {
        if (a instanceof Long x) {
            if (n >= 0) return x;
            if (n < -18) return 0L;
            BigDecimal b = BigDecimal.valueOf(x).setScale(n, fn.equals("round") ? RoundingMode.HALF_UP : RoundingMode.DOWN);
            return b.longValueExact();
        }
        if (a instanceof Double x) {
            if (Double.isNaN(x) || Double.isInfinite(x)) return x;
            switch (fn) {
                case "floor": return Math.floor(x);
                case "ceil", "ceiling": return Math.ceil(x);
                default: break;
            }
            if (n > 300) return x;
            if (n < -300) return 0.0;
            if (n == 0 && fn.equals("trunc")) return x < 0 ? Math.ceil(x) : Math.floor(x);
            return BigDecimal.valueOf(x).setScale(n, fn.equals("round") ? RoundingMode.HALF_UP : RoundingMode.DOWN).doubleValue();
        }
        BigDecimal b = (BigDecimal) a;
        RoundingMode m = switch (fn) {
            case "round" -> RoundingMode.HALF_UP;
            case "trunc" -> RoundingMode.DOWN;
            case "floor" -> RoundingMode.FLOOR;
            default -> RoundingMode.CEILING;
        };
        if (n < -40) return BigDecimal.ZERO.setScale(r.s());
        return Casts.fit(b.setScale(Math.min(n, b.scale()), m), r);
    }
}
