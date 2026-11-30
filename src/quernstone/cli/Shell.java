package quernstone.cli;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import quernstone.db.Database;
import quernstone.db.QueryResult;
import quernstone.db.Session;
import quernstone.db.SqlSplitter;
import quernstone.type.SqlException;
import quernstone.ui.PlanPage;
import quernstone.ui.PlanText;

/** The command line: an interactive shell, or -c for one script. */
public final class Shell {
    private final Session session;
    private final PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
    private final boolean colour = PlanText.wantColour();
    private String mode = "box", lastSql = "";
    private QueryResult lastAnalysed;
    private boolean timer, failed, done;

    private Shell(Database db) { session = new Session(db); }

    private static final String USAGE = """
        usage: quernstone [DIRECTORY] [-c SQL] [--bench SCALE...] [--generate SCALE DIR]
          DIRECTORY   database directory; without one the database lives in memory
          -c SQL      run a script and exit
          --bench     generate the grain-trade schema and time it against sqlite3
          --generate  write the grain-trade schema as CSV files""";

    public static void main(String[] args) throws Exception {
        String dir = null, sql = null;
        for (int i = 0; i < args.length; i++) switch (args[i]) {
            case "-c" -> sql = i + 1 < args.length ? args[++i] : fail("-c needs SQL");
            case "--bench" -> { Bench.main(java.util.Arrays.copyOfRange(args, i + 1, args.length)); return; }
            case "--generate" -> {
                if (i + 2 >= args.length) fail("--generate needs a scale and a directory");
                new StarGen(Double.parseDouble(args[i + 1])).writeCsv(Path.of(args[i + 2]));
                return;
            }
            case "-h", "--help" -> { System.out.println(USAGE); return; }
            default -> dir = args[i].startsWith("-") ? fail("unknown option " + args[i]) : args[i];
        }
        boolean ok;
        try (Database db = dir == null ? Database.inMemory() : Database.open(Path.of(dir))) {
            Shell s = new Shell(db);
            if (sql != null) s.script(sql); else s.loop();
            ok = sql == null || !s.failed;
        } catch (SqlException e) {
            System.err.println("error: " + e.getMessage());
            ok = false;
        }
        System.exit(ok ? 0 : 1);
    }
    private static String fail(String m) {
        System.err.println(m + "\n" + USAGE);
        System.exit(2);
        return null;
    }

    private void loop() throws IOException {
        boolean tty = System.console() != null;
        if (tty) out.println("Quernstone. Statements end with a semicolon; .help lists commands.");
        var in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        var buf = new StringBuilder();
        while (!done) {
            if (tty) { out.print(buf.isEmpty() ? "quern> " : "    -> "); out.flush(); }
            String line = in.readLine();
            if (line == null) break;
            if (buf.isEmpty() && line.startsWith(".")) { dot(line.strip()); continue; }
            buf.append(line).append('\n');
            if (SqlSplitter.complete(buf.toString())) { script(buf.toString()); buf.setLength(0); }
            else if (buf.toString().isBlank()) buf.setLength(0);
        }
        if (!buf.toString().isBlank()) script(buf.toString());
    }

    private void script(String sql) {
        for (String piece : SqlSplitter.split(sql)) {
            String one = piece;
            while (one.strip().startsWith(".")) {
                String[] lines = one.strip().split("\n", 2);
                dot(lines[0].strip());
                one = lines.length > 1 ? lines[1] : "";
            }
            if (one.isBlank()) continue;
            long t = System.nanoTime();
            try {
                print(session.execute(one), one);
            } catch (SqlException e) {
                failed = true;
                out.println("error: " + e.getMessage());
            } catch (java.io.UncheckedIOException e) {
                failed = true;
                out.println("error: " + e.getCause().getMessage());
            }
            if (timer) out.printf(Locale.ROOT, "time: %.3f s%n", (System.nanoTime() - t) / 1e9);
        }
    }

    private void print(QueryResult r, String sql) {
        if ("explain".equals(r.text()) || "analyze".equals(r.text())) {
            boolean analysed = r.text().equals("analyze");
            out.print(PlanText.render(r.profile(), analysed, colour));
            if (analysed) {
                out.println("elapsed " + quernstone.ui.PlanFacts.time(r.nanos()));
                lastAnalysed = r;
                lastSql = sql;
            }
        } else if (r.updated() >= 0) {
            if (r.updated() > 0) out.println(r.updated() + (r.updated() == 1 ? " row" : " rows"));
        } else out.print(switch (mode) {
            case "csv" -> TextTable.csv(r);
            case "json" -> TextTable.json(r);
            default -> TextTable.box(r, 200);
        });
    }

    private void dot(String line) {
        String[] p = line.split("\\s+", 2);
        String arg = p.length > 1 ? p[1].strip() : "";
        try {
            switch (p[0]) {
                case ".quit", ".exit" -> done = true;
                case ".tables" -> script("show tables");
                case ".timer" -> timer = !arg.equals("off");
                case ".mode" -> {
                    if (!arg.matches("box|csv|json")) throw new SqlException("mode is box, csv or json");
                    mode = arg;
                }
                case ".read" -> script(Files.readString(Path.of(arg)));
                case ".explain-html", ".explain-svg" -> {
                    if (lastAnalysed == null) throw new SqlException("run EXPLAIN ANALYZE first");
                    String page = p[0].equals(".explain-html") ? PlanPage.html(lastAnalysed.profile(), lastSql, lastAnalysed.nanos(), session.settings.threads)
                        : PlanPage.svg(lastAnalysed.profile(), lastSql, lastAnalysed.nanos(), session.settings.threads);
                    Files.writeString(Path.of(arg), page);
                    out.println("wrote " + arg);
                }
                case ".help" -> out.println("""
                    .tables               list tables and views
                    .mode box|csv|json    how results are printed
                    .timer on|off         print elapsed time
                    .read FILE            run a script
                    .explain-html FILE    write the last EXPLAIN ANALYZE as a page
                    .explain-svg FILE     write it as an image
                    .quit                 leave""");
                default -> throw new SqlException("unknown command " + p[0] + "; try .help");
            }
        } catch (SqlException e) {
            failed = true;
            out.println("error: " + e.getMessage());
        } catch (IOException e) {
            failed = true;
            out.println("error: cannot use " + arg + ": " + e.getMessage());
        }
    }
}
