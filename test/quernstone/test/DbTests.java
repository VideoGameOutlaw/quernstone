package quernstone.test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import quernstone.db.Database;
import quernstone.db.Session;
import quernstone.type.SqlException;

/** Transactions, time travel and crash recovery. */
final class DbTests {
    static String one(Session s, String sql) { return String.valueOf(s.execute(sql).rows()); }

    static Path temp() throws Exception { return Files.createTempDirectory("quern-db"); }
    static void wipe(Path p) throws Exception {
        if (!Files.exists(p)) return;
        try (var f = Files.walk(p)) { for (Path x : f.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(x); }
    }
    interface WithDir { void run(Path p) throws Exception; }
    static void dir(WithDir w) throws Exception { Path p = temp(); try { w.run(p); } finally { wipe(p); } }

    static void all() {
        T.test("db: append, delete, update, reopen", () -> dir(p -> {
            try (Database db = Database.open(p)) {
                Session s = new Session(db);
                s.execute("create table t (a integer, b varchar, c decimal(6,2)); insert into t values (1,'x',1.5),(2,'y',2.25),(3,null,null)");
                T.eq(1L, s.execute("delete from t where a = 2").updated());
                T.eq(2L, s.execute("update t set b = b || '!', a = a * 10").updated());
                T.eq("[[10, x!, 1.50], [30, null, null]]", one(s, "select * from t order by a"));
            }
            try (Database db = Database.open(p)) {
                Session s = new Session(db);
                T.eq("[[10, x!, 1.50], [30, null, null]]", one(s, "select * from t order by a"));
                T.eq(4L, db.version());
            }
        }));
        T.test("db: time travel reads every version", () -> {
            Session s = new Session(Database.inMemory());
            s.execute("create table t (a integer)");
            for (int i = 1; i <= 5; i++) s.execute("insert into t values (" + i + ")");
            s.execute("delete from t where a <= 3");
            T.eq("[[2, 9]]", one(s, "select count(*), sum(a) from t"));
            T.eq("[[3, 6]]", one(s, "select count(*), sum(a) from t at (version => 4)"));
            T.eq("[[0, null]]", one(s, "select count(*), sum(a) from t at (version => 1)"));
            T.fails("no version", () -> s.execute("select * from t at (version => 99)"));
        });
        T.test("db: snapshot isolation", () -> {
            Database db = Database.inMemory();
            Session a = new Session(db), b = new Session(db);
            a.execute("create table t (a integer); insert into t values (1),(2),(3)");
            a.execute("begin; insert into t values (4)");
            T.eq("[[4]]", one(a, "select count(*) from t"));
            T.eq("[[3]]", one(b, "select count(*) from t"));
            b.execute("insert into t values (9)");
            T.eq("[[4]]", one(a, "select count(*) from t"));
            a.execute("commit");
            T.eq("[[5]]", one(b, "select count(*) from t"));
            a.execute("begin; delete from t where a = 1");
            b.execute("begin; delete from t where a in (1, 2)");
            a.execute("commit");
            T.fails("conflict", () -> b.execute("commit"));
            T.eq("[[2], [3], [4], [9]]", one(b, "select a from t order by a"));
            a.execute("begin; delete from t where a = 2");
            b.execute("begin; delete from t where a = 3");
            a.execute("commit");
            b.execute("commit");
            T.eq("[[4], [9]]", one(b, "select a from t order by a"));
            a.execute("begin; drop table t");
            b.execute("insert into t values (7)");
            T.fails("conflict", () -> a.execute("commit"));
            a.execute("begin; create table u (x integer)");
            b.execute("create table u (x integer)");
            T.fails("conflict", () -> a.execute("commit"));
        });
        T.test("db: rollback and failed statements leave no trace", () -> {
            Session s = new Session(Database.inMemory());
            s.execute("create table t (a integer); insert into t values (1)");
            s.execute("begin; insert into t values (2); delete from t where a = 1; rollback");
            T.eq("[[1]]", one(s, "select * from t"));
            s.execute("begin; insert into t values (3)");
            T.fails("", () -> s.execute("insert into t select cast('x' as integer)"));
            s.execute("commit");
            T.eq("[[1], [3]]", one(s, "select * from t order by a"));
        });
        T.test("db: random transactions match a model", DbTests::model);
        T.test("db: log truncated at every byte is a committed prefix", () -> dir(DbTests::truncation));
        T.test("db: a flipped log byte is reported or harmless, never believed", () -> dir(DbTests::flips));
        T.test("db: orphan files are removed, foreign files kept", () -> dir(p -> {
            try (Database db = Database.open(p)) { new Session(db).execute("create table t (a integer); insert into t values (1)"); }
            Path orphan = p.resolve("data/999.qst"), mine = p.resolve("data/notes.txt");
            Files.writeString(orphan, "torn");
            Files.writeString(mine, "keep");
            try (Database db = Database.open(p)) { T.eq("[[1]]", one(new Session(db), "select * from t")); }
            T.check(!Files.exists(orphan) && Files.exists(mine), "orphan handling");
        }));
        T.test("db: second opener is refused", () -> dir(p -> {
            try (Database db = Database.open(p)) { T.fails("already open", () -> Database.open(p)); }
        }));
        T.test("db: views survive reopening", () -> dir(p -> {
            try (Database db = Database.open(p)) { new Session(db).execute("create table t (a integer); insert into t values (1),(5); create view v as select a * 2 as d from t where a > 2"); }
            try (Database db = Database.open(p)) { T.eq("[[10]]", one(new Session(db), "select d from v")); }
        }));
        T.test("db: statistics see the data", () -> {
            Session s = new Session(Database.inMemory());
            s.execute("create table t (a integer, b integer); insert into t select i, case when i % 4 = 0 then null else i % 10 end from generate_series(1, 20000) g(i)");
            double est = s.execute("explain select * from t where a <= 5000").profile().estRows;
            T.check(est > 4000 && est < 6000, "estimate " + est);
            est = s.execute("explain select b from t group by b").profile().estRows;
            T.check(est >= 5 && est <= 20, "estimate " + est);
        });
    }

    private static void model() {
        Random r = new Random(5);
        for (int round = 0; round < 30; round++) {
            Session s = new Session(Database.inMemory());
            s.execute("create table t (k integer, v integer)");
            Map<Long, Long> model = new HashMap<>(), saved = null;
            long next = 0;
            for (int step = 0; step < 30; step++) {
                int op = r.nextInt(7);
                if (op == 0 && saved == null) { s.execute("begin"); saved = new HashMap<>(model); }
                else if (op == 1 && saved != null) { s.execute("commit"); saved = null; }
                else if (op == 2 && saved != null) { s.execute("rollback"); model = saved; saved = null; }
                else if (op == 3) {
                    int m = 2 + r.nextInt(3);
                    T.eq(model.keySet().stream().filter(k -> k % m == 0).count(), s.execute("delete from t where k % " + m + " = 0").updated());
                    model.keySet().removeIf(k -> k % m == 0);
                } else if (op == 4) {
                    s.execute("update t set v = v + 1 where k % 2 = 1");
                    model.replaceAll((k, v) -> k % 2 == 1 ? v + 1 : v);
                } else {
                    var vals = new ArrayList<String>();
                    for (int i = 0; i < 1 + r.nextInt(5); i++) { long k = ++next, v = r.nextInt(100); model.put(k, v); vals.add("(" + k + "," + v + ")"); }
                    s.execute("insert into t values " + String.join(",", vals));
                }
                var want = new ArrayList<List<Object>>();
                model.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> want.add(List.of(e.getKey(), e.getValue())));
                T.eq(want, s.execute("select k, v from t order by k").rows());
            }
        }
    }

    /** States the log passes through: the row sum after each commit. */
    private static List<String> build(Path p) throws Exception {
        var states = new ArrayList<String>();
        try (Database db = Database.open(p)) {
            Session s = new Session(db);
            states.add("none");
            s.execute("create table t (a integer)");
            states.add(state(s));
            for (int i = 1; i <= 4; i++) { s.execute("insert into t values (" + i + "), (" + i * 10 + ")"); states.add(state(s)); }
            s.execute("delete from t where a < 3");
            states.add(state(s));
            s.execute("begin; insert into t values (77); delete from t where a = 40; commit");
            states.add(state(s));
        }
        return states;
    }
    private static String state(Session s) {
        try { return one(s, "select a from t order by a"); } catch (SqlException e) { return "none"; }
    }
    private static void truncation(Path p) throws Exception {
        List<String> states = build(p);
        byte[] log = Files.readAllBytes(p.resolve("manifest.log"));
        Path kept = p.resolveSibling(p.getFileName() + "-kept");
        Files.createDirectories(kept);
        try {
            copy(p.resolve("data"), kept);
            int last = 0;
            for (int cut = 0; cut <= log.length; cut++) {
                copy(kept, p.resolve("data"));
                Files.write(p.resolve("manifest.log"), java.util.Arrays.copyOf(log, cut));
                try (Database db = Database.open(p)) {
                    int v = (int) db.version();
                    T.check(v >= last, "version went back at byte " + cut);
                    last = v;
                    Session s = new Session(db);
                    T.eq(states.get(v), state(s));
                    if (cut % 37 == 0 && v > 0) {
                        s.execute("insert into t values (500)");
                        T.check(state(s).contains("500"), "writable after recovery");
                    }
                }
            }
            T.eq(states.size() - 1, last);
        } finally { wipe(kept); }
    }
    private static void copy(Path from, Path to) throws Exception {
        try (var f = Files.list(from)) { for (Path x : f.toList()) Files.copy(x, to.resolve(x.getFileName()), java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
    }
    private static void flips(Path p) throws Exception {
        List<String> states = build(p);
        byte[] log = Files.readAllBytes(p.resolve("manifest.log"));
        Random r = new Random(9);
        int caught = 0;
        for (int i = 0; i < 400; i++) {
            byte[] bad = log.clone();
            bad[r.nextInt(bad.length)] ^= (byte) (1 << r.nextInt(8));
            Files.write(p.resolve("manifest.log"), bad);
            try (Database db = Database.open(p)) { T.eq(states.get((int) db.version()), state(new Session(db))); }
            catch (SqlException e) { caught++; }
        }
        T.eq(400, caught);
    }
}
