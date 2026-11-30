package quernstone.exec.expr;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import quernstone.type.Interval;
import quernstone.type.SqlException;
import quernstone.type.Type;
import quernstone.type.Type.Kind;

/** Value conversion and text formatting. Double and decimal to integer truncate toward zero; decimal rescaling rounds half up. */
public final class Casts {
    private static final Pattern STAMP = Pattern.compile("\\s*(-?\\d{1,6})-(\\d{1,2})-(\\d{1,2})(?:[ T](\\d{1,2}):(\\d{2})(?::(\\d{2})(?:\\.(\\d{1,6})\\d*)?)?\\s*(Z|[+-]\\d{2}(?::?\\d{2})?|[A-Za-z]+/[A-Za-z_]+|UTC)?)?\\s*");
    private static final Pattern PART = Pattern.compile("([+-]?\\d+)\\s*([A-Za-z]+)|([+-])?(\\d+):(\\d{2})(?::(\\d{2})(?:\\.(\\d{1,6}))?)?");
    private Casts() { }

    private static SqlException bad(Object v, Type to) { return new SqlException("cannot cast '" + v + "' to " + to); }

    public static Object cast(Object v, Type from, Type to) {
        if (v == null || from.equals(to)) return v;
        return switch (to.kind()) {
            case NULL -> v;
            case VARCHAR -> text(v, from);
            case BOOLEAN -> switch (from.kind()) {
                case INTEGER, BIGINT -> (Long) v != 0;
                case DOUBLE -> (Double) v != 0;
                case DECIMAL -> ((BigDecimal) v).signum() != 0;
                case VARCHAR -> switch (((String) v).trim().toLowerCase(java.util.Locale.ROOT)) {
                    case "true", "t", "1", "yes" -> true;
                    case "false", "f", "0", "no" -> false;
                    default -> throw bad(v, to);
                };
                default -> throw bad(v, to);
            };
            case INTEGER -> {
                long x = toLong(v, from, to);
                if (x != (int) x) throw new SqlException("value " + x + " is out of range for INTEGER");
                yield x;
            }
            case BIGINT -> toLong(v, from, to);
            case DOUBLE -> switch (from.kind()) {
                case INTEGER, BIGINT -> (double) (Long) v;
                case BOOLEAN -> (Boolean) v ? 1.0 : 0.0;
                case DECIMAL -> ((BigDecimal) v).doubleValue();
                case VARCHAR -> {
                    try { yield Double.parseDouble(((String) v).trim()); } catch (NumberFormatException e) { throw bad(v, to); }
                }
                default -> throw bad(v, to);
            };
            case DECIMAL -> switch (from.kind()) {
                case INTEGER, BIGINT -> fit(BigDecimal.valueOf((Long) v), to);
                case BOOLEAN -> fit((Boolean) v ? BigDecimal.ONE : BigDecimal.ZERO, to);
                case DECIMAL -> fit((BigDecimal) v, to);
                case DOUBLE -> {
                    double x = (Double) v;
                    if (Double.isNaN(x) || Double.isInfinite(x)) throw bad(v, to);
                    yield fit(BigDecimal.valueOf(x), to);
                }
                case VARCHAR -> {
                    try {
                        String s = ((String) v).trim();
                        if (s.length() > 400) throw bad("...", to);
                        BigDecimal b = new BigDecimal(s);
                        if (Math.abs((long) b.scale()) > 400) throw bad(v, to);
                        yield fit(b, to);
                    } catch (NumberFormatException e) { throw bad(v, to); }
                }
                default -> throw bad(v, to);
            };
            case DATE -> switch (from.kind()) {
                case TIMESTAMP, TIMESTAMPTZ -> Math.floorDiv((Long) v, Interval.DAY);
                case VARCHAR -> Math.floorDiv(parseStamp((String) v, to, false), Interval.DAY);
                default -> throw bad(v, to);
            };
            case TIMESTAMP, TIMESTAMPTZ -> switch (from.kind()) {
                case DATE -> mul((Long) v, Interval.DAY);
                case TIMESTAMP, TIMESTAMPTZ -> v;
                case VARCHAR -> parseStamp((String) v, to, to.kind() == Kind.TIMESTAMPTZ);
                default -> throw bad(v, to);
            };
            case INTERVAL -> {
                if (from.kind() != Kind.VARCHAR) throw bad(v, to);
                yield parseInterval((String) v);
            }
            case LIST -> {
                if (from.kind() != Kind.LIST) throw bad(v, to);
                var r = new ArrayList<Object>();
                for (Object x : (List<?>) v) r.add(cast(x, from.elem(), to.elem()));
                yield r;
            }
            case STRUCT -> {
                if (from.kind() != Kind.STRUCT || from.fields().size() != to.fields().size()) throw bad(v, to);
                var r = new ArrayList<Object>();
                for (int i = 0; i < to.fields().size(); i++) r.add(cast(((List<?>) v).get(i), from.fields().get(i).type(), to.fields().get(i).type()));
                yield r;
            }
            case MAP -> {
                if (from.kind() != Kind.MAP) throw bad(v, to);
                var r = new LinkedHashMap<Object, Object>();
                for (var e : ((Map<?, ?>) v).entrySet())
                    r.put(cast(e.getKey(), from.fields().get(0).type(), to.fields().get(0).type()), cast(e.getValue(), from.fields().get(1).type(), to.fields().get(1).type()));
                yield r;
            }
        };
    }
    private static long mul(long a, long b) {
        try { return Math.multiplyExact(a, b); } catch (ArithmeticException e) { throw new SqlException("timestamp out of range"); }
    }
    static long doubleToLong(double x) {
        if (!(x >= -0x1p63 && x < 0x1p63)) throw new SqlException("value " + x + " is out of range for BIGINT");
        return (long) x;
    }
    private static long toLong(Object v, Type from, Type to) {
        return switch (from.kind()) {
            case INTEGER, BIGINT -> (Long) v;
            case BOOLEAN -> (Boolean) v ? 1L : 0L;
            case DOUBLE -> doubleToLong((Double) v);
            case DECIMAL -> {
                try { yield ((BigDecimal) v).setScale(0, RoundingMode.DOWN).longValueExact(); } catch (ArithmeticException e) { throw new SqlException("value " + v + " is out of range for " + to); }
            }
            case VARCHAR -> {
                String s = ((String) v).trim();
                try { yield Long.parseLong(s); } catch (NumberFormatException e) { throw bad(v, to); }
            }
            default -> throw bad(v, to);
        };
    }
    /** Rounds to the target scale and checks the target precision. */
    static BigDecimal fit(BigDecimal v, Type t) {
        BigDecimal r = v.scale() == t.s() ? v : v.setScale(t.s(), RoundingMode.HALF_UP);
        if (r.precision() > t.p() && r.signum() != 0) throw new SqlException("decimal overflow: " + v.toPlainString() + " does not fit " + t);
        return r;
    }
    private static long parseStamp(String s, Type to, boolean zoned) {
        Matcher m = STAMP.matcher(s);
        if (!m.matches()) throw bad(s, to);
        try {
            LocalDate d = LocalDate.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)));
            LocalTime t = LocalTime.MIDNIGHT;
            if (m.group(4) != null) {
                String f = m.group(7) == null ? "" : m.group(7);
                t = LocalTime.of(Integer.parseInt(m.group(4)), Integer.parseInt(m.group(5)), m.group(6) == null ? 0 : Integer.parseInt(m.group(6)),
                    f.isEmpty() ? 0 : Integer.parseInt((f + "000000").substring(0, 6)) * 1000);
            }
            LocalDateTime x = LocalDateTime.of(d, t);
            if (zoned && m.group(8) != null) return micros(x.atZone(ZoneId.of(m.group(8))).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime());
            return micros(x);
        } catch (DateTimeException e) { throw bad(s, to); }
    }
    public static Interval parseInterval(String s) {
        Matcher m = PART.matcher(s);
        int pos = 0;
        long months = 0, days = 0, micros = 0;
        boolean any = false;
        while (pos < s.length()) {
            while (pos < s.length() && s.charAt(pos) == ' ') pos++;
            if (pos == s.length()) break;
            if (!m.find(pos) || m.start() != pos) throw bad(s, Type.INTERVAL);
            any = true;
            try {
                if (m.group(1) != null) {
                    long n = Long.parseLong(m.group(1));
                    String u = m.group(2).toLowerCase(java.util.Locale.ROOT);
                    if (u.length() > 1 && u.endsWith("s") && !u.equals("ms") && !u.equals("us")) u = u.substring(0, u.length() - 1);
                    switch (u) {
                        case "year", "y" -> months = Math.addExact(months, Math.multiplyExact(n, 12L));
                        case "quarter" -> months = Math.addExact(months, Math.multiplyExact(n, 3L));
                        case "month", "mon" -> months = Math.addExact(months, n);
                        case "week", "w" -> days = Math.addExact(days, Math.multiplyExact(n, 7L));
                        case "day", "d" -> days = Math.addExact(days, n);
                        case "hour", "h" -> micros = Math.addExact(micros, Math.multiplyExact(n, 3_600_000_000L));
                        case "minute", "min", "m" -> micros = Math.addExact(micros, Math.multiplyExact(n, 60_000_000L));
                        case "second", "sec", "s" -> micros = Math.addExact(micros, Math.multiplyExact(n, 1_000_000L));
                        case "millisecond", "ms" -> micros = Math.addExact(micros, Math.multiplyExact(n, 1000L));
                        case "microsecond", "us" -> micros = Math.addExact(micros, n);
                        default -> throw bad(s, Type.INTERVAL);
                    }
                } else {
                    long t = Math.multiplyExact(Long.parseLong(m.group(4)), 3_600_000_000L) + Long.parseLong(m.group(5)) * 60_000_000 + (m.group(6) == null ? 0 : Long.parseLong(m.group(6)) * 1_000_000);
                    if (m.group(7) != null) t += Long.parseLong((m.group(7) + "000000").substring(0, 6));
                    micros = Math.addExact(micros, "-".equals(m.group(3)) ? -t : t);
                }
            } catch (ArithmeticException | NumberFormatException e) { throw bad(s, Type.INTERVAL); }
            pos = m.end();
        }
        if (!any || months != (int) months || days != (int) days) throw bad(s, Type.INTERVAL);
        return new Interval((int) months, (int) days, micros);
    }
    static long micros(LocalDateTime t) {
        return mul(t.toEpochSecond(ZoneOffset.UTC), 1_000_000) + t.getNano() / 1000;
    }
    static LocalDateTime stamp(long micros) {
        return LocalDateTime.ofEpochSecond(Math.floorDiv(micros, 1_000_000L), (int) Math.floorMod(micros, 1_000_000L) * 1000, ZoneOffset.UTC);
    }
    static LocalDate date(long days) {
        try { return LocalDate.ofEpochDay(days); } catch (DateTimeException e) { throw new SqlException("date out of range"); }
    }
    private static String dateText(LocalDate d) {
        int y = d.getYear();
        return (y < 0 ? "-" : "") + String.format("%04d-%02d-%02d", Math.abs(y), d.getMonthValue(), d.getDayOfMonth());
    }
    public static String text(Object v, Type t) {
        if (v == null) return "NULL";
        return switch (t.kind()) {
            case DECIMAL -> ((BigDecimal) v).toPlainString();
            case DATE -> dateText(date((Long) v));
            case TIMESTAMP, TIMESTAMPTZ -> {
                LocalDateTime x = stamp((Long) v);
                String s = dateText(x.toLocalDate()) + String.format(" %02d:%02d:%02d", x.getHour(), x.getMinute(), x.getSecond());
                if (x.getNano() != 0) s += String.format(".%06d", x.getNano() / 1000);
                yield t.kind() == Kind.TIMESTAMPTZ ? s + "+00" : s;
            }
            case LIST -> {
                var sb = new StringBuilder("[");
                for (Object e : (List<?>) v) sb.append(sb.length() > 1 ? ", " : "").append(text(e, t.elem()));
                yield sb.append("]").toString();
            }
            case STRUCT -> {
                var sb = new StringBuilder("{");
                for (int i = 0; i < t.fields().size(); i++) sb.append(i > 0 ? ", " : "").append(t.fields().get(i).name()).append(": ").append(text(((List<?>) v).get(i), t.fields().get(i).type()));
                yield sb.append("}").toString();
            }
            case MAP -> {
                var sb = new StringBuilder("{");
                for (var e : ((Map<?, ?>) v).entrySet())
                    sb.append(sb.length() > 1 ? ", " : "").append(text(e.getKey(), t.fields().get(0).type())).append("=").append(text(e.getValue(), t.fields().get(1).type()));
                yield sb.append("}").toString();
            }
            default -> v.toString();
        };
    }
}
