package quernstone.codec;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import quernstone.type.Interval;

/** 64-bit hashes. Equal SQL values of one type hash alike: -0.0 as 0.0, 1.50 as 1.5. */
public final class Hash {
    private Hash() { }
    public static long ofLong(long x) {
        x = (x ^ x >>> 32) * 0xd6e8feb86659fd93L;
        x = (x ^ x >>> 32) * 0xd6e8feb86659fd93L;
        return x ^ x >>> 32;
    }
    public static long ofDouble(double v) { return ofLong(Double.doubleToLongBits(v + 0.0)); }
    public static long ofString(String s) {
        long h = 0x9e3779b97f4a7c15L ^ s.length();
        for (int i = 0; i < s.length(); i++) h = (h ^ s.charAt(i)) * 0x100000001b3L;
        return ofLong(h);
    }
    public static long combine(long a, long b) { return ofLong(a * 31 + b); }
    public static long ofObject(Object o) {
        return switch (o) {
            case null -> 0x5bd1e9955bd1e995L;
            case Boolean b -> ofLong(b ? 1 : 0);
            case Long v -> ofLong(v);
            case Double v -> ofDouble(v);
            case String s -> ofString(s);
            case BigDecimal v -> ofLong(v.signum() == 0 ? 0 : v.stripTrailingZeros().hashCode());
            case BigInteger v -> ofLong(v.hashCode());
            case Interval v -> ofLong(v.hashCode());
            case List<?> l -> {
                long h = l.size();
                for (Object x : l) h = combine(h, ofObject(x));
                yield ofLong(h);
            }
            case Map<?, ?> m -> {
                long h = m.size();
                for (var e : m.entrySet()) h += combine(ofObject(e.getKey()), ofObject(e.getValue()));
                yield ofLong(h);
            }
            default -> ofLong(o.hashCode());
        };
    }
}
