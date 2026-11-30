package quernstone.exec.op;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import quernstone.exec.expr.Evaluator;
import quernstone.plan.Expr;
import quernstone.plan.Expr.AggCall;
import quernstone.plan.Expr.Col;
import quernstone.plan.Expr.SortKey;
import quernstone.plan.Rel;
import quernstone.type.Type;
import quernstone.vec.Batch;
import quernstone.vec.Vec;

/**
 * Hash aggregation. Each worker groups into its own table. Over the memory budget a table is frozen: rows of known groups
 * still update it, rows of new groups go raw to partition files. The tables and files are then merged one partition at a time.
 */
final class AggOp extends Op {
    private static final int FANOUT = 16, MAX_DEPTH = 8;
    private final Op in;
    private final int keyCount;
    private final List<AggCall> calls;
    /** Keys, then per call its arguments, filter and sort keys. */
    private final List<Expr> exprs = new ArrayList<>();
    private final int[] argStart, argCount, filterCol;
    private final Type[] evTypes, keyTypes;

    AggOp(Rel.Aggregate a, Op in) {
        super(a.out(), a.aggs().isEmpty() ? "Distinct" : "Aggregate", (a.keyExprs().isEmpty() ? "" : "by " + a.keyExprs() + " ") + describe(a.aggs()), in);
        this.in = in;
        keyCount = a.keys().size();
        calls = a.aggs();
        exprs.addAll(a.keyExprs());
        argStart = new int[calls.size()];
        argCount = new int[calls.size()];
        filterCol = new int[calls.size()];
        for (int i = 0; i < calls.size(); i++) {
            AggCall c = calls.get(i);
            argStart[i] = exprs.size();
            exprs.addAll(c.args());
            for (SortKey k : c.order()) exprs.add(k.e());
            argCount[i] = exprs.size() - argStart[i];
            filterCol[i] = -1;
            if (c.filter() != null) { filterCol[i] = exprs.size(); exprs.add(c.filter()); }
        }
        evTypes = exprs.stream().map(Expr::type).toArray(Type[]::new);
        keyTypes = Arrays.copyOf(evTypes, keyCount);
    }
    private static String describe(List<AggCall> calls) {
        var s = new ArrayList<String>();
        for (AggCall c : calls) s.add(c.fn() + "(" + (c.distinct() ? "distinct " : "") + String.join(", ", c.args().stream().map(Object::toString).toList()) + ")");
        return String.join(", ", s);
    }
    @Override boolean pushBloom(Col c, BloomSlot slot) {
        int i = indexOf(c);
        return i >= 0 && i < keyCount && exprs.get(i) instanceof Col x && in.pushBloom(x, slot);
    }

    /** Groups and their accumulators. */
    private final class Table {
        final GroupTable groups = new GroupTable(keyTypes);
        final Acc[] accs = new Acc[calls.size()];
        Table() {
            for (int i = 0; i < accs.length; i++) accs[i] = Acc.create(calls.get(i));
            if (keyCount == 0) reserve();
        }
        /** Group count, at least one for a scalar aggregate. */
        int size() { return keyCount == 0 ? 1 : groups.size(); }
        void reserve() { for (Acc a : accs) a.reserve(Math.max(1, size())); }
        long bytes() {
            long b = groups.bytes();
            for (Acc a : accs) b += a.bytes();
            return b;
        }
        /** Returns rows that would need a new group while frozen, or null. */
        int[] update(Batch ev, boolean frozen) {
            Vec[] keys = Arrays.copyOf(ev.cols, keyCount);
            int[] g = new int[ev.n];
            int[] live = null;
            int liveN = ev.n, newN = 0;
            int[] fresh = null;
            if (keyCount > 0) {
                long[] h = Keys.hashes(keys, ev.n);
                if (!frozen) for (int i = 0; i < ev.n; i++) g[i] = groups.findOrAdd(keys, i, h[i]);
                else {
                    live = new int[ev.n];
                    fresh = new int[ev.n];
                    liveN = 0;
                    for (int i = 0; i < ev.n; i++) {
                        g[i] = groups.find(keys, i, h[i]);
                        if (g[i] >= 0) live[liveN++] = i; else fresh[newN++] = i;
                    }
                }
            }
            for (int a = 0; a < accs.length; a++) {
                accs[a].reserve(Math.max(1, size()));
                int[] idx = live;
                int n = liveN;
                if (filterCol[a] >= 0) {
                    Vec f = ev.cols[filterCol[a]];
                    idx = new int[liveN];
                    n = 0;
                    for (int i = 0; i < liveN; i++) {
                        int r = live == null ? i : live[i];
                        if (!f.isNull(r) && f.l[r] != 0) idx[n++] = r;
                    }
                }
                accs[a].update(g, idx, n, Arrays.copyOfRange(ev.cols, argStart[a], argStart[a] + argCount[a]));
            }
            return newN == 0 ? null : Arrays.copyOf(fresh, newN);
        }
        /** Adds the groups of other that belong to partition p (all when p is negative). */
        void merge(Table other, int p) {
            int n = other.size();
            int[] map = new int[n];
            for (int i = 0; i < n; i++) map[i] = keyCount == 0 ? 0 : p >= 0 && part(other.groups.hash[i], 0) != p ? -1 : groups.findOrAdd(other.groups.keys.v, i, other.groups.hash[i]);
            for (int a = 0; a < accs.length; a++) {
                accs[a].reserve(Math.max(1, size()));
                accs[a].merge(other.accs[a], map, n);
            }
        }
        void emit(Sink sink, Object local) {
            for (int from = 0; from < size() && !sink.done(); from += Vec.SIZE) {
                int n = Math.min(Vec.SIZE, size() - from);
                Vec[] c = new Vec[out.size()];
                if (keyCount > 0) System.arraycopy(groups.keys.slice(from, n).cols, 0, c, 0, keyCount);
                for (int a = 0; a < accs.length; a++) c[keyCount + a] = accs[a].finish(from, n);
                AggOp.this.emit(sink, local, new Batch(c, n));
            }
        }
    }
    private static int part(long h, int depth) { return (int) (h >>> 60 - 4 * depth) & FANOUT - 1; }

    private final class Build extends Sink {
        private final Ctx cx;
        final List<Table> tables = new ArrayList<>();
        SpillFile[] files;
        long charged;
        Build(Ctx cx) { super(AggOp.this); this.cx = cx; }
        private final class Local {
            final Evaluator ev = new Evaluator(exprs, in.out, cx.settings.mode);
            final Table t = new Table();
            boolean frozen;
            long charged;
        }
        @Override Object newLocal() { return new Local(); }
        @Override void consume(Object o, Batch b) {
            Local l = (Local) o;
            Batch ev = new Batch(l.ev.eval(b), b.n);
            int[] fresh = l.t.update(ev, l.frozen);
            if (fresh != null) partition(ev, fresh, fresh.length, 0, files());
            if (l.frozen) return;
            long now = l.t.bytes();
            cx.memory.addAndGet(now - l.charged);
            l.charged = now;
            l.frozen = keyCount > 0 && cx.overLimit();
        }
        private synchronized SpillFile[] files() {
            if (files == null) files = newFiles(cx);
            return files;
        }
        @Override void finishLocal(Object o) {
            Local l = (Local) o;
            synchronized (tables) { tables.add(l.t); charged += l.charged; }
        }
    }
    private SpillFile[] newFiles(Ctx cx) {
        SpillFile[] f = new SpillFile[FANOUT];
        for (int i = 0; i < FANOUT; i++) f[i] = cx.newFile(evTypes, prof);
        return f;
    }
    private void partition(Batch ev, int[] rows, int n, int depth, SpillFile[] files) {
        long[] h = Keys.hashes(Arrays.copyOf(ev.cols, keyCount), ev.n);
        int[][] sel = new int[FANOUT][];
        int[] count = new int[FANOUT];
        for (int i = 0; i < n; i++) {
            int p = part(h[rows[i]], depth);
            if (sel[p] == null) sel[p] = new int[n];
            sel[p][count[p]++] = rows[i];
        }
        for (int p = 0; p < FANOUT; p++) if (count[p] > 0) files[p].write(new Batch(ev.cols, count[p], sel[p]));
    }

    @Override public void run(Ctx cx, Sink sink) {
        var build = new Build(cx);
        Ctx.run(in, cx, build);
        List<Table> tables = build.tables;
        if (tables.isEmpty()) tables.add(new Table());
        if (build.files == null && (tables.size() == 1 || tables.stream().mapToInt(Table::size).sum() < 4096)) {
            Table t = tables.get(0);
            for (int i = 1; i < tables.size(); i++) t.merge(tables.get(i), -1);
            cx.parallel(1, sink, (x, local) -> t.emit(sink, local));
        } else {
            for (int p = 0; build.files != null && p < FANOUT; p++) build.files[p].seal();
            // With spilled rows each partition may fill the budget, so they run one at a time.
            cx.parallel(FANOUT, build.files == null ? cx.settings.threads : 1, sink, (p, local) -> {
                Table t = new Table();
                for (Table o : tables) t.merge(o, p);
                if (build.files == null) t.emit(sink, local);
                else finishPartition(cx, t, build.files[p], 1, sink, local);
            });
            if (build.files != null) prof.note = "spilled to " + FANOUT + " partitions";
        }
        cx.memory.addAndGet(-build.charged);
    }
    private void finishPartition(Ctx cx, Table t, SpillFile file, int depth, Sink sink, Object local) {
        long budget = Math.max(1 << 16, cx.settings.memoryLimit / 2);
        SpillFile[] deeper = null;
        try (var r = file.reader()) {
            for (Batch b; (b = r.next()) != null; ) {
                int[] fresh = t.update(b, depth < MAX_DEPTH && t.bytes() > budget);
                if (fresh == null) continue;
                if (deeper == null) deeper = newFiles(cx);
                partition(b, fresh, fresh.length, depth, deeper);
            }
        }
        file.delete();
        t.emit(sink, local);
        if (deeper == null) return;
        for (SpillFile f : deeper) {
            if (f.rows > 0 && !sink.done()) finishPartition(cx, new Table(), f, depth + 1, sink, local);
            else f.delete();
        }
    }
}
