package quernstone.db;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import quernstone.file.QstWriter;
import quernstone.type.SqlException;
import quernstone.type.Type;
import quernstone.vec.Batch;

/** Changes not yet committed, layered over the snapshot that was current when the transaction began. */
final class Transaction {
    private final Database db;
    final Database.State base;
    private Database.State view;
    private final List<Op> ops = new ArrayList<>();
    private final Map<Long, Segment> added = new HashMap<>();

    Transaction(Database db) { this.db = db; base = db.current(); view = base; }
    Database.State view() { return view; }

    private void apply(Op op) {
        view = view.apply(view.version(), List.of(op), added);
        ops.add(op);
    }
    StoredTable require(String name) {
        StoredTable t = view.byName(name);
        if (t == null) throw new SqlException("no such table: " + name);
        return t;
    }
    void createTable(String name, List<String> names, List<Type> types) {
        if (view.byName(name) != null || view.views().containsKey(name.toLowerCase())) throw new SqlException("table or view already exists: " + name);
        for (int i = 0; i < types.size(); i++) if (types.get(i).kind() == Type.Kind.NULL) {
            types = new ArrayList<>(types);
            types.set(i, Type.VARCHAR);
        }
        apply(new Op.CreateTable(db.nextId(), name, List.copyOf(names), List.copyOf(types)));
    }
    void dropTable(String name) { apply(new Op.DropTable(require(name).id)); }
    void createView(String name, String sql) {
        if (view.byName(name) != null) throw new SqlException("a table has that name: " + name);
        apply(new Op.CreateView(name.toLowerCase(), sql));
    }
    void dropView(String name) { apply(new Op.DropView(name.toLowerCase())); }

    long append(String name, List<Batch> batches) {
        StoredTable t = require(name);
        List<Batch> rows = Segment.compact(batches);
        long n = rows.stream().mapToLong(b -> b.n).sum();
        if (n == 0) return 0;
        long id = db.nextId();
        Segment s;
        if (db.dir == null) s = new Segment.Mem(id, rows);
        else {
            QstWriter.write(db.segmentPath(id), t.names(), t.types(), rows);
            s = new Segment.OnDisk(id, Math.toIntExact(n), db.segmentPath(id));
        }
        added.put(id, s);
        apply(new Op.AddSegment(t.id, id, (int) n));
        return n;
    }
    /** rowIds are positions in the current view of the table, as read through column -1. */
    long delete(String name, long[] rowIds) {
        StoredTable t = require(name);
        long[] sorted = rowIds.clone();
        java.util.Arrays.sort(sorted);
        var perSegment = new TreeMap<Integer, List<Integer>>();
        int seg = 0;
        long start = 0, last = -1, n = 0;
        for (long r : sorted) {
            if (r == last) continue;
            last = r;
            while (r >= start + t.segments.get(seg).rows) start += t.segments.get(seg++).rows;
            perSegment.computeIfAbsent(seg, k -> new ArrayList<>()).add((int) (r - start));
            n++;
        }
        for (var e : perSegment.entrySet())
            apply(new Op.Delete(t.id, t.segments.get(e.getKey()).id, e.getValue().stream().mapToInt(Integer::intValue).toArray()));
        return n;
    }
    /** Statement-level savepoint: a failed statement leaves the transaction as it was. */
    record Mark(Database.State view, int ops) { }
    Mark mark() { return new Mark(view, ops.size()); }
    void rollbackTo(Mark m) {
        view = m.view();
        for (int i = ops.size() - 1; i >= m.ops(); i--)
            if (ops.remove(i) instanceof Op.AddSegment a) discard(a.segment());
    }
    long commit() {
        if (ops.isEmpty()) return db.version();
        try {
            return db.commit(base, ops, added);
        } catch (SqlException e) {
            rollback();
            throw e;
        }
    }
    void rollback() {
        for (long id : List.copyOf(added.keySet())) discard(id);
        ops.clear();
    }
    private void discard(long id) {
        if (added.remove(id) instanceof Segment.OnDisk d) {
            d.close();
            try { Files.deleteIfExists(db.segmentPath(id)); } catch (IOException e) { /* An orphan is removed at the next open. */ }
        }
    }
}
