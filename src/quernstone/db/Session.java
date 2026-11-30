package quernstone.db;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import quernstone.exec.Engine;
import quernstone.exec.Profile;
import quernstone.exec.Settings;
import quernstone.exec.expr.Casts;
import quernstone.file.QstFile;
import quernstone.file.QstWriter;
import quernstone.io.CsvReader;
import quernstone.io.CsvWriter;
import quernstone.io.JsonReader;
import quernstone.opt.Optimizer;
import quernstone.parquet.ParquetFile;
import quernstone.parquet.ParquetWriter;
import quernstone.plan.Binder;
import quernstone.plan.Rel;
import quernstone.ref.Reference;
import quernstone.sql.Ast;
import quernstone.sql.Parser;
import quernstone.type.SqlException;
import quernstone.type.Type;
import quernstone.vec.Batch;
import quernstone.vec.Vec;

/** One connection: settings, an optional open transaction, and statement execution. Not thread-safe. */
public final class Session {
    private final Database db;
    public final Settings settings = new Settings();
    private Transaction txn;
    private final Map<String, Ast.Query> parsedViews = new HashMap<>();

    public Session(Database db) { this.db = db; }

    /** Runs every statement of a script and returns the last result. */
    public QueryResult execute(String sql) {
        QueryResult last = QueryResult.message("");
        for (String one : SqlSplitter.split(sql)) {
            List<Ast.Stmt> st = Parser.parse(one);
            for (Ast.Stmt s : st) last = run(s, one.strip());
        }
        return last;
    }

    private Catalog catalog() {
        Database.State st = txn != null ? txn.view() : db.current();
        return new Catalog() {
            @Override public TableData table(String name, Long version) { return (version == null ? st : db.at(version)).byName(name); }
            @Override public TableData tableFunction(String fn, String path) { return file(fn, path); }
            @Override public Map<String, Ast.Query> views() {
                var r = new HashMap<String, Ast.Query>();
                st.views().forEach((k, v) -> r.put(k, parsedViews.computeIfAbsent(v, Session::viewQuery)));
                return r;
            }
        };
    }
    private static Ast.Query viewQuery(String sql) { return ((Ast.CreateView) Parser.parse(sql).get(0)).q(); }

    private static TableData file(String fn, String path) {
        Path p = Path.of(path);
        return switch (fn.toLowerCase(Locale.ROOT)) {
            case "read_csv" -> memory(fn, CsvReader.read(p, CsvReader.Options.DEFAULT));
            case "read_json" -> memory(fn, JsonReader.read(p));
            case "read_parquet" -> {
                ParquetFile f = ParquetFile.open(p);
                yield new StoredTable(0, fn, f.names(), f.types(), List.of(new Segment.Parquet(f)), List.of(new java.util.BitSet()));
            }
            case "read_qst" -> {
                try (QstFile f = QstFile.open(p)) {
                    yield new StoredTable(0, fn, f.names(), f.types(), List.of(new Segment.OnDisk(0, Math.toIntExact(f.rows()), p)), List.of(new java.util.BitSet()));
                }
            }
            default -> throw new SqlException("unknown table function " + fn);
        };
    }
    private static TableData memory(String name, CsvReader.Table t) {
        return new StoredTable(0, name, t.names(), t.types(), List.of(new Segment.Mem(0, Segment.compact(t.batches()))), List.of(new java.util.BitSet()));
    }

    private Binder binder() { Catalog c = catalog(); return new Binder(c, c.views()); }

    private record Output(List<String> names, List<Type> types, List<Batch> batches, Profile profile, long nanos) { }

    private Output query(Ast.Query q) {
        Binder.Bound b = binder().bind(q);
        return plan(b.plan(), b.names());
    }
    private Output plan(Rel plan, List<String> names) {
        List<Type> types = plan.out().stream().map(c -> c.type()).toList();
        if (settings.mode == Settings.Mode.INTERPRETED) {
            long t = System.nanoTime();
            List<Object[]> rows = Reference.run(plan);
            var batches = new ArrayList<Batch>();
            for (int at = 0; at < rows.size(); at += Vec.SIZE) {
                int n = Math.min(Vec.SIZE, rows.size() - at);
                Vec[] v = new Vec[types.size()];
                for (int c = 0; c < v.length; c++) {
                    v[c] = new Vec(types.get(c), n);
                    for (int i = 0; i < n; i++) v[c].set(i, rows.get(at + i)[c]);
                }
                batches.add(new Batch(v, n));
            }
            return new Output(names, types, batches, null, System.nanoTime() - t);
        }
        long t = System.nanoTime();
        var o = Optimizer.optimize(plan, settings);
        Engine.Result r = Engine.execute(o.plan(), settings, o.estimates());
        return new Output(names, types, r.batches(), r.profile(), System.nanoTime() - t);
    }

    private interface Change { long run(Transaction t); }
    private QueryResult change(Change c) {
        if (txn != null) {
            Transaction.Mark m = txn.mark();
            try { return QueryResult.count(c.run(txn)); } catch (RuntimeException e) { txn.rollbackTo(m); throw e; }
        }
        Transaction t = txn = new Transaction(db);
        try {
            long n = c.run(t);
            t.commit();
            return QueryResult.count(n);
        } catch (RuntimeException e) {
            t.rollback();
            throw e;
        } finally {
            txn = null;
        }
    }

    private QueryResult run(Ast.Stmt stmt, String text) {
        return switch (stmt) {
            case Ast.QueryStmt s -> {
                Output o = query(s.q());
                yield new QueryResult(o.names, o.types, o.batches, -1, o.profile, o.nanos, null);
            }
            case Ast.Explain e -> explain(e);
            case Ast.Txn t -> transaction(t.kind());
            case Ast.CreateTable c -> {
                if (c.ifNotExists() && catalog().table(c.name(), null) != null) yield QueryResult.count(0);
                yield change(t -> {
                    if (c.as() == null) {
                        t.createTable(c.name(), c.cols().stream().map(Ast.ColumnDef::name).toList(), c.cols().stream().map(Ast.ColumnDef::type).toList());
                        return 0;
                    }
                    Output o = query(c.as());
                    t.createTable(c.name(), o.names, o.types);
                    StoredTable made = t.require(c.name());
                    return t.append(c.name(), convert(o.batches, o.types, made.types()));
                });
            }
            case Ast.CreateView c -> change(t -> {
                binder().bind(c.q());
                if (!c.orReplace() && t.view().views().containsKey(c.name().toLowerCase(Locale.ROOT))) throw new SqlException("view already exists: " + c.name());
                t.createView(c.name(), text);
                return 0;
            });
            case Ast.Drop d -> change(t -> {
                boolean there = d.view() ? t.view().views().containsKey(d.name().toLowerCase(Locale.ROOT)) : t.view().byName(d.name()) != null;
                if (!there) {
                    if (d.ifExists()) return 0;
                    throw new SqlException("no such " + (d.view() ? "view: " : "table: ") + d.name());
                }
                if (d.view()) t.dropView(d.name()); else t.dropTable(d.name());
                return 0;
            });
            case Ast.Insert i -> change(t -> {
                StoredTable to = t.require(i.table());
                Output o = query(i.q());
                return t.append(i.table(), place(to, i.cols(), o));
            });
            case Ast.Delete d -> change(t -> t.delete(d.table(), rowIds(target(t.require(d.table()), d.alias(), d.where(), null))));
            case Ast.Update u -> change(t -> {
                List<Batch> rows = target(t.require(u.table()), u.alias(), u.where(), u.sets());
                long n = t.delete(u.table(), rowIds(rows));
                t.append(u.table(), rows.stream().map(b -> new Batch(java.util.Arrays.copyOfRange(b.cols, 1, b.cols.length), b.n, b.sel)).toList());
                return n;
            });
            case Ast.Copy c -> copy(c);
            case Ast.Set s -> set(s.name().toLowerCase(Locale.ROOT), s.value());
            case Ast.ShowTables s -> {
                Database.State st = txn != null ? txn.view() : db.current();
                var names = new ArrayList<Object>(st.tables().values().stream().map(StoredTable::name).sorted().toList());
                names.addAll(st.views().keySet().stream().sorted().toList());
                var types = List.of(Type.VARCHAR);
                yield new QueryResult(List.of("name"), types, names.isEmpty() ? List.of() : List.of(new Batch(new Vec[] {Vec.fromBoxed(Type.VARCHAR, names)}, names.size())), -1, null, 0, null);
            }
        };
    }

    private QueryResult explain(Ast.Explain e) {
        if (!(e.stmt() instanceof Ast.QueryStmt q)) throw new SqlException("EXPLAIN works on queries");
        Settings s = settings.copy();
        if (s.mode == Settings.Mode.INTERPRETED) s.mode = Settings.Mode.GENERATED;
        var o = Optimizer.optimize(binder().bind(q.q()).plan(), s);
        if (!e.analyze()) {
            Profile p = new quernstone.exec.op.Planner(o.estimates()).plan(o.plan()).prof;
            return new QueryResult(List.of(), List.of(), List.of(), -1, p, 0, "explain");
        }
        Engine.Result r = Engine.execute(o.plan(), s, o.estimates());
        return new QueryResult(List.of(), List.of(), List.of(), -1, r.profile(), r.nanos(), "analyze");
    }

    private QueryResult transaction(String kind) {
        switch (kind) {
            case "begin" -> {
                if (txn != null) throw new SqlException("a transaction is already open");
                txn = new Transaction(db);
            }
            case "commit" -> {
                if (txn == null) throw new SqlException("no transaction is open");
                Transaction t = txn;
                txn = null;
                t.commit();
            }
            default -> {
                if (txn == null) throw new SqlException("no transaction is open");
                txn.rollback();
                txn = null;
            }
        }
        return QueryResult.count(0);
    }

    /** Row ids, then (for UPDATE) the new values of every column, of the rows a statement affects. */
    private List<Batch> target(StoredTable t, String alias, Ast.Expr where, Map<String, Ast.Expr> sets) {
        Rel r = binder().bindUpdate(t, alias, where, sets);
        return plan(r, List.of()).batches;
    }
    private static long[] rowIds(List<Batch> bs) {
        int n = 0, k = 0;
        for (Batch b : bs) n += b.n;
        long[] r = new long[n];
        for (Batch b : bs) for (int i = 0; i < b.n; i++) r[k++] = b.cols[0].l[b.row(i)];
        return r;
    }

    private static List<Batch> place(StoredTable to, List<String> cols, Output o) {
        int want = cols.isEmpty() ? to.names().size() : cols.size();
        if (o.types.size() != want) throw new SqlException("INSERT has " + o.types.size() + " values for " + want + " columns");
        if (cols.isEmpty()) return convert(o.batches, o.types, to.types());
        int[] from = new int[to.names().size()];
        java.util.Arrays.fill(from, -1);
        for (int i = 0; i < cols.size(); i++) {
            int at = -1;
            for (int c = 0; c < from.length; c++) if (to.names().get(c).equalsIgnoreCase(cols.get(i))) at = c;
            if (at < 0) throw new SqlException("no such column: " + cols.get(i));
            if (from[at] >= 0) throw new SqlException("column named twice: " + cols.get(i));
            from[at] = i;
        }
        var out = new ArrayList<Batch>();
        for (Batch raw : o.batches) {
            Batch b = raw.dense();
            Vec[] v = new Vec[from.length];
            for (int c = 0; c < from.length; c++) {
                if (from[c] >= 0) { v[c] = convert(b.cols[from[c]], to.types().get(c), b.n); continue; }
                v[c] = new Vec(to.types().get(c), b.n);
                for (int i = 0; i < b.n; i++) v[c].setNull(i);
            }
            out.add(new Batch(v, b.n));
        }
        return out;
    }
    private static List<Batch> convert(List<Batch> in, List<Type> from, List<Type> to) {
        if (from.equals(to)) return in;
        var out = new ArrayList<Batch>();
        for (Batch raw : in) {
            Batch b = raw.dense();
            Vec[] v = new Vec[to.size()];
            for (int c = 0; c < v.length; c++) v[c] = convert(b.cols[c], to.get(c), b.n);
            out.add(new Batch(v, b.n));
        }
        return out;
    }
    private static Vec convert(Vec x, Type to, int n) {
        if (x.type.equals(to)) return x;
        Vec r = new Vec(to, n);
        for (int i = 0; i < n; i++) {
            Object o = x.get(i);
            r.set(i, o == null ? null : Casts.cast(o, x.type, to));
        }
        return r;
    }

    private QueryResult copy(Ast.Copy c) {
        Path p = Path.of(c.path());
        String fmt = c.options().getOrDefault("format", suffix(c.path())).toLowerCase(Locale.ROOT);
        if (!c.to()) return change(t -> {
            StoredTable to = t.require(c.table());
            TableData in = switch (fmt) {
                case "csv", "tsv" -> memory("csv", csv(p, c.options()));
                case "json", "ndjson" -> file("read_json", c.path());
                case "parquet" -> file("read_parquet", c.path());
                case "qst" -> file("read_qst", c.path());
                default -> throw new SqlException("unknown COPY format " + fmt);
            };
            if (in.types().size() != to.types().size()) throw new SqlException("file has " + in.types().size() + " columns, table has " + to.types().size());
            int[] all = java.util.stream.IntStream.range(0, in.types().size()).toArray();
            var batches = new ArrayList<Batch>();
            for (int m = 0; m < in.morsels(); m++) batches.addAll(List.of(in.morsel(m, all, List.of())));
            return t.append(c.table(), convert(batches, in.types(), to.types()));
        });
        Ast.Query q = c.q() != null ? c.q() : ((Ast.QueryStmt) Parser.parse("select * from \"" + c.table() + "\"").get(0)).q();
        Output o = query(q);
        switch (fmt) {
            case "csv" -> CsvWriter.write(p, o.names, o.types, o.batches);
            case "parquet" -> ParquetWriter.write(p, o.names, o.types, o.batches, parquet(c.options()));
            case "qst" -> QstWriter.write(p, o.names, o.types, o.batches);
            default -> throw new SqlException("unknown COPY format " + fmt);
        }
        return QueryResult.count(o.batches.stream().mapToLong(b -> b.n).sum());
    }
    private static CsvReader.Table csv(Path p, Map<String, String> o) {
        String d = o.get("delimiter"), h = o.get("header");
        return CsvReader.read(p, new CsvReader.Options(d == null || d.isEmpty() ? null : d.charAt(0), h == null ? null : flag(h), o.getOrDefault("null", ""), false));
    }
    private static ParquetWriter.Options parquet(Map<String, String> o) {
        var d = ParquetWriter.Options.DEFAULT;
        ParquetWriter.Codec codec = switch (o.getOrDefault("codec", "snappy").toLowerCase(Locale.ROOT)) {
            case "none", "uncompressed" -> ParquetWriter.Codec.NONE;
            case "snappy" -> ParquetWriter.Codec.SNAPPY;
            case "lz4", "lz4_raw" -> ParquetWriter.Codec.LZ4_RAW;
            default -> throw new SqlException("Parquet codec must be none, snappy or lz4");
        };
        return new ParquetWriter.Options(codec, d.encoding(), d.pageVersion(), d.groupRows());
    }
    private static String suffix(String path) { return path.substring(path.lastIndexOf('.') + 1); }

    private QueryResult set(String name, String value) {
        try {
            switch (name) {
                case "mode" -> settings.mode = Settings.Mode.valueOf(value.toUpperCase(Locale.ROOT));
                case "threads" -> settings.threads = Math.max(1, Integer.parseInt(value));
                case "memory_limit" -> settings.memoryLimit = size(value);
                case "runtime_bloom" -> settings.runtimeBloom = flag(value);
                case "disabled_rules" -> {
                    settings.disabledRules.clear();
                    for (String r : value.split(",")) if (!r.isBlank()) settings.disabledRules.add(r.strip());
                }
                default -> throw new SqlException("unknown setting " + name);
            }
        } catch (IllegalArgumentException e) {
            throw new SqlException("bad value for " + name + ": " + value, e);
        }
        return QueryResult.count(0);
    }
    private static boolean flag(String v) {
        return switch (v.toLowerCase(Locale.ROOT)) {
            case "true", "on", "1" -> true;
            case "false", "off", "0" -> false;
            default -> throw new IllegalArgumentException(v);
        };
    }
    private static long size(String v) {
        var m = java.util.regex.Pattern.compile("(\\d+)\\s*([kmg]?)b?").matcher(v.strip().toLowerCase(Locale.ROOT));
        if (!m.matches()) throw new IllegalArgumentException(v);
        return Math.multiplyExact(Long.parseLong(m.group(1)), switch (m.group(2)) { case "k" -> 1L << 10; case "m" -> 1L << 20; case "g" -> 1L << 30; default -> 1L; });
    }
}
