package quernstone.exec.op;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.PriorityQueue;
import quernstone.exec.expr.Evaluator;
import quernstone.plan.Expr;
import quernstone.plan.Expr.SortKey;
import quernstone.type.Type;
import quernstone.vec.Batch;
import quernstone.vec.Vec;

/** Sort with spilled runs and a k-way merge; with a limit it keeps only the best rows. Emits in order from one worker. */
final class SortOp extends Op {
    private static final int MERGE_WIDTH = 64;
    private final Op in;
    private final SortKey[] keys;
    private final List<Expr> keyExprs;
    private final int payload, limit, offset;
    private final Type[] types;

    /** limit < 0 sorts everything. */
    SortOp(List<SortKey> keys, Op in, int limit, int offset) {
        super(in.out, limit < 0 ? "Sort" : "TopN", describe(keys) + (limit < 0 ? "" : " limit " + limit + (offset > 0 ? " offset " + offset : "")), in);
        this.in = in;
        this.keys = keys.toArray(SortKey[]::new);
        keyExprs = keys.stream().map(SortKey::e).toList();
        this.limit = limit;
        this.offset = offset;
        payload = in.out.size();
        types = new Type[payload + this.keys.length];
        for (int i = 0; i < types.length; i++) types[i] = i < payload ? in.out.get(i).type() : keyExprs.get(i - payload).type();
    }
    private static String describe(List<SortKey> keys) {
        var s = new ArrayList<String>();
        for (SortKey k : keys) s.add(k.e() + (k.desc() ? " desc" : ""));
        return String.join(", ", s);
    }
    private Vec[] keyCols(Vec[] v) { return Arrays.copyOfRange(v, payload, v.length); }
    private Keys.IntCmp cmp(Rows r) {
        Vec[] k = keyCols(r.v);
        return (a, b) -> Keys.compare(k, a, k, b, keys);
    }

    private final class Build extends Sink {
        private final Ctx cx;
        final List<Rows> parts = new ArrayList<>();
        final List<SpillFile> runs = new ArrayList<>();
        long charged;
        Build(Ctx cx) { super(SortOp.this); this.cx = cx; }
        private final class Local {
            final Evaluator ev = new Evaluator(keyExprs, in.out, cx.settings.mode);
            Rows rows = new Rows(types);
            long charged;
        }
        @Override Object newLocal() { return new Local(); }
        @Override void consume(Object o, Batch raw) {
            Local l = (Local) o;
            Batch b = raw.dense();
            Vec[] v = Arrays.copyOf(b.cols, types.length);
            System.arraycopy(l.ev.eval(b), 0, v, payload, keys.length);
            l.rows.append(new Batch(v, b.n));
            int keep = limit + offset;
            if (limit >= 0) { if (l.rows.n > 2 * keep + 4 * Vec.SIZE) l.rows = best(l.rows, keep); return; }
            long now = l.rows.bytes() + 4L * l.rows.n;
            cx.memory.addAndGet(now - l.charged);
            l.charged = now;
            if (cx.overLimit() && l.rows.n > Vec.SIZE) {
                SpillFile f = writeRun(cx, l.rows);
                synchronized (runs) { runs.add(f); }
                cx.memory.addAndGet(-l.charged);
                l.charged = 0;
                l.rows = new Rows(types);
            }
        }
        @Override void finishLocal(Object o) {
            Local l = (Local) o;
            synchronized (parts) { parts.add(l.rows); charged += l.charged; }
        }
    }
    private Rows best(Rows r, int keep) {
        int[] order = order(null, r);
        int n = Math.min(keep, r.n);
        Rows k = new Rows(types);
        k.append(new Batch(r.v, n, order));
        return k;
    }
    private int[] order(Ctx cx, Rows r) {
        if (cx != null) return Keys.sortedIndex(cx, r.n, cmp(r));
        int[] a = new int[r.n];
        for (int i = 0; i < a.length; i++) a[i] = i;
        if (a.length > 1) Keys.sort(a, 0, a.length, cmp(r));
        return a;
    }
    private SpillFile writeRun(Ctx cx, Rows r) {
        int[] order = order(null, r);
        SpillFile f = cx.newFile(types, prof);
        for (int from = 0; from < r.n; from += Vec.SIZE) {
            int n = Math.min(Vec.SIZE, r.n - from);
            f.write(new Batch(r.v, n, Arrays.copyOfRange(order, from, from + n)));
        }
        f.seal();
        return f;
    }
    @Override public void run(Ctx cx, Sink sink) {
        if (limit == 0) return;
        var build = new Build(cx);
        Ctx.run(in, cx, build);
        if (build.runs.isEmpty()) {
            Rows all = build.parts.isEmpty() ? new Rows(types) : build.parts.get(0);
            for (int i = 1; i < build.parts.size(); i++) { all.append(new Batch(build.parts.get(i).v, build.parts.get(i).n)); build.parts.set(i, null); }
            int[] order = order(cx, all);
            int first = limit < 0 ? 0 : Math.min(offset, all.n), end = limit < 0 ? all.n : Math.min(all.n, first + limit);
            Vec[] cols = Arrays.copyOf(all.v, payload);
            cx.parallel(1, sink, (x, local) -> {
                for (int from = first; from < end && !sink.done(); from += Vec.SIZE) {
                    int n = Math.min(Vec.SIZE, end - from);
                    emit(sink, local, new Batch(cols, n, Arrays.copyOfRange(order, from, from + n)).dense());
                }
            });
        } else {
            for (Rows r : build.parts) if (r.n > 0) build.runs.add(writeRun(cx, r));
            build.parts.clear();
            List<SpillFile> runs = build.runs;
            prof.note = runs.size() + " spilled runs";
            while (runs.size() > MERGE_WIDTH) {
                var next = new ArrayList<SpillFile>();
                for (int i = 0; i < runs.size(); i += MERGE_WIDTH) {
                    SpillFile to = cx.newFile(types, prof);
                    merge(runs.subList(i, Math.min(runs.size(), i + MERGE_WIDTH)), to::write, () -> false);
                    to.seal();
                    next.add(to);
                }
                runs = next;
            }
            List<SpillFile> last = runs;
            cx.parallel(1, sink, (x, local) -> merge(last, b -> emit(sink, local, new Batch(Arrays.copyOf(b.cols, payload), b.n)), sink::done));
        }
        cx.memory.addAndGet(-build.charged);
    }
    private final class Cursor {
        final SpillFile.Reader in;
        final int order;
        Batch b;
        Vec[] k;
        int i;
        Cursor(SpillFile f, int order) { in = f.reader(); this.order = order; load(); }
        boolean load() {
            b = in.next();
            i = 0;
            if (b == null) { in.close(); return false; }
            k = keyCols(b.cols);
            return true;
        }
        boolean advance() { return ++i < b.n || load(); }
    }
    private void merge(List<SpillFile> runs, java.util.function.Consumer<Batch> to, java.util.function.BooleanSupplier stop) {
        var heap = new PriorityQueue<Cursor>((x, y) -> {
            int c = Keys.compare(x.k, x.i, y.k, y.i, keys);
            return c != 0 ? c : Integer.compare(x.order, y.order);
        });
        try {
            for (int i = 0; i < runs.size(); i++) {
                Cursor c = new Cursor(runs.get(i), i);
                if (c.b != null) heap.add(c);
            }
            Rows buf = new Rows(types);
            while (!heap.isEmpty() && !stop.getAsBoolean()) {
                Cursor c = heap.poll();
                buf.appendRow(c.b.cols, c.i);
                if (c.advance()) heap.add(c);
                if (buf.n == Vec.SIZE) { to.accept(new Batch(buf.v, buf.n).dense()); buf = new Rows(types); }
            }
            if (buf.n > 0) to.accept(new Batch(buf.v, buf.n));
        } finally {
            for (Cursor c : heap) c.in.close();
            for (SpillFile f : runs) f.delete();
        }
    }
}
