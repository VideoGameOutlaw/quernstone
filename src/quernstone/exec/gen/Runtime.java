package quernstone.exec.gen;

import java.math.BigDecimal;
import java.math.BigInteger;
import quernstone.exec.expr.Casts;
import quernstone.exec.expr.Kernels;
import quernstone.exec.expr.LikePattern;
import quernstone.exec.expr.Scalars;
import quernstone.exec.expr.Values;
import quernstone.type.SqlException;
import quernstone.type.Type;

/** Helpers called by generated code. Public because hidden classes link to them by name. */
public final class Runtime {
    private Runtime() { }
    public static int compare(double a, double b) { return Values.compareDoubles(a, b); }
    public static int compare(Object a, Object b) { return Values.compareStrings((String) a, (String) b); }
    /** 0 when equal, so it can stand in for compare under = and &lt;&gt;. */
    public static int differ(Object a, Object b) { return a.equals(b) ? 0 : 1; }
    public static int like(Object s, Object p) { return ((LikePattern) p).test((String) s) ? 1 : 0; }
    public static long divide(long a, long b) { return Math.divideExact(a, b); }
    public static long remainder(long a, long b) { return b == -1 ? 0 : a % b; }
    public static double decimalToDouble(long v, long scale) { return Kernels.decimalToDouble(v, (int) scale); }
    public static long doubleToLong(double v) {
        if (!(v >= -0x1p63 && v < 0x1p63)) throw new SqlException("value " + v + " is out of range for BIGINT");
        return (long) v;
    }
    public static long toInteger(long v) {
        if (v != (int) v) throw new SqlException("value " + v + " is out of range for INTEGER");
        return v;
    }
    /** v * factor, which must stay within (-max, max) after scaling; max is given before scaling. */
    public static long rescale(long v, long factor, long max) {
        if (v >= max || v <= -max) throw new SqlException("decimal overflow: value does not fit");
        return v * factor;
    }

    /** A call of the boxed definition of a function or cast from generated code. Holds per-thread argument space. */
    public static final class Boxed {
        private final String fn;
        private final Type[] types;
        private final Type result;
        private final Object[] args;
        private final boolean lenient;
        /** fn null means a cast of the only argument. */
        Boxed(String fn, Type[] types, Type result, boolean lenient) {
            this.fn = fn;
            this.types = types;
            this.result = result;
            this.lenient = lenient;
            args = new Object[types.length];
        }
        public void put(int i, int isNull, long v) {
            args[i] = isNull != 0 ? null : switch (types[i].kind()) {
                case BOOLEAN -> v != 0;
                case DECIMAL -> BigDecimal.valueOf(v, types[i].s());
                default -> (Object) v;
            };
        }
        public void put(int i, int isNull, double v) { args[i] = isNull != 0 ? null : (Object) v; }
        public void put(int i, int isNull, Object v) { args[i] = isNull != 0 ? null : v instanceof BigInteger b ? new BigDecimal(b, types[i].s()) : v; }
        public Object call() {
            Object[] a = args.clone();
            if (fn != null) return Scalars.eval(fn, a, types, result);
            if (!lenient) return Casts.cast(a[0], types[0], result);
            try { return Casts.cast(a[0], types[0], result); } catch (SqlException e) { return null; }
        }
        public long toLong(Object v) {
            return v instanceof Boolean b ? b ? 1 : 0 : v instanceof BigDecimal d ? d.setScale(result.s(), java.math.RoundingMode.HALF_UP).unscaledValue().longValueExact() : (Long) v;
        }
        public double toDouble(Object v) { return (Double) v; }
        public Object toObject(Object v) { return v instanceof BigDecimal d && result.isDecimal() ? d.setScale(result.s(), java.math.RoundingMode.HALF_UP).unscaledValue() : v; }
    }
}
