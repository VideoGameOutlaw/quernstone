package quernstone.io;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import quernstone.type.Type;
import quernstone.vec.Batch;
import quernstone.vec.Vec;

/** Text forms of values shared by the CSV and JSON code. Parsers return null when the text is not of that type. */
final class Text {
    private static final DateTimeFormatter SECONDS = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss");

    private Text() { }
    static Long integer(String s) {
        int n = s.length(), i = n > 0 && (s.charAt(0) == '-' || s.charAt(0) == '+') ? 1 : 0;
        if (n == i || n - i > 19) return null;
        // A leading zero marks a code such as a postcode, not a number.
        if (s.charAt(i) == '0' && n - i > 1) return null;
        for (int k = i; k < n; k++) if (s.charAt(k) < '0' || s.charAt(k) > '9') return null;
        try { return Long.parseLong(s); } catch (NumberFormatException e) { return null; }
    }
    static Double real(String s) {
        int n = s.length(), i = n > 0 && (s.charAt(0) == '-' || s.charAt(0) == '+') ? 1 : 0;
        if (n == i) return null;
        if (s.equalsIgnoreCase("nan")) return Double.NaN;
        if (s.regionMatches(true, i, "inf", 0, n - i) && n - i == 3 || s.regionMatches(true, i, "infinity", 0, n - i) && n - i == 8)
            return s.charAt(0) == '-' ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
        if (s.charAt(i) == '0' && n - i > 1 && Character.isDigit(s.charAt(i + 1))) return null;
        for (int k = i; k < n; k++) {
            char c = s.charAt(k);
            if ((c < '0' || c > '9') && c != '.' && c != 'e' && c != 'E' && c != '-' && c != '+') return null;
        }
        try { return Double.parseDouble(s); } catch (NumberFormatException e) { return null; }
    }
    static Boolean bool(String s) { return s.equalsIgnoreCase("true") ? Boolean.TRUE : s.equalsIgnoreCase("false") ? Boolean.FALSE : null; }
    private static int digits(String s, int at, int n) {
        if (at + n > s.length()) return -1;
        int r = 0;
        for (int i = 0; i < n; i++) {
            char c = s.charAt(at + i);
            if (c < '0' || c > '9') return -1;
            r = r * 10 + c - '0';
        }
        return r;
    }
    static Long date(String s) { return s.length() == 10 ? day(s) : null; }
    private static Long day(String s) {
        int y = digits(s, 0, 4), m = digits(s, 5, 2), d = digits(s, 8, 2);
        if (y < 0 || m < 1 || m > 12 || d < 1 || s.charAt(4) != '-' || s.charAt(7) != '-') return null;
        if (d > java.time.YearMonth.of(y, m).lengthOfMonth()) return null;
        return LocalDate.of(y, m, d).toEpochDay();
    }
    /** yyyy-mm-dd, a space or T, hh:mm, then optional :ss and up to six fraction digits. */
    static Long timestamp(String s) {
        int n = s.length();
        if (n < 16 || s.charAt(10) != ' ' && s.charAt(10) != 'T' || s.charAt(13) != ':') return null;
        Long d = day(s);
        int h = digits(s, 11, 2), m = digits(s, 14, 2), sec = 0;
        long micros = 0;
        if (d == null || h < 0 || h > 23 || m < 0 || m > 59) return null;
        if (n > 16) {
            sec = digits(s, 17, 2);
            if (s.charAt(16) != ':' || sec < 0 || sec > 59) return null;
            if (n > 19) {
                int k = n - 20;
                if (s.charAt(19) != '.' || k < 1 || k > 6) return null;
                micros = digits(s, 20, k);
                if (micros < 0) return null;
                for (; k < 6; k++) micros *= 10;
            }
        }
        return d * 86_400_000_000L + ((h * 60L + m) * 60 + sec) * 1_000_000 + micros;
    }

    static String format(Type t, Object v) {
        return switch (t.kind()) {
            case DATE -> LocalDate.ofEpochDay((Long) v).toString();
            case TIMESTAMP -> stamp((Long) v);
            case TIMESTAMPTZ -> stamp((Long) v) + "+00";
            case DECIMAL -> ((BigDecimal) v).toPlainString();
            case LIST, STRUCT, MAP -> { var sb = new StringBuilder(); json(sb, t, v); yield sb.toString(); }
            default -> v.toString();
        };
    }
    private static String stamp(long micros) {
        long s = Math.floorDiv(micros, 1_000_000L), f = Math.floorMod(micros, 1_000_000L);
        String r = LocalDateTime.ofEpochSecond(s, 0, ZoneOffset.UTC).format(SECONDS);
        return f == 0 ? r : r + String.format(".%06d", f).replaceAll("0+$", "");
    }
    /** Writes a value as JSON. Map keys become strings. */
    static void json(StringBuilder sb, Type t, Object v) {
        if (v == null) { sb.append("null"); return; }
        switch (t.kind()) {
            case BOOLEAN, INTEGER, BIGINT, DECIMAL -> sb.append(format(t, v));
            case DOUBLE -> { double d = (Double) v; if (Double.isFinite(d)) sb.append(d); else quote(sb, v.toString()); }
            case LIST -> {
                sb.append('[');
                String sep = "";
                for (Object x : (List<?>) v) { sb.append(sep); json(sb, t.elem(), x); sep = ","; }
                sb.append(']');
            }
            case STRUCT -> {
                sb.append('{');
                List<?> l = (List<?>) v;
                for (int i = 0; i < l.size(); i++) {
                    if (i > 0) sb.append(',');
                    quote(sb, t.fields().get(i).name());
                    sb.append(':');
                    json(sb, t.fields().get(i).type(), l.get(i));
                }
                sb.append('}');
            }
            case MAP -> {
                sb.append('{');
                String sep = "";
                for (var e : ((Map<?, ?>) v).entrySet()) {
                    sb.append(sep);
                    quote(sb, format(t.fields().get(0).type(), e.getKey()));
                    sb.append(':');
                    json(sb, t.fields().get(1).type(), e.getValue());
                    sep = ",";
                }
                sb.append('}');
            }
            default -> quote(sb, format(t, v));
        }
    }
    static void quote(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> { if (c < 32) sb.append(String.format("\\u%04x", (int) c)); else sb.append(c); }
            }
        }
        sb.append('"');
    }
    static List<Batch> batches(List<Type> types, List<? extends List<?>> columns, int rows) {
        List<Batch> r = new ArrayList<>();
        for (int s = 0; s < rows; s += Vec.SIZE) {
            int e = Math.min(rows, s + Vec.SIZE);
            Vec[] v = new Vec[types.size()];
            for (int c = 0; c < v.length; c++) v[c] = Vec.fromBoxed(types.get(c), columns.get(c).subList(s, e));
            r.add(new Batch(v, e - s));
        }
        return r;
    }
}
