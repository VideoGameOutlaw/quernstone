package quernstone.cli;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import quernstone.db.QueryResult;
import quernstone.type.Type;

/** Query results as a box, CSV or JSON lines. */
final class TextTable {
    private static final int MAX_CELL = 60;
    private TextTable() { }

    static String show(Object v, Type t) {
        if (v == null) return "NULL";
        return switch (t.kind()) {
            case DATE -> LocalDate.ofEpochDay((Long) v).toString();
            case TIMESTAMP, TIMESTAMPTZ -> {
                long us = (Long) v;
                var lt = LocalDateTime.ofEpochSecond(Math.floorDiv(us, 1_000_000L), (int) Math.floorMod(us, 1_000_000L) * 1000, ZoneOffset.UTC);
                String s = lt.format(DateTimeFormatter.ofPattern(us % 1_000_000 == 0 ? "uuuu-MM-dd HH:mm:ss" : "uuuu-MM-dd HH:mm:ss.SSSSSS"));
                yield t.kind() == Type.Kind.TIMESTAMPTZ ? s + "+00" : s;
            }
            case DECIMAL -> ((BigDecimal) v).toPlainString();
            case LIST -> {
                var p = new ArrayList<String>();
                for (Object o : (List<?>) v) p.add(show(o, t.elem()));
                yield "[" + String.join(", ", p) + "]";
            }
            case STRUCT -> {
                var p = new ArrayList<String>();
                for (int i = 0; i < t.fields().size(); i++) p.add(t.fields().get(i).name() + ": " + show(((List<?>) v).get(i), t.fields().get(i).type()));
                yield "{" + String.join(", ", p) + "}";
            }
            case MAP -> {
                var p = new ArrayList<String>();
                for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) p.add(show(e.getKey(), t.fields().get(0).type()) + "=" + show(e.getValue(), t.fields().get(1).type()));
                yield "{" + String.join(", ", p) + "}";
            }
            default -> v.toString();
        };
    }

    static String box(QueryResult r, int maxRows) {
        int cols = r.names().size();
        var cells = new ArrayList<String[]>();
        List<List<Object>> rows = r.rows();
        for (List<Object> row : rows.subList(0, Math.min(maxRows, rows.size()))) {
            String[] c = new String[cols];
            for (int i = 0; i < cols; i++) c[i] = clean(show(row.get(i), r.types().get(i)));
            cells.add(c);
        }
        int[] w = new int[cols];
        for (int i = 0; i < cols; i++) {
            w[i] = width(clean(r.names().get(i)));
            for (String[] c : cells) w[i] = Math.max(w[i], width(c[i]));
        }
        var sb = new StringBuilder();
        rule(sb, w, "╭", "┬", "╮");
        sb.append("│");
        for (int i = 0; i < cols; i++) sb.append(' ').append(pad(clean(r.names().get(i)), w[i], false)).append(" │");
        sb.append('\n');
        rule(sb, w, "├", "┼", "┤");
        for (String[] c : cells) {
            sb.append("│");
            for (int i = 0; i < cols; i++) sb.append(' ').append(pad(c[i], w[i], r.types().get(i).isNumeric())).append(" │");
            sb.append('\n');
        }
        rule(sb, w, "╰", "┴", "╯");
        sb.append(rows.size()).append(rows.size() == 1 ? " row" : " rows");
        if (rows.size() > maxRows) sb.append(" (first ").append(maxRows).append(" shown)");
        return sb.append('\n').toString();
    }
    private static void rule(StringBuilder sb, int[] w, String a, String b, String c) {
        sb.append(a);
        for (int i = 0; i < w.length; i++) sb.append(i == 0 ? "" : b).append("─".repeat(w[i] + 2));
        sb.append(c).append('\n');
    }
    private static int width(String s) { return s.codePointCount(0, s.length()); }
    private static String pad(String s, int w, boolean right) {
        String p = " ".repeat(w - width(s));
        return right ? p + s : s + p;
    }
    /** One line, no control characters (so data cannot drive the terminal), bounded length. */
    private static String clean(String s) {
        s = s.replaceAll("\\p{Cntrl}", "␣");
        return width(s) <= MAX_CELL ? s : s.substring(0, s.offsetByCodePoints(0, MAX_CELL - 1)) + "…";
    }

    static String csv(QueryResult r) {
        var sb = new StringBuilder();
        for (int i = 0; i < r.names().size(); i++) sb.append(i == 0 ? "" : ",").append(quote(r.names().get(i)));
        sb.append('\n');
        for (List<Object> row : r.rows()) {
            for (int i = 0; i < row.size(); i++) sb.append(i == 0 ? "" : ",").append(row.get(i) == null ? "" : quote(show(row.get(i), r.types().get(i))));
            sb.append('\n');
        }
        return sb.toString();
    }
    private static String quote(String s) { return s.isEmpty() || s.matches("(?s).*[\",\n\r].*") ? '"' + s.replace("\"", "\"\"") + '"' : s; }

    static String json(QueryResult r) {
        var sb = new StringBuilder();
        for (List<Object> row : r.rows()) {
            sb.append('{');
            for (int i = 0; i < row.size(); i++) sb.append(i == 0 ? "" : ",").append(text(r.names().get(i))).append(':').append(value(row.get(i), r.types().get(i)));
            sb.append("}\n");
        }
        return sb.toString();
    }
    private static String value(Object v, Type t) {
        if (v == null) return "null";
        return switch (t.kind()) {
            case BOOLEAN, INTEGER, BIGINT, DECIMAL -> show(v, t);
            case DOUBLE -> Double.isFinite((Double) v) ? v.toString() : text(v.toString());
            case LIST -> {
                var p = new ArrayList<String>();
                for (Object o : (List<?>) v) p.add(value(o, t.elem()));
                yield "[" + String.join(",", p) + "]";
            }
            case STRUCT -> {
                var p = new ArrayList<String>();
                for (int i = 0; i < t.fields().size(); i++) p.add(text(t.fields().get(i).name()) + ":" + value(((List<?>) v).get(i), t.fields().get(i).type()));
                yield "{" + String.join(",", p) + "}";
            }
            case MAP -> {
                var p = new ArrayList<String>();
                for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) p.add(text(show(e.getKey(), t.fields().get(0).type())) + ":" + value(e.getValue(), t.fields().get(1).type()));
                yield "{" + String.join(",", p) + "}";
            }
            default -> text(show(v, t));
        };
    }
    private static String text(String s) {
        var sb = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') sb.append('\\').append(c);
            else if (c < 32) sb.append(String.format("\\u%04x", (int) c));
            else sb.append(c);
        }
        return sb.append('"').toString();
    }
}
