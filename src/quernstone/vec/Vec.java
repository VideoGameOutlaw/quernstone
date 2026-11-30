package quernstone.vec;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Arrays;
import quernstone.type.Type;

/**
 * A flat column vector. Exactly one of l, d, o is non-null, chosen by type.phys(). nul is null when no value is NULL.
 * Boxed values (get/set): Boolean, Long (ints, DATE days, TIMESTAMP micros), Double, BigDecimal, String, Interval,
 * List (LIST and STRUCT), Map (MAP). A wide decimal is stored as its unscaled BigInteger.
 */
public final class Vec {
    public static final int SIZE = 2048;
    public final Type type;
    public long[] l;
    public double[] d;
    public Object[] o;
    public boolean[] nul;

    public Vec(Type type, int capacity) {
        this.type = type;
        switch (type.phys()) {
            case LONG -> l = new long[capacity];
            case DOUBLE -> d = new double[capacity];
            case OBJECT -> o = new Object[capacity];
        }
    }
    private Vec(Type t) { type = t; }
    public static Vec ofLongs(Type t, long[] v, boolean[] nul) { Vec r = new Vec(t); r.l = v; r.nul = nul; return r; }
    public static Vec ofDoubles(double[] v, boolean[] nul) { Vec r = new Vec(Type.DOUBLE); r.d = v; r.nul = nul; return r; }

    public int capacity() { return l != null ? l.length : d != null ? d.length : o.length; }
    public boolean isNull(int i) { return nul != null && nul[i]; }
    public void setNull(int i) {
        if (nul == null) nul = new boolean[capacity()];
        nul[i] = true;
        if (o != null) o[i] = null;
    }

    public Object get(int i) {
        if (nul != null && nul[i]) return null;
        return switch (type.kind()) {
            case BOOLEAN -> l[i] != 0;
            case INTEGER, BIGINT, DATE, TIMESTAMP, TIMESTAMPTZ -> l[i];
            case DOUBLE -> d[i];
            case DECIMAL -> l != null ? BigDecimal.valueOf(l[i], type.s()) : new BigDecimal((BigInteger) o[i], type.s());
            default -> o[i];
        };
    }
    public void set(int i, Object v) {
        if (v == null) { setNull(i); return; }
        if (nul != null) nul[i] = false;
        switch (type.kind()) {
            case BOOLEAN -> l[i] = (Boolean) v ? 1 : 0;
            case INTEGER, BIGINT, DATE, TIMESTAMP, TIMESTAMPTZ -> l[i] = (Long) v;
            case DOUBLE -> d[i] = (Double) v;
            case DECIMAL -> {
                BigInteger u = ((BigDecimal) v).setScale(type.s(), java.math.RoundingMode.HALF_UP).unscaledValue();
                if (l != null) l[i] = u.longValueExact(); else o[i] = u;
            }
            default -> o[i] = v;
        }
    }
    /** Copies one value; both vectors must have the same type. */
    public void copyFrom(int i, Vec src, int j) {
        if (src.nul != null && src.nul[j]) { setNull(i); return; }
        if (nul != null) nul[i] = false;
        if (l != null) l[i] = src.l[j]; else if (d != null) d[i] = src.d[j]; else o[i] = src.o[j];
    }
    /** A dense copy of the selected rows; sel may be null for the first n rows. */
    public Vec take(int[] sel, int n) {
        Vec r = new Vec(type);
        if (sel == null) {
            if (l != null) r.l = Arrays.copyOf(l, n); else if (d != null) r.d = Arrays.copyOf(d, n); else r.o = Arrays.copyOf(o, n);
            if (nul != null) r.nul = Arrays.copyOf(nul, n);
            return r;
        }
        if (l != null) { long[] x = r.l = new long[n]; for (int i = 0; i < n; i++) x[i] = l[sel[i]]; }
        else if (d != null) { double[] x = r.d = new double[n]; for (int i = 0; i < n; i++) x[i] = d[sel[i]]; }
        else { Object[] x = r.o = new Object[n]; for (int i = 0; i < n; i++) x[i] = o[sel[i]]; }
        if (nul != null) { boolean[] x = r.nul = new boolean[n]; for (int i = 0; i < n; i++) x[i] = nul[sel[i]]; }
        return r;
    }
    public static Vec fromBoxed(Type t, java.util.List<?> values) {
        Vec v = new Vec(t, values.size());
        for (int i = 0; i < values.size(); i++) v.set(i, values.get(i));
        return v;
    }
}
