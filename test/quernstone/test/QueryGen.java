package quernstone.test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Random SQL over the tables t0..t3. In shared mode it stays inside what sqlite3 and Quernstone define alike
 * (small integers, lower-case text, no doubles); otherwise it also uses Quernstone's own dialect.
 */
final class QueryGen {
    static final String[] COLS = {"k", "a", "b", "s"};
    final Random r;
    final boolean own;
    private int alias;

    /** A name in scope: alias.col, is it text, and the unique key columns that order a result totally. */
    record Src(String alias, List<String> ints, List<String> texts, List<String> keys) { }

    QueryGen(long seed, boolean own) { r = new Random(seed); this.own = own; }

    /** CREATE and INSERT statements both engines accept. */
    static List<String> schema(long seed) {
        Random r = new Random(seed);
        var out = new ArrayList<String>();
        int[] sizes = {17, 9, 30, 0};
        for (int t = 0; t < 4; t++) {
            out.add("CREATE TABLE t" + t + "(k INTEGER, a INTEGER, b INTEGER, s VARCHAR)");
            var rows = new ArrayList<String>();
            for (int i = 0; i < sizes[t]; i++)
                rows.add("(" + i + "," + num(r, 5) + "," + num(r, 12) + "," + (r.nextInt(5) == 0 ? "NULL" : "'" + text(r) + "'") + ")");
            if (!rows.isEmpty()) out.add("INSERT INTO t" + t + " VALUES " + String.join(",", rows));
        }
        return out;
    }
    private static String num(Random r, int n) { return r.nextInt(5) == 0 ? "NULL" : String.valueOf(r.nextInt(n) - 2); }
    private static String text(Random r) { return String.valueOf((char) ('a' + r.nextInt(3))) + (r.nextBoolean() ? String.valueOf((char) ('a' + r.nextInt(3))) : ""); }
    boolean p(int pct) { return r.nextInt(100) < pct; }
    <X> X any(List<X> l) { return l.get(r.nextInt(l.size())); }
    String any(String... l) { return l[r.nextInt(l.length)]; }
    String fresh() { return "q" + alias++; }

    /** A full query; the result is compared as a bag, or in order when it ends with a total ORDER BY. */
    String query() {
        int c = r.nextInt(100);
        if (c < 8) return setop(2);
        if (c < 14) return with();
        if (c < 18) return recursive();
        if (own && c < 50) return ownQuery();
        return select(null, 3, -1);
    }

    String setop(int depth) {
        int n = 1 + r.nextInt(3);
        String op = any("UNION", "UNION ALL", "INTERSECT", "EXCEPT");
        return simple(depth, n) + " " + op + " " + simple(depth, n);
    }
    private String simple(int depth, int ints) { return select(null, depth - 1, ints); }

    String with() {
        String c = fresh();
        String body = "SELECT a AS a, b AS b, s AS s, k AS k FROM t" + r.nextInt(3) + (p(50) ? " WHERE " + "k < " + r.nextInt(12) : "");
        Src s1 = src(fresh()), s2 = src(fresh());
        List<Src> sc = List.of(s1, s2);
        return "WITH " + c + " AS (" + body + ") SELECT " + intE(sc, 2) + ", " + textE(sc, 1) + " FROM " + c + " AS " + s1.alias + " JOIN " + c + " AS " + s2.alias
            + " ON " + pred(sc, 1, false) + " WHERE " + pred(sc, 2, true);
    }
    String recursive() {
        int n = 2 + r.nextInt(9);
        String step = any("x + 1", "x + 2", "x * 2 + 1");
        String u = any("UNION ALL", "UNION");
        return "WITH RECURSIVE c(x, y) AS (SELECT " + r.nextInt(3) + ", " + r.nextInt(3) + " " + u + " SELECT " + step + ", y + " + r.nextInt(2)
            + " FROM c WHERE x < " + n + ") SELECT c.x, c.y, t1.a, t1.s FROM c " + any("LEFT JOIN", "JOIN") + " t1 ON t1.k = c.x" + (p(40) ? " WHERE t1.b IS NULL OR t1.b > c.y" : "");
    }

    private Src src(String a) { return new Src(a, List.of(a + ".k", a + ".a", a + ".b"), List.of(a + ".s"), List.of(a + ".k")); }

    /** FROM item list text; fills scope. */
    private String from(List<Src> scope, List<Src> outer, int depth) {
        int n = 1 + (p(55) ? 1 + r.nextInt(depth > 2 ? 3 : 2) : 0);
        var sb = new StringBuilder();
        var local = new ArrayList<Src>();
        for (int i = 0; i < n; i++) {
            String a = fresh();
            Src me = src(a);
            String item;
            if (depth > 1 && p(18)) item = derived(a, depth - 1);
            else item = "t" + (p(4) ? 3 : r.nextInt(3)) + " AS " + a;
            if (i == 0) { sb.append(item); local.add(me); continue; }
            String kind = any("JOIN", "LEFT JOIN", "JOIN", "LEFT JOIN", "RIGHT JOIN", "FULL JOIN", "CROSS JOIN");
            var vis = new ArrayList<>(local);
            vis.add(me);
            if (kind.equals("CROSS JOIN")) sb.append(" CROSS JOIN ").append(item);
            else {
                String on = any(local).alias + "." + any("a", "b", "k") + " = " + a + "." + any("a", "b", "k");
                if (p(25)) on = pred(vis, 1, false);
                else if (p(35)) on += " AND " + pred(vis, 1, false);
                sb.append(" ").append(kind).append(" ").append(item).append(" ON ").append(on);
            }
            local.add(me);
        }
        scope.addAll(local);
        return sb.toString();
    }
    private String derived(String a, int depth) {
        String in = fresh();
        Src s = src(in);
        List<Src> sc = List.of(s);
        return switch (r.nextInt(3)) {
            case 0 -> "(SELECT " + in + ".k AS k, " + intE(sc, 1) + " AS a, " + intE(sc, 1) + " AS b, " + textE(sc, 1) + " AS s FROM t" + r.nextInt(3) + " AS " + in
                + " WHERE " + pred(sc, depth, true) + ") AS " + a;
            case 1 -> "(SELECT " + in + ".a AS k, count(*) AS a, " + any("sum", "min", "max") + "(" + in + ".b) AS b, max(" + in + ".s) AS s FROM t" + r.nextInt(3) + " AS " + in
                + " WHERE " + pred(sc, 1, false) + " GROUP BY " + in + ".a) AS " + a;
            default -> "(SELECT " + in + ".k AS k, row_number() OVER (ORDER BY " + in + ".a, " + in + ".k) AS a, " + in + ".b AS b, " + in + ".s AS s FROM t" + r.nextInt(3) + " AS " + in + ") AS " + a;
        };
    }

    /** ints >= 0 fixes the shape to that many integer columns (for set operations). */
    String select(List<Src> outer, int depth, int ints) {
        var scope = new ArrayList<Src>();
        String from = from(scope, outer, depth);
        var all = new ArrayList<Src>(scope);
        if (outer != null) all.addAll(outer);
        String where = p(70) ? " WHERE " + pred(all, 2, depth > 1) : "";
        if (p(35)) return grouped(scope, all, from, where, depth, ints);
        boolean distinct = p(15), window = !distinct && p(25);
        var items = new ArrayList<String>();
        int n = ints >= 0 ? ints : 1 + r.nextInt(4);
        for (int i = 0; i < n; i++) {
            if (window && i == 0) items.add(window(scope));
            else if (ints < 0 && p(25)) items.add(textE(all, 2));
            else if (ints < 0 && p(15)) items.add("CASE WHEN " + pred(all, 1, depth > 1) + " THEN 1 ELSE 0 END");
            else if (depth > 1 && p(12)) items.add(scalarSub(all, depth - 1));
            else items.add(intE(all, 2));
        }
        String q = "SELECT " + (distinct ? "DISTINCT " : "") + String.join(", ", items) + " FROM " + from + where;
        if (ints < 0 && !distinct && p(20)) {
            var keys = new ArrayList<String>();
            if (p(50)) keys.add(intE(scope, 1) + any("", " DESC"));
            if (keys.size() == 1 && keys.get(0).matches("-?\\d+( DESC)?")) keys.clear();
            for (Src s : scope) for (String k : s.keys) keys.add(k + any("", " DESC"));
            boolean uniq = !from.contains("GROUP BY");
            q += " ORDER BY " + String.join(", ", keys);
            if (uniq) q += " LIMIT " + r.nextInt(9) + (p(30) ? " OFFSET " + r.nextInt(5) : "");
        }
        return q;
    }
    private String grouped(List<Src> scope, List<Src> all, String from, String where, int depth, int ints) {
        int nk = r.nextInt(3);
        var keys = new ArrayList<String>();
        for (int i = 0; i < nk; i++) keys.add(any(any(scope).ints));
        var items = new ArrayList<String>();
        int n = ints >= 0 ? ints : 1 + r.nextInt(4);
        for (int i = 0; i < n; i++) {
            if (!keys.isEmpty() && p(45)) items.add(any(keys));
            else if (!keys.isEmpty() && ints < 0 && p(15)) items.add("rank() OVER (ORDER BY " + agg(scope, depth) + (p(50) ? ", " + any(keys) : "") + ")");
            else items.add(agg(scope, depth));
        }
        String g = keys.isEmpty() ? "" : " GROUP BY " + String.join(", ", keys);
        String h = !keys.isEmpty() && p(35) ? " HAVING " + agg(scope, depth) + any(" > ", " < ", " = ") + r.nextInt(4) : "";
        return "SELECT " + String.join(", ", items) + " FROM " + from + where + g + h;
    }
    private String agg(List<Src> scope, int depth) {
        String f = p(20) ? " FILTER (WHERE " + pred(scope, 1, false) + ")" : "";
        return switch (r.nextInt(6)) {
            case 0 -> "count(*)" + f;
            case 1 -> "count(" + (p(40) ? "DISTINCT " : "") + (p(50) ? any(any(scope).ints) : any(any(scope).texts)) + ")" + f;
            case 2 -> "sum(" + (p(20) ? "DISTINCT " : "") + intE(scope, 1) + ")" + f;
            case 3 -> "min(" + intE(scope, 1) + ")" + f;
            case 4 -> "max(" + intE(scope, 1) + ")" + f;
            default -> "coalesce(sum(" + any(any(scope).ints) + ")" + f + ", -7)";
        };
    }
    private String window(List<Src> scope) {
        var total = new ArrayList<String>();
        for (Src s : scope) total.addAll(s.keys);
        boolean uniq = true;
        String part = p(60) ? "PARTITION BY " + any(any(scope).ints) + " " : "";
        String ord1 = any(any(scope).ints) + any("", " DESC");
        String full = "ORDER BY " + ord1 + ", " + String.join(", ", total);
        String arg = any(any(scope).ints);
        switch (r.nextInt(4)) {
            case 0: return any("rank()", "dense_rank()") + " OVER (" + part + "ORDER BY " + ord1 + ")";
            case 1: return any("count(*)", "sum(" + arg + ")", "min(" + arg + ")", "max(" + arg + ")") + " OVER (" + part + "ORDER BY " + ord1 + " " + frame(any("RANGE", "GROUPS")) + ")";
            case 2: return any("sum(" + arg + ")", "min(" + arg + ")", "count(" + arg + ")") + " OVER (" + part + ")";
            default:
                // Derived tables can repeat a key, so frames that depend on the order of peers run over an aggregate that cannot tell.
                return any("sum(" + arg + ")", "max(" + arg + ")", "count(*)") + " OVER (" + part + "ORDER BY " + ord1 + " " + frame("GROUPS") + ")";
        }
    }
    private String frame(String mode) {
        String ex = p(25) ? " EXCLUDE " + any("CURRENT ROW", "GROUP", "TIES", "NO OTHERS") : "";
        // Excluding a single row is ambiguous between peers only for row identity, never for the aggregate of its own frame.
        return mode + " BETWEEN " + any("UNBOUNDED PRECEDING", r.nextInt(3) + " PRECEDING", "CURRENT ROW") + " AND " + any("UNBOUNDED FOLLOWING", r.nextInt(3) + " FOLLOWING", "CURRENT ROW") + ex;
    }

    String intE(List<Src> sc, int d) {
        if (d <= 0 || p(40)) return p(82) ? any(any(sc).ints) : p(10) ? "NULL + 0" : String.valueOf(r.nextInt(7) - 2);
        return switch (r.nextInt(9)) {
            case 0, 1 -> "(" + intE(sc, d - 1) + any(" + ", " - ") + intE(sc, d - 1) + ")";
            case 2 -> "(" + intE(sc, d - 1) + " * " + r.nextInt(4) + ")";
            case 3 -> "(" + intE(sc, d - 1) + any(" / ", " % ") + intE(sc, d - 1) + ")";
            case 4 -> "coalesce(" + intE(sc, d - 1) + ", " + intE(sc, d - 1) + ")";
            case 5 -> "CASE WHEN " + pred(sc, d - 1, false) + " THEN " + intE(sc, d - 1) + (p(70) ? " ELSE " + intE(sc, d - 1) : "") + " END";
            case 6 -> "abs(" + intE(sc, d - 1) + ")";
            case 7 -> "nullif(" + intE(sc, d - 1) + ", " + intE(sc, d - 1) + ")";
            default -> "length(" + textE(sc, d - 1) + ")";
        };
    }
    String textE(List<Src> sc, int d) {
        if (d <= 0 || p(55)) return p(80) ? any(any(sc).texts) : "'" + text(r) + "'";
        return switch (r.nextInt(4)) {
            case 0 -> "(" + textE(sc, d - 1) + " || " + textE(sc, d - 1) + ")";
            case 1 -> "coalesce(" + textE(sc, d - 1) + ", 'z')";
            case 2 -> "substr(" + textE(sc, d - 1) + ", " + (1 + r.nextInt(2)) + ", " + (1 + r.nextInt(2)) + ")";
            default -> "CASE WHEN " + pred(sc, d - 1, false) + " THEN " + textE(sc, d - 1) + " ELSE " + textE(sc, d - 1) + " END";
        };
    }
    String pred(List<Src> sc, int d, boolean sub) {
        if (d > 0 && p(45)) return switch (r.nextInt(3)) {
            case 0 -> "(" + pred(sc, d - 1, sub) + " AND " + pred(sc, d - 1, sub) + ")";
            case 1 -> "(" + pred(sc, d - 1, sub) + " OR " + pred(sc, d - 1, sub) + ")";
            default -> "(NOT " + pred(sc, d - 1, sub) + ")";
        };
        if (sub && p(30)) return subPred(sc, Math.max(1, d));
        return switch (r.nextInt(9)) {
            case 0 -> any(any(sc).ints) + any(" IS NULL", " IS NOT NULL");
            case 1 -> textE(sc, 1) + any(" = ", " <> ", " < ", " >= ") + textE(sc, 1);
            case 2 -> any(any(sc).texts) + any(" LIKE ", " NOT LIKE ") + any("'a%'", "'%b'", "'_'", "'%'", "'a_'");
            case 3 -> intE(sc, 1) + any(" IN (", " NOT IN (") + r.nextInt(3) + ", " + (p(20) ? "NULL" : "4") + ", " + r.nextInt(9) + ")";
            case 4 -> intE(sc, 1) + " BETWEEN " + (r.nextInt(5) - 2) + " AND " + r.nextInt(6);
            case 5 -> "(" + intE(sc, 1) + any(" IS DISTINCT FROM ", " IS NOT DISTINCT FROM ") + intE(sc, 1) + ")";
            default -> intE(sc, 1) + any(" = ", " <> ", " < ", " <= ", " > ", " >= ") + intE(sc, 1);
        };
    }
    /** Inner scope joined to the outer by a random correlated predicate, or not at all. */
    private String body(Src in, List<Src> outer, String item, int d) {
        var all = new ArrayList<Src>(outer);
        all.add(in);
        String w = p(75) ? in.alias + "." + any("a", "b", "k") + any(" = ", " = ", " < ", " <> ") + any(any(outer).ints) : pred(List.of(in), 1, false);
        if (p(40)) w += any(" AND ", " OR ") + pred(all, 1, d > 1 && p(40));
        String from = "t" + r.nextInt(3) + " AS " + in.alias;
        if (p(20)) {
            String b = fresh();
            from += any(" JOIN ", " LEFT JOIN ") + "t" + r.nextInt(3) + " AS " + b + " ON " + b + ".a = " + in.alias + ".b" + (p(30) ? " AND " + b + ".k > " + r.nextInt(4) : "");
        }
        return "SELECT " + item + " FROM " + from + " WHERE " + w;
    }
    private String subPred(List<Src> sc, int d) {
        Src in = src(fresh());
        var all = new ArrayList<Src>(sc);
        all.add(in);
        return switch (r.nextInt(5)) {
            case 0 -> any("EXISTS (", "NOT EXISTS (") + body(in, sc, "1", d) + ")";
            case 1 -> intE(sc, 1) + any(" IN (", " NOT IN (") + body(in, sc, p(80) ? any(in.ints) : intE(all, 1), d) + ")";
            case 2 -> "EXISTS (" + body(in, sc, in.alias + ".a", d) + " GROUP BY " + in.alias + ".a HAVING count(*) > " + r.nextInt(3) + ")";
            case 3 -> intE(sc, 1) + any(" IN (", " NOT IN (") + body(in, sc, "max(" + any(in.ints) + ")", d) + " GROUP BY " + in.alias + ".b)";
            default -> intE(sc, 1) + any(" = ", " < ", " >= ", " <> ") + scalarSub(sc, d);
        };
    }
    private String scalarSub(List<Src> sc, int d) {
        Src in = src(fresh());
        if (p(30)) return "(" + body(in, sc, any(in.ints), d) + " ORDER BY " + any(in.ints) + any("", " DESC") + ", " + in.alias + ".k LIMIT 1" + (p(20) ? " OFFSET 1" : "") + ")";
        return "(" + body(in, sc, any("count(*)", "count(" + any(in.ints) + ")", "sum(" + any(in.ints) + ")", "max(" + any(in.ints) + ")", "coalesce(min(" + any(in.ints) + "), -1)"), d) + ")";
    }

    private String ownQuery() {
        Src x = src(fresh()), y = src(fresh());
        List<Src> sx = List.of(x), both = List.of(x, y);
        String tx = "t" + r.nextInt(3) + " AS " + x.alias, ty = "t" + r.nextInt(3) + " AS " + y.alias;
        return switch (r.nextInt(12)) {
            case 0 -> "SELECT " + x.alias + ".a, " + x.alias + ".s, count(*), sum(" + intE(sx, 1) + "), grouping(" + x.alias + ".a) FROM " + tx + " WHERE " + pred(sx, 1, true) + " GROUP BY "
                + any("ROLLUP(", "CUBE(") + x.alias + ".a, " + x.alias + ".s)";
            case 1 -> "SELECT " + x.alias + ".a, max(" + y.alias + ".b) FROM " + tx + ", " + ty + " WHERE " + x.alias + ".a = " + y.alias + ".a GROUP BY GROUPING SETS ((" + x.alias + ".a), (), (" + x.alias + ".a))";
            case 2 -> "SELECT " + x.alias + ".k, " + y.alias + ".m, " + y.alias + ".c FROM " + tx + any(" JOIN", " LEFT JOIN") + " LATERAL (SELECT max(z.b) AS m, count(*) AS c FROM t1 z WHERE z.a " + any("=", "<") + " "
                + x.alias + ".a) AS " + y.alias + " ON TRUE";
            case 3 -> "SELECT " + x.alias + ".k, " + y.alias + ".k FROM " + tx + " CROSS JOIN LATERAL (SELECT z.k FROM t2 z WHERE z.a = " + x.alias + ".a ORDER BY z.b" + any("", " DESC") + ", z.k LIMIT " + (1 + r.nextInt(3)) + ") AS " + y.alias;
            case 4 -> "SELECT " + x.alias + ".k, " + y.alias + ".k FROM " + tx + " ASOF " + any("JOIN ", "LEFT JOIN ") + "(SELECT * FROM t2 WHERE k IS NOT NULL) AS " + y.alias + " ON " + x.alias + ".a = " + y.alias + ".a AND " + x.alias + ".k "
                + any(">=", ">", "<", "<=") + " " + y.alias + ".k";
            case 5 -> "SELECT " + intE(sx, 1) + ", " + x.alias + ".k FROM " + tx + any(" SEMI JOIN ", " ANTI JOIN ") + ty + " ON " + pred(both, 1, false);
            case 6 -> "SELECT " + x.alias + ".k, row_number() OVER (PARTITION BY " + x.alias + ".a ORDER BY " + x.alias + ".b, " + x.alias + ".k) AS rn FROM " + tx + " WHERE " + pred(sx, 1, true) + " QUALIFY rn <= " + (1 + r.nextInt(3));
            case 7 -> "SELECT " + x.alias + ".k, u.v FROM " + tx + " CROSS JOIN LATERAL unnest([" + x.alias + ".a, " + intE(sx, 1) + ", 3]) AS u(v) WHERE u.v " + any("=", "<", "<>") + " " + x.alias + ".b";
            case 8 -> "SELECT " + x.alias + ".a::DECIMAL(6,2) " + any("+", "*", "-", "/") + " (" + x.alias + ".b::DECIMAL(5,1) + 0.25), sum(" + x.alias + ".b::DECIMAL(8,3)) OVER (PARTITION BY " + x.alias + ".a) FROM " + tx;
            case 9 -> "SELECT " + x.alias + ".k, DATE '2024-01-31' + " + x.alias + ".a * INTERVAL '1 month', date_trunc('month', TIMESTAMP '2024-03-05 10:20:30' + " + x.alias + ".b * INTERVAL '1 day') FROM " + tx;
            case 10 -> "SELECT " + x.alias + ".k, " + any("lag", "lead", "first_value", "last_value") + "(" + x.alias + ".b) OVER w, ntile(3) OVER w, percent_rank() OVER w, nth_value(" + x.alias + ".s, 2) OVER w, sum(" + x.alias + ".b) OVER (w "
                + frame("ROWS") + ") FROM " + tx + " WINDOW w AS (PARTITION BY " + x.alias + ".a ORDER BY " + x.alias + ".k)";
            default -> "SELECT " + x.alias + ".a, list(" + x.alias + ".b ORDER BY " + x.alias + ".k), string_agg(" + x.alias + ".s, ',' ORDER BY " + x.alias + ".k DESC), quantile_disc(" + x.alias + ".b, 0.5), bool_and(" + pred(sx, 1, false) + ") FROM " + tx + " GROUP BY " + x.alias + ".a";
        };
    }
}
