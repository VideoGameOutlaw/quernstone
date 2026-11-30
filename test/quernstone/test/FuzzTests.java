package quernstone.test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import quernstone.db.Database;
import quernstone.db.Session;
import quernstone.exec.Settings;
import quernstone.opt.Optimizer;
import quernstone.type.SqlException;

/** Random queries checked against sqlite3, the reference interpreter, and themselves under other settings. */
final class FuzzTests {
    static final int N = Integer.getInteger("fuzz", 4000);
    static final long SEED = Long.getLong("seed", 1);
    static final int PER_SCHEMA = 200;

    static Session session(long schema) {
        Session s = new Session(Database.inMemory());
        for (String q : QueryGen.schema(schema)) s.execute(q);
        return s;
    }
    static String cell(Object o) {
        if (o == null) return "NULL";
        if (o instanceof Boolean b) return b ? "1" : "0";
        if (o instanceof java.math.BigDecimal d) return d.toPlainString();
        return String.valueOf(o);
    }
    static List<String> run(Session s, String q, boolean ordered) {
        var out = new ArrayList<String>();
        for (List<Object> row : s.execute(q).rows()) out.add(String.join("|", row.stream().map(FuzzTests::cell).toList()));
        if (!ordered) out.sort(null);
        return out;
    }
    static boolean ordered(String q) { return q.matches("(?s).* ORDER BY [^()]* LIMIT .*") && !q.substring(q.lastIndexOf(" ORDER BY ")).contains(")"); }

    static void settings(Session s, Random r) {
        s.settings.mode = r.nextBoolean() ? Settings.Mode.GENERATED : Settings.Mode.VECTORISED;
        s.settings.threads = 1 + r.nextInt(3);
        s.settings.memoryLimit = r.nextInt(6) == 0 ? 2000 : 64 << 20;
        s.settings.runtimeBloom = r.nextBoolean();
        s.settings.disabledRules.clear();
        if (r.nextInt(3) == 0) for (String rule : Optimizer.RULES) if (r.nextInt(3) == 0) s.settings.disabledRules.add(rule);
        if (r.nextInt(10) == 0) s.settings.disabledRules.addAll(Optimizer.RULES);
    }
    static String describe(Session s) {
        return s.settings.mode + " threads=" + s.settings.threads + " mem=" + s.settings.memoryLimit + " off=" + s.settings.disabledRules;
    }

    /** Runs many queries in one sqlite3 process; null where sqlite3 reported an error. */
    static List<List<String>> sqlite(Path exe, List<String> schema, List<String> queries) throws IOException, InterruptedException {
        var sb = new StringBuilder(".bail off\n.mode list\n.separator |\n.nullvalue NULL\n");
        for (String q : schema) sb.append(q).append(";\n");
        for (int i = 0; i < queries.size(); i++) sb.append("SELECT '@@").append(i).append("';\n").append(queries.get(i)).append(";\nSELECT '0@end';\n");
        Path in = Files.createTempFile("quern", ".sql"), err = Files.createTempFile("quern", ".err");
        try {
            Files.writeString(in, sb);
            Process p = new ProcessBuilder(exe.toString(), ":memory:").redirectInput(in.toFile()).redirectError(err.toFile()).start();
            String text = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            p.waitFor();
            var bad = new java.util.HashSet<Integer>();
            String[] lines = sb.toString().split("\n");
            for (String e : Files.readAllLines(err)) {
                var m = java.util.regex.Pattern.compile("near line (\\d+)").matcher(e);
                if (m.find()) for (int l = Integer.parseInt(m.group(1)) - 1; l >= 0; l--) if (lines[l].startsWith("SELECT '@@")) { bad.add(Integer.parseInt(lines[l].substring(10, lines[l].length() - 2))); break; }
            }
            var out = new ArrayList<List<String>>();
            List<String> cur = null;
            for (String line : text.split("\n")) {
                if (line.startsWith("@@")) { cur = new ArrayList<>(); out.add(cur); }
                else if (line.equals("0@end")) cur = null;
                else if (cur != null) cur.add(line);
            }
            for (int i : bad) out.set(i, null);
            return out;
        } finally {
            Files.delete(in);
            Files.delete(err);
        }
    }
    static int failures;
    static void report(String what, String q, String cfg, Object want, Object got) {
        failures++;
        if (failures <= Integer.getInteger("show", 6)) System.out.println("MISMATCH " + what + " [" + cfg + "]\n  " + q + "\n  want " + cut(want) + "\n  got  " + cut(got));
    }
    static String cut(Object o) { String s = String.valueOf(o); return s.length() > 400 ? s.substring(0, 400) + "..." : s; }
    static String why(Throwable e) {
        var sb = new StringBuilder(e.toString());
        for (int i = 0; i < Math.min(5, e.getStackTrace().length); i++) sb.append("\n      at ").append(e.getStackTrace()[i]);
        return sb.toString();
    }
    static void finish(int ran) {
        int f = failures;
        failures = 0;
        T.check(f == 0, f + " of " + ran + " queries differ");
    }

    static void sqliteDiff() throws Exception {
        Path exe = Path.of("/usr/bin/sqlite3");
        if (!Files.exists(exe)) { System.out.println("     (sqlite3 not found, skipped)"); return; }
        int ran = 0, refused = 0, nonEmpty = 0, outer = 0;
        for (int b = 0; b * PER_SCHEMA < N; b++) {
            long seed = SEED * 1_000_003 + b;
            var qs = new ArrayList<String>();
            for (int i = 0; i < PER_SCHEMA; i++) qs.add(new QueryGen(seed * 7919 + i, false).query());
            List<List<String>> want = sqlite(exe, QueryGen.schema(seed), qs);
            Session s = session(seed);
            Random r = new Random(seed);
            for (int i = 0; i < qs.size(); i++) {
                String q = qs.get(i);
                if (want.get(i) == null) { refused++; continue; }
                settings(s, r);
                boolean ord = ordered(q);
                var w = new ArrayList<>(want.get(i));
                if (!ord) w.sort(null);
                ran++;
                if (!w.isEmpty()) nonEmpty++;
                try {
                    List<String> got = run(s, q, ord);
                    if (!got.equals(w)) {
                        String cfg = describe(s);
                        s.settings.mode = Settings.Mode.INTERPRETED;
                        boolean two = run(s, q, ord).equals(got);
                        // sqlite3 3.43 keeps values it should null out in some RIGHT and FULL joins; see docs/VERIFICATION.md.
                        if (two && (q.contains("RIGHT JOIN") || q.contains("FULL JOIN"))) { outer++; continue; }
                        report("sqlite, schema " + seed, q, cfg + (two ? " (the reference agrees with the engine)" : ""), w, got);
                    }
                } catch (Throwable e) { report("sqlite", q, describe(s), w, why(e)); }
            }
        }
        System.out.println("     " + ran + " queries compared with sqlite3, " + nonEmpty + " with rows, " + refused + " refused, " + outer + " outer joins where engine and reference agree against sqlite3");
        T.check(outer <= N / 200 + 1, outer + " outer-join differences");
        T.check(refused < N / 50 + 5, "sqlite3 refused " + refused);
        finish(ran);
    }

    static void referenceDiff() throws Exception {
        int ran = 0, errors = 0, n = N / 2;
        for (int b = 0; b * PER_SCHEMA < n; b++) {
            long seed = SEED * 2_000_003 + b;
            Session s = session(seed);
            Random r = new Random(seed);
            for (int i = 0; i < PER_SCHEMA; i++) {
                String q = new QueryGen(seed * 7919 + i, true).query();
                boolean ord = ordered(q);
                s.settings.mode = Settings.Mode.INTERPRETED;
                List<String> want = null;
                String wantErr = null;
                try { want = run(s, q, ord); } catch (SqlException e) { wantErr = e.getMessage(); errors++; } catch (Throwable e) { report("reference", q, "ref", "", why(e)); continue; }
                ran++;
                for (int k = 0; k < 2; k++) {
                    settings(s, r);
                    try {
                        List<String> got = run(s, q, ord);
                        if (want == null) report("reference error", q, describe(s), wantErr, got);
                        else if (!got.equals(want)) report("reference", q, describe(s), want, got);
                    } catch (Throwable e) { if (want != null || !(e instanceof SqlException)) report("reference", q, describe(s), want, why(e)); }
                }
            }
        }
        System.out.println("     " + ran + " queries compared with the reference, " + errors + " rejected by both");
        T.check(errors < n / 20, errors + " errors");
        finish(ran);
    }

    /** Every rule switched off alone, and alone switched on, must not change any result. */
    static void ruleToggles() throws Exception {
        int ran = 0, n = Math.max(60, N / 40);
        for (int b = 0; b * 20 < n; b++) {
            long seed = SEED * 3_000_017 + b;
            Session s = session(seed);
            for (int i = 0; i < 20; i++) {
                String q = new QueryGen(seed * 7919 + i, true).query();
                boolean ord = ordered(q);
                List<String> want;
                s.settings.mode = Settings.Mode.VECTORISED;
                s.settings.threads = 1;
                s.settings.disabledRules.clear();
                s.settings.disabledRules.addAll(Optimizer.RULES);
                try { want = run(s, q, ord); } catch (SqlException e) { continue; }
                for (String rule : Optimizer.RULES) for (boolean only : new boolean[] {true, false}) {
                    s.settings.disabledRules.clear();
                    if (only) { s.settings.disabledRules.addAll(Optimizer.RULES); s.settings.disabledRules.remove(rule); } else s.settings.disabledRules.add(rule);
                    ran++;
                    try {
                        List<String> got = run(s, q, ord);
                        if (!got.equals(want)) report("rule " + rule + (only ? " alone" : " off"), q, "", want, got);
                    } catch (Throwable e) { report("rule " + rule, q, "", want, why(e)); }
                }
            }
        }
        System.out.println("     " + ran + " plans under rule toggles");
        finish(ran);
    }

    /** rows(p) + rows(not p) + rows(p is null) = all rows; and counting where p holds needs no optimiser. */
    static void metamorphic() throws Exception {
        int ran = 0, n = N / 2;
        for (int b = 0; b * PER_SCHEMA < n; b++) {
            long seed = SEED * 5_000_011 + b;
            Session s = session(seed);
            Random r = new Random(seed);
            for (int i = 0; i < PER_SCHEMA; i++) {
                QueryGen g = new QueryGen(seed * 7919 + i, false);
                var x = new QueryGen.Src("x", List.of("x.k", "x.a", "x.b"), List.of("x.s"), List.of("x.k"));
                var y = new QueryGen.Src("y", List.of("y.k", "y.a", "y.b"), List.of("y.s"), List.of("y.k"));
                String from = "t0 x " + g.any("JOIN", "LEFT JOIN", "FULL JOIN") + " t2 y ON " + g.any("x.a = y.a", "x.a = y.b AND x.b < y.k", "x.s = y.s");
                String p = g.pred(List.of(x, y), 2, true);
                settings(s, r);
                try {
                    var all = run(s, "SELECT x.k, y.k, x.s FROM " + from, false);
                    var parts = new ArrayList<String>();
                    for (String w : List.of("(" + p + ")", "NOT (" + p + ")", "(" + p + ") IS NULL")) parts.addAll(run(s, "SELECT x.k, y.k, x.s FROM " + from + " WHERE " + w, false));
                    parts.sort(null);
                    if (!parts.equals(all)) report("TLP", p + " FROM " + from, describe(s), all, parts);
                    long fast = run(s, "SELECT x.k FROM " + from + " WHERE " + p, false).size();
                    s.settings.disabledRules.addAll(Optimizer.RULES);
                    String slow = run(s, "SELECT coalesce(sum(CASE WHEN " + p + " THEN 1 ELSE 0 END), 0) FROM " + from, false).get(0);
                    if (!slow.equals(String.valueOf(fast))) report("NoREC", p + " FROM " + from, describe(s), slow, fast);
                    ran++;
                } catch (Throwable e) { report("metamorphic", p + " FROM " + from, describe(s), "", why(e)); }
            }
        }
        System.out.println("     " + ran + " predicates partitioned (TLP) and recounted (NoREC)");
        finish(ran);
    }

    /** The same queries over enough rows to spill, under a tight and a roomy limit. */
    static void spill() throws Exception {
        Session s = new Session(Database.inMemory());
        s.execute("CREATE TABLE big AS SELECT i AS k, (i * 7919) % 5003 AS a, CASE WHEN i % 11 = 0 THEN NULL ELSE (i * 31) % 997 END AS b, 'v' || ((i * 13) % 4001) AS s FROM range(0, 120000) AS g(i)");
        List<String> qs = List.of(
            "SELECT a, count(*), sum(b), min(s), max(k) FROM big GROUP BY a",
            "SELECT k % 60000, s, count(DISTINCT b), list(k ORDER BY k DESC) FROM big GROUP BY k % 60000, s",
            "SELECT x.k, y.k, y.s FROM big x JOIN big y ON x.k = y.k + 1 AND x.b = y.b",
            "SELECT x.k, y.b FROM big x LEFT JOIN big y ON x.k * 2 = y.k WHERE x.k < 90000",
            "SELECT x.k, y.k FROM (SELECT * FROM big WHERE k % 3 = 0) x FULL JOIN (SELECT * FROM big WHERE k % 2 = 0) y ON x.k = y.k",
            "SELECT k, a FROM big WHERE a NOT IN (SELECT a + 2500 FROM big) AND EXISTS (SELECT 1 FROM big y WHERE y.k = big.k + 5)",
            "SELECT s, k FROM big ORDER BY s DESC, k LIMIT 100000",
            "SELECT DISTINCT b, s FROM big",
            "SELECT x.s, count(*) FROM big x JOIN big y ON x.a = y.a GROUP BY x.s");
        long spilled = 0;
        for (String q : qs) {
            boolean ord = ordered(q);
            s.settings.threads = 3;
            s.settings.memoryLimit = 1L << 30;
            List<String> want = run(s, q, ord);
            s.settings.memoryLimit = 1 << 20;
            var res = s.execute(q);
            spilled += spilledBytes(res.profile());
            if (!run(s, q, ord).equals(want)) report("spill", q, describe(s), want.size(), "different rows");
        }
        System.out.println("     " + spilled / 1024 + " KiB spilled");
        T.check(spilled > 1 << 20, "nothing spilled");
        finish(qs.size());
    }
    static long spilledBytes(quernstone.exec.Profile p) {
        long n = p.spilledBytes.sum();
        for (var c : p.children) n += spilledBytes(c);
        return n;
    }

    static void all() {
        T.test("fuzz: agreement with sqlite3", FuzzTests::sqliteDiff);
        T.test("fuzz: agreement with the reference interpreter", FuzzTests::referenceDiff);
        T.test("fuzz: every optimiser rule on and off", FuzzTests::ruleToggles);
        T.test("fuzz: ternary partitioning and non-optimising recount", FuzzTests::metamorphic);
        T.test("fuzz: spilling agrees with memory", FuzzTests::spill);
    }
}
