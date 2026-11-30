package quernstone.db;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import quernstone.type.SqlException;

/** All versions of all tables. Readers take an immutable State; writers append one manifest record per commit. */
public final class Database implements AutoCloseable {
    /** One committed version, or a transaction's private view. */
    record State(long version, Map<Long, StoredTable> tables, Map<String, String> views) {
        StoredTable byName(String name) {
            for (StoredTable t : tables.values()) if (t.name().equalsIgnoreCase(name)) return t;
            return null;
        }
        State apply(long newVersion, List<Op> ops, Map<Long, Segment> segments) {
            var t = new HashMap<>(tables);
            var v = new HashMap<>(views);
            for (Op op : ops) switch (op) {
                case Op.CreateTable c -> t.put(c.table(), new StoredTable(c.table(), c.name(), c.names(), c.types(), List.of(), List.of()));
                case Op.DropTable d -> t.remove(d.table());
                case Op.AddSegment a -> t.put(a.table(), known(t, a.table()).withSegment(segments.get(a.segment())));
                case Op.Delete d -> t.put(d.table(), known(t, d.table()).withDeletes(d.segment(), d.positions()));
                case Op.CreateView c -> v.put(c.name(), c.sql());
                case Op.DropView d -> v.remove(d.name());
            }
            return new State(newVersion, Map.copyOf(t), Map.copyOf(v));
        }
        private static StoredTable known(Map<Long, StoredTable> t, long id) {
            StoredTable x = t.get(id);
            if (x == null) throw new SqlException("manifest refers to an unknown table");
            return x;
        }
    }

    final Path dir;
    private final ManifestLog log;
    private final List<State> versions = new ArrayList<>();
    private final Map<Long, Segment> segments = new HashMap<>();
    private final AtomicLong ids = new AtomicLong();

    private Database(Path dir, ManifestLog log) { this.dir = dir; this.log = log; versions.add(new State(0, Map.of(), Map.of())); }

    public static Database inMemory() { return new Database(null, null); }

    public static Database open(Path dir) {
        try {
            Files.createDirectories(dir.resolve("data"));
            Database db = new Database(dir, new ManifestLog(dir.resolve("manifest.log")));
            try { db.replay(); } catch (RuntimeException | IOException e) { db.log.close(); throw e; }
            return db;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void replay() throws IOException {
        long max = 0;
        var live = new HashSet<String>();
        for (byte[] r : log.records) {
            Op.Decoded d = Op.decode(r);
            if (d.version() != versions.size()) throw new SqlException("manifest versions are out of order");
            for (Op op : d.ops()) switch (op) {
                case Op.AddSegment a -> {
                    max = Math.max(max, a.segment());
                    Path p = segmentPath(a.segment());
                    if (!Files.exists(p)) throw new SqlException("segment file " + p.getFileName() + " is missing");
                    segments.put(a.segment(), new Segment.OnDisk(a.segment(), a.rows(), p));
                    live.add(p.getFileName().toString());
                }
                case Op.CreateTable c -> max = Math.max(max, c.table());
                default -> { }
            }
            versions.add(versions.get(versions.size() - 1).apply(d.version(), d.ops(), segments));
        }
        log.records.clear();
        ids.set(max);
        try (var files = Files.list(dir.resolve("data"))) {
            for (Path p : files.toList()) {
                String n = p.getFileName().toString();
                // Only names this engine writes: segment files and their temporaries left by a crash.
                if (n.matches("\\.?\\d+\\.qst.*") && !live.contains(n)) Files.delete(p);
            }
        }
    }

    Path segmentPath(long id) { return dir.resolve("data").resolve(id + ".qst"); }
    long nextId() { return ids.incrementAndGet(); }
    synchronized State current() { return versions.get(versions.size() - 1); }
    public synchronized long version() { return versions.size() - 1; }
    synchronized State at(long version) {
        if (version < 0 || version >= versions.size()) throw new SqlException("there is no version " + version + "; the latest is " + (versions.size() - 1));
        return versions.get((int) version);
    }

    /** First committer wins: fails when a concurrent commit deleted one of the same rows or changed the same table's existence. */
    synchronized long commit(State base, List<Op> ops, Map<Long, Segment> added) {
        State now = current();
        var createdTables = new HashSet<Long>();
        for (Op op : ops) switch (op) {
            case Op.CreateTable c -> {
                createdTables.add(c.table());
                StoredTable other = now.byName(c.name());
                boolean droppedByUs = other != null && ops.stream().anyMatch(o -> o instanceof Op.DropTable d && d.table() == other.id);
                if (other != null && !droppedByUs) throw new SqlException("conflict: table " + c.name() + " was created by another transaction");
            }
            case Op.DropTable d -> {
                if (createdTables.contains(d.table())) break;
                StoredTable was = base.tables().get(d.table()), is = now.tables().get(d.table());
                if (is == null || is != was) throw new SqlException("conflict: table " + was.name() + " was changed by another transaction");
            }
            case Op.AddSegment a -> requireTable(now, createdTables, a.table());
            case Op.Delete d -> {
                requireTable(now, createdTables, d.table());
                if (added.containsKey(d.segment())) break;
                StoredTable t = now.tables().get(d.table());
                for (int i = 0; i < t.segments.size(); i++) if (t.segments.get(i).id == d.segment()) {
                    BitSet dead = t.deleted.get(i);
                    for (int p : d.positions()) if (dead.get(p)) throw new SqlException("conflict: a row of " + t.name() + " was already deleted by another transaction");
                }
            }
            case Op.CreateView v -> viewUnchanged(base, now, v.name());
            case Op.DropView v -> viewUnchanged(base, now, v.name());
        }
        long v = now.version() + 1;
        var all = new HashMap<>(segments);
        all.putAll(added);
        State next = now.apply(v, ops, all);
        if (log != null) {
            try { log.append(Op.encode(v, ops)); } catch (IOException e) { throw new UncheckedIOException(e); }
        }
        segments.putAll(added);
        versions.add(next);
        return v;
    }
    private static void viewUnchanged(State base, State now, String name) {
        if (!java.util.Objects.equals(base.views().get(name), now.views().get(name))) throw new SqlException("conflict: view " + name + " was changed by another transaction");
    }
    private static void requireTable(State now, HashSet<Long> created, long id) {
        if (!created.contains(id) && !now.tables().containsKey(id)) throw new SqlException("conflict: the table was dropped by another transaction");
    }

    @Override public synchronized void close() {
        for (Segment s : segments.values()) if (s instanceof Segment.OnDisk d) d.close();
        try { if (log != null) log.close(); } catch (IOException e) { throw new UncheckedIOException(e); }
    }
}
