package quernstone.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import quernstone.db.Database;
import quernstone.db.QueryResult;
import quernstone.db.Session;

/**
 * Times the grain-trade queries here and in sqlite3 and checks that both give the same rows. Both hold the data warm: SQLite in an
 * in-memory database with INTEGER PRIMARY KEY dimensions and ANALYZE, Quernstone in memory. Each figure is the best of three runs
 * after two warm-up runs. SQLite's is its own "Run Time: real"; Quernstone's covers parsing to the last result batch.
 */
public final class Bench {
    private Bench() { }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = new String[] {"0.1", "1"};
        boolean agree = true;
        for (String a : args) agree &= run(Double.parseDouble(a));
        if (!agree) System.exit(1);
    }

    private static boolean run(double scale) throws Exception {
        StarGen gen = new StarGen(scale);
        List<StarGen.Table> tables = gen.tables();
        Path dir = Files.createTempDirectory("quernstone-bench");
        boolean agree = true;
        try (Database db = Database.inMemory()) {
            Session s = new Session(db);
            for (StarGen.Table t : tables) { s.execute(t.ddl(false)); load(s, t); }
            gen.writeCsv(dir);
            int fastest = Math.min(4, Runtime.getRuntime().availableProcessors());
            System.out.printf(Locale.ROOT, "%n### Scale %s: %,d deliveries%n%n", scale, tables.get(tables.size() - 1).rows());
            System.out.printf("| query | sqlite3 ms | Quernstone 1 thread ms | Quernstone %d threads ms | same rows |%n|---|---:|---:|---:|---|%n", fastest);
            List<Object[]> lite = sqlite(dir, tables);
            int i = 0;
            for (var q : StarGen.QUERIES.entrySet()) {
                double one = time(s, q.getValue(), 1), many = time(s, q.getValue(), fastest);
                QueryResult r = s.execute(q.getValue());
                boolean same = same(r, (String) lite.get(i)[1]);
                agree &= same;
                System.out.printf(Locale.ROOT, "| %s | %.1f | %.1f | %.1f | %s |%n", q.getKey(), (Double) lite.get(i)[0] * 1000, one, many, same ? "yes" : "NO");
                i++;
            }
        } finally {
            try (var f = Files.list(dir)) { for (Path p : f.toList()) Files.delete(p); }
            Files.delete(dir);
        }
        return agree;
    }

    /** A typed bulk load: the rows go through a QST file rather than through literals. */
    private static void load(Session s, StarGen.Table t) throws IOException {
        Path p = Files.createTempFile("quernstone", ".qst");
        try {
            quernstone.file.QstWriter.write(p, t.names(), t.types(), t.batches());
            s.execute("COPY " + t.name() + " FROM '" + p + "' (FORMAT qst)");
        } finally {
            Files.deleteIfExists(p);
        }
    }

    private static double time(Session s, String sql, int threads) {
        s.settings.threads = threads;
        double best = Double.MAX_VALUE;
        for (int k = 0; k < 5; k++) {
            long t = System.nanoTime();
            s.execute(sql);
            if (k >= 2) best = Math.min(best, (System.nanoTime() - t) / 1e6);
        }
        return best;
    }

    /** Per query: best real seconds and the CSV output. */
    private static List<Object[]> sqlite(Path dir, List<StarGen.Table> tables) throws Exception {
        var sb = new StringBuilder();
        for (StarGen.Table t : tables) {
            sb.append(t.ddl(!t.name().equals("delivery")).replace("DOUBLE", "REAL").replace("VARCHAR", "TEXT")).append(";\n");
            sb.append(".mode csv\n.import --skip 1 '").append(dir.resolve(t.name() + ".csv")).append("' ").append(t.name()).append('\n');
        }
        sb.append("UPDATE delivery SET kilos = NULL WHERE kilos = '';\nANALYZE;\n.nullvalue NULL\n");
        int i = 0;
        for (String q : StarGen.QUERIES.values()) {
            sb.append(".output '").append(dir.resolve("q" + i + ".out")).append("'\n").append(q).append(";\n.output '").append(dir.resolve("null.out")).append("'\n").append(q).append(";\n.timer on\n.output\n.print Q").append(i).append("\n");
            for (int k = 0; k < 3; k++) sb.append(".once '").append(dir.resolve("null.out")).append("'\n").append(q).append(";\n");
            sb.append(".timer off\n");
            i++;
        }
        Path script = dir.resolve("bench.sql");
        Files.writeString(script, sb);
        Process p = new ProcessBuilder("sqlite3", "-batch", ":memory:").redirectInput(script.toFile()).redirectErrorStream(true).start();
        String text = new String(p.getInputStream().readAllBytes());
        if (p.waitFor() != 0) throw new IOException("sqlite3 failed: " + text);
        var out = new ArrayList<Object[]>();
        for (int q = 0; q < i; q++) {
            String part = text.substring(text.indexOf("Q" + q + "\n"), q + 1 < i ? text.indexOf("Q" + (q + 1) + "\n") : text.length());
            double best = Double.MAX_VALUE;
            var m = java.util.regex.Pattern.compile("real ([0-9.]+)").matcher(part);
            while (m.find()) best = Math.min(best, Double.parseDouble(m.group(1)));
            if (best == Double.MAX_VALUE) throw new IOException("no timing from sqlite3: " + text);
            out.add(new Object[] {best, Files.readString(dir.resolve("q" + q + ".out"))});
        }
        return out;
    }

    /** Rows in order; numbers may differ by one part in 10^9 because floating-point sums depend on their order. */
    private static boolean same(QueryResult r, String csv) {
        String[] want = csv.isBlank() ? new String[0] : csv.strip().split("\r?\n");
        List<List<Object>> got = r.rows();
        if (want.length != got.size()) return false;
        for (int i = 0; i < want.length; i++) {
            String[] w = want[i].split(",", -1);
            if (w.length != got.get(i).size()) return false;
            for (int c = 0; c < w.length; c++) {
                String cell = w[c].startsWith("\"") ? w[c].substring(1, w[c].length() - 1) : w[c];
                Object g = got.get(i).get(c);
                if (g == null ? !cell.equals("NULL") : g instanceof Number n ? !close(n.doubleValue(), cell) : !g.toString().equals(cell)) return false;
            }
        }
        return true;
    }
    private static boolean close(double a, String s) {
        try {
            double b = Double.parseDouble(s);
            return Math.abs(a - b) <= 1e-9 * Math.max(1, Math.max(Math.abs(a), Math.abs(b)));
        } catch (NumberFormatException e) {
            return false;
        }
    }
}
