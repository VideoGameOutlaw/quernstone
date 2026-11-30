package quernstone.test;

import java.util.List;
import quernstone.db.Database;
import quernstone.db.Session;
import quernstone.exec.Settings;
import quernstone.exec.expr.Casts;

/** Queries with answers worked out by hand, run by all three engines. */
final class QueryTests {
    static final Session S = new Session(Database.inMemory());

    static void q(String sql, String want) {
        T.test("query: " + (sql.length() > 60 ? sql.substring(0, 60) : sql), () -> {
            for (Settings.Mode m : Settings.Mode.values()) {
                S.settings.mode = m;
                var r = S.execute(sql);
                var sb = new StringBuilder();
                for (List<Object> row : r.rows()) {
                    if (!sb.isEmpty()) sb.append(' ');
                    for (int i = 0; i < row.size(); i++) sb.append(i > 0 ? "|" : "").append(row.get(i) == null ? "-" : Casts.text(row.get(i), r.types().get(i)));
                }
                T.eq(want, sb.toString());
            }
        });
    }
    static void bad(String sql, String part) {
        T.test("error: " + sql, () -> {
            for (Settings.Mode m : Settings.Mode.values()) { S.settings.mode = m; T.fails(part, () -> S.execute(sql)); }
        });
    }

    static void all() {
        S.execute("CREATE TABLE q(k INTEGER, ts INTEGER, px DECIMAL(6,2)); INSERT INTO q VALUES (1,10,1.50),(1,20,2.25),(2,15,NULL)");
        S.execute("CREATE TABLE tr(k INTEGER, ts INTEGER); INSERT INTO tr VALUES (1,9),(1,10),(1,25),(2,15),(3,99)");
        q("SELECT t.k, t.ts, q.px FROM tr t ASOF LEFT JOIN q ON t.k = q.k AND t.ts >= q.ts ORDER BY t.k, t.ts", "1|9|- 1|10|1.50 1|25|2.25 2|15|- 3|99|-");
        q("SELECT k, count(*) FROM q GROUP BY ROLLUP(k) ORDER BY k", "-|3 1|2 2|1");
        q("SELECT k, grouping(k) FROM q GROUP BY GROUPING SETS ((k), ()) ORDER BY 1", "-|1 1|0 2|0");
        q("SELECT 1, grouping(k) FROM q WHERE FALSE GROUP BY GROUPING SETS ((k), ())", "1|1");
        q("SELECT 1 FROM q HAVING count(*) > 2", "1");
        q("SELECT k FROM tr WHERE k NOT IN (SELECT px::INTEGER FROM q) ORDER BY k", "");
        q("SELECT k FROM tr WHERE k NOT IN (SELECT k FROM q WHERE ts > 1000) ORDER BY k", "1 1 1 2 3");
        q("SELECT t.k, (SELECT count(*) FROM q WHERE q.k = t.k) FROM (SELECT DISTINCT k FROM tr) t ORDER BY t.k", "1|2 2|1 3|0");
        q("SELECT DATE '2024-01-31' + INTERVAL '1 month'", "2024-02-29 00:00:00");
        q("SELECT TIMESTAMP '2024-03-10 08:30:00' AT TIME ZONE 'America/New_York'", "2024-03-10 12:30:00+00");
        q("SELECT TIMESTAMP '2024-01-10 08:30:00' AT TIME ZONE 'America/New_York'", "2024-01-10 13:30:00+00");
        q("SELECT 1.10 * 1.10, 0.1 + 0.2 = 0.3, 1.00 / 3", "1.2100|true|0.3333333333333");
        q("SELECT 7 / 2, -7 / 2, -7 % 2, 1 / 0", "3|-3|-1|-");
        q("SELECT sum(v) OVER (ORDER BY v GROUPS BETWEEN 1 PRECEDING AND CURRENT ROW EXCLUDE CURRENT ROW) FROM (VALUES (1),(1),(2),(4)) t(v) ORDER BY 1", "1 1 2 2");
        q("SELECT v, sum(v) OVER (ORDER BY v RANGE BETWEEN 2 PRECEDING AND 0 FOLLOWING) FROM (VALUES (1),(2),(4),(9)) t(v) ORDER BY v", "1|1 2|3 4|6 9|9");
        q("WITH RECURSIVE f(n, a, b) AS (SELECT 1, 0, 1 UNION ALL SELECT n + 1, b, a + b FROM f WHERE n < 10) SELECT max(b) FROM f", "55");
        q("SELECT u.x, u.o FROM unnest([10, 20, 30]) WITH ORDINALITY AS u(x, o) ORDER BY u.o DESC", "30|3 20|2 10|1");
        q("SELECT regexp_extract('abc-123', '([a-z]+)-(\\d+)', 2), 'aaab' ~ '^a{3}b$'", "123|true");
        q("SELECT k, px FROM q QUALIFY row_number() OVER (PARTITION BY k ORDER BY ts DESC) = 1 ORDER BY k", "1|2.25 2|-");
        q("SELECT * FROM (SELECT k, ts FROM q) PIVOT (sum(ts) FOR k IN (1, 2))", "30|15");
        q("SELECT NULL AND FALSE, NULL OR TRUE, NULL = NULL, NULL IS NOT DISTINCT FROM NULL", "false|true|-|true");
        q("SELECT quantile_cont(v, 0.5), median(v) FROM (VALUES (1),(2),(3),(10)) t(v)", "2.5|2.5");
        bad("SELECT (SELECT k FROM q)", "more than one row");
        bad("SELECT 9223372036854775807 + 1", "overflow");
        bad("SELECT nope FROM q", "nope");
        S.settings.mode = Settings.Mode.GENERATED;
        T.test("query: approximate aggregates stay within 3% on 200000 values", () -> {
            var r = S.execute("SELECT approx_count_distinct(i % 50000), approx_quantile(i, 0.9) FROM range(0, 200000) g(i)").rows().get(0);
            T.check(Math.abs((Long) r.get(0) - 50000) < 1500, "distinct " + r.get(0));
            T.check(Math.abs(((Number) r.get(1)).doubleValue() - 180000) < 2000, "quantile " + r.get(1));
        });
        T.test("query: a runtime Bloom filter rejects probe rows", () -> {
            S.execute("CREATE TABLE fact AS SELECT i, i % 1000 AS d FROM range(0, 50000) g(i); CREATE TABLE dim AS SELECT i AS d FROM range(0, 10) g(i)");
            var r = S.execute("SELECT count(*) FROM fact JOIN dim ON fact.d = dim.d");
            T.eq(500L, r.rows().get(0).get(0));
            T.check(notes(r.profile()).contains("bloom rejected"), notes(r.profile()));
        });
    }
    private static String notes(quernstone.exec.Profile p) {
        var sb = new StringBuilder(p.note).append(';');
        for (var c : p.children) sb.append(notes(c));
        return sb.toString();
    }
}
