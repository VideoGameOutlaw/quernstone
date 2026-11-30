package quernstone.exec.op;

import java.math.BigDecimal;
import java.time.LocalDate;
import quernstone.exec.expr.Values;
import quernstone.plan.Expr.Bound;
import quernstone.plan.Expr.Exclude;
import quernstone.plan.Expr.Frame;
import quernstone.plan.Expr.SortKey;
import quernstone.type.Interval;
import quernstone.type.SqlException;
import quernstone.type.Type;
import quernstone.vec.Vec;

/** Window frames of one sorted partition. Positions run from 0 to n-1. */
final class Frames {
    private final Frame f;
    private final int n;
    final int[] peerStart, peerEnd;
    private final int[] groupNo, groupStart;
    private final int groups;
    private final Vec key;
    private final SortKey sort;
    private final int[] order;
    private final int base;
    /** Bounds of the non-NULL order keys, for RANGE with an offset. */
    private int valueStart, valueEnd;

    Frames(Frame f, int n, int[] peerStart, int[] peerEnd, Vec[] keys, SortKey[] sorts, int[] order, int base) {
        this.f = f;
        this.n = n;
        this.peerStart = peerStart;
        this.peerEnd = peerEnd;
        this.order = order;
        this.base = base;
        groupNo = new int[n];
        groupStart = new int[n + 1];
        int g = 0;
        for (int i = 0; i < n; i = peerEnd[i]) {
            groupStart[g] = i;
            for (int j = i; j < peerEnd[i]; j++) groupNo[j] = g;
            g++;
        }
        groupStart[g] = n;
        groups = g;
        boolean ranged = f.mode() == quernstone.plan.Expr.FrameMode.RANGE && (f.start().offset() != null || f.end().offset() != null);
        if (ranged && sorts.length != 1) throw new SqlException("RANGE with an offset needs exactly one ORDER BY expression");
        key = ranged ? keys[0] : null;
        sort = ranged ? sorts[0] : null;
        if (ranged) {
            valueEnd = n;
            while (valueStart < n && key.isNull(order[base + valueStart])) valueStart++;
            while (valueEnd > valueStart && key.isNull(order[base + valueEnd - 1])) valueEnd--;
        }
    }
    private Object key(int i) { return key.get(order[base + i]); }

    private static long count(Bound b) {
        Object v = b.offset().value();
        long k = v instanceof Long l ? l : v instanceof BigDecimal d ? d.longValueExact() : -1;
        if (k < 0) throw new SqlException("a frame offset must be a non-negative integer");
        return k;
    }
    private static int clamp(long x, int n) { return (int) Math.max(0, Math.min(n, x)); }

    int start(int i) {
        Bound b = f.start();
        return switch (b.kind()) {
            case UNBOUNDED_PRECEDING -> 0;
            case UNBOUNDED_FOLLOWING -> n;
            case CURRENT -> f.mode() == quernstone.plan.Expr.FrameMode.ROWS ? i : peerStart[i];
            case PRECEDING, FOLLOWING -> offset(b, i, false);
        };
    }
    /** Exclusive. */
    int end(int i) {
        Bound b = f.end();
        return switch (b.kind()) {
            case UNBOUNDED_PRECEDING -> 0;
            case UNBOUNDED_FOLLOWING -> n;
            case CURRENT -> f.mode() == quernstone.plan.Expr.FrameMode.ROWS ? i + 1 : peerEnd[i];
            case PRECEDING, FOLLOWING -> offset(b, i, true);
        };
    }
    private int offset(Bound b, int i, boolean end) {
        boolean back = b.kind() == quernstone.plan.Expr.BoundKind.PRECEDING;
        switch (f.mode()) {
            case ROWS -> { long k = Math.min(count(b), n); return clamp((back ? i - k : i + k) + (end ? 1 : 0), n); }
            case GROUPS -> {
                long k = Math.min(count(b), n), g = (back ? groupNo[i] - k : groupNo[i] + k) + (end ? 1 : 0);
                return g < 0 ? 0 : g >= groups ? n : groupStart[(int) g];
            }
            case RANGE -> {
                Object v = key(i);
                if (v == null) return end ? peerEnd[i] : peerStart[i];
                int lo = valueStart, hi = valueEnd;
                boolean minus = back != sort.desc();
                while (lo < hi) {
                    int mid = (lo + hi) >>> 1;
                    int c = against(key(mid), v, b.offset().value(), minus);
                    if (sort.desc()) c = -c;
                    if (c > 0 || !end && c == 0) hi = mid; else lo = mid + 1;
                }
                return lo;
            }
        }
        throw new IllegalStateException();
    }
    /** Compares x with v minus or plus the offset. */
    private int against(Object x, Object v, Object off, boolean minus) {
        Type t = key.type;
        if (off instanceof Interval iv) {
            if (!t.isTime()) throw new SqlException("an INTERVAL frame offset needs a date or time ORDER BY");
            if (iv.months() < 0 || iv.days() < 0 || iv.micros() < 0) throw new SqlException("a frame offset must not be negative");
            long day = t.kind() == Type.Kind.DATE ? Interval.DAY : 1;
            return Long.compare((Long) x * day, shift((Long) v * day, minus ? iv.negate() : iv));
        }
        if (t.kind() == Type.Kind.DOUBLE) {
            double o = ((Number) off).doubleValue(), d = (Double) v;
            if (!(o >= 0)) throw new SqlException("a frame offset must not be negative");
            return Values.compareDoubles((Double) x, minus ? d - o : d + o);
        }
        if (!t.isNumeric() && t.kind() != Type.Kind.DATE) throw new SqlException("RANGE with an offset needs a numeric or time ORDER BY");
        BigDecimal o = dec(off);
        if (o.signum() < 0) throw new SqlException("a frame offset must not be negative");
        return dec(x).compareTo(minus ? dec(v).subtract(o) : dec(v).add(o));
    }
    private static BigDecimal dec(Object o) { return o instanceof BigDecimal b ? b : o instanceof Long l ? BigDecimal.valueOf(l) : BigDecimal.valueOf((Double) o); }
    private static long shift(long micros, Interval iv) {
        long days = Math.floorDiv(micros, Interval.DAY), rest = Math.floorMod(micros, Interval.DAY);
        LocalDate d = LocalDate.ofEpochDay(days).plusMonths(iv.months()).plusDays(iv.days());
        return Math.addExact(Math.addExact(d.toEpochDay() * Interval.DAY, rest), iv.micros());
    }

    /** Writes up to three [from, to) ranges for row i into r and returns how many. */
    int ranges(int i, int[] r) {
        int s = start(i), e = end(i);
        if (s >= e) return 0;
        int a, b;
        switch (f.exclude()) {
            case NONE -> { r[0] = s; r[1] = e; return 1; }
            case CURRENT_ROW -> { a = i; b = i + 1; }
            case GROUP, TIES -> { a = peerStart[i]; b = peerEnd[i]; }
            default -> throw new IllegalStateException();
        }
        int k = 0;
        if (s < Math.min(e, a)) { r[k++] = s; r[k++] = Math.min(e, a); }
        if (f.exclude() == Exclude.TIES && i >= s && i < e) { r[k++] = i; r[k++] = i + 1; }
        if (Math.max(s, b) < e) { r[k++] = Math.max(s, b); r[k++] = e; }
        return k / 2;
    }
}
