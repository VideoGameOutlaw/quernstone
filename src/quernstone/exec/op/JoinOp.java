package quernstone.exec.op;

import java.util.ArrayList;
import java.util.List;
import quernstone.codec.Bloom;
import quernstone.exec.expr.Evaluator;
import quernstone.plan.Expr;
import quernstone.plan.Expr.Col;
import quernstone.plan.Rel;
import quernstone.plan.Rel.JoinKind;
import quernstone.type.SqlException;
import quernstone.type.Type;
import quernstone.vec.Batch;
import quernstone.vec.Vec;

/** Hash join of every kind; nested loops when there is no equality. The right side is built, and spills with the left when too large. */
final class JoinOp extends Op {
    private static final int FANOUT = 16, MAX_DEPTH = 4;
    private final JoinKind kind;
    private final Op left, right;
    private final Rel.Join rel;
    final JoinSpec spec;
    private final Expr residual;
    private final int payload;
    private final boolean keepNullKeys;
    private final List<Col> pairCols;
    private final List<BloomSlot> slots = new ArrayList<>();
    private final List<Integer> slotKeys = new ArrayList<>();

    JoinOp(Rel.Join j, Op left, Op right) {
        super(j.out(), j.kind() == JoinKind.ASOF || j.kind() == JoinKind.ASOF_LEFT ? "AsofJoin"
            : new JoinSpec(j.on(), left.out, right.out, j.kind() == JoinKind.MARK).leftKeys.isEmpty() && j.kind() != JoinKind.MARK ? "NestedLoopJoin" : "HashJoin",
            j.kind() + " on " + j.on(), left, right);
        rel = j;
        kind = j.kind();
        this.left = left;
        this.right = right;
        spec = new JoinSpec(j.on(), left.out, right.out, kind == JoinKind.MARK);
        residual = spec.residual.isEmpty() ? null : Expr.and(spec.residual);
        payload = right.out.size();
        keepNullKeys = kind == JoinKind.FULL;
        pairCols = new ArrayList<>(left.out);
        pairCols.addAll(right.out);
        if (kind == JoinKind.INNER || kind == JoinKind.SEMI) for (int i = 0; i < spec.leftKeys.size(); i++) {
            var slot = new BloomSlot();
            if (spec.strict[i] && spec.leftKeys.get(i) instanceof Col c && left.pushBloom(c, slot)) {
                slots.add(slot);
                slotKeys.add(i);
            }
        }
    }
    @Override boolean pushBloom(Col c, BloomSlot slot) {
        if (left.out.contains(c)) return kind != JoinKind.FULL && left.pushBloom(c, slot);
        return kind == JoinKind.INNER && right.out.contains(c) && right.pushBloom(c, slot);
    }

    /** The build input: rows in memory, or one file per partition once the budget is spent. */
    private final class Build extends Sink {
        private final Ctx cx;
        final Type[] types;
        private final List<Rows> parts = new ArrayList<>();
        private final boolean maySpill;
        volatile SpillFile[] files;
        Build(Ctx cx, boolean maySpill) {
            super(JoinOp.this);
            this.cx = cx;
            this.maySpill = maySpill;
            types = new Type[payload + spec.rightKeys.size()];
            for (int i = 0; i < types.length; i++) types[i] = i < payload ? right.out.get(i).type() : spec.rightKeys.get(i - payload).type();
        }
        final class Local {
            final Evaluator ev = new Evaluator(spec.rightKeys, right.out, cx.settings.mode);
            Rows rows = new Rows(types);
            long charged;
        }
        @Override Object newLocal() { return new Local(); }
        @Override void consume(Object o, Batch in) {
            Local l = (Local) o;
            Batch b = withKeys(l.ev, in, payload, keepNullKeys ? null : spec.strict);
            l.rows.append(b);
            long now = l.rows.bytes() + JoinTable.overhead(l.rows.n);
            cx.memory.addAndGet(now - l.charged);
            l.charged = now;
            if (maySpill && (files != null || cx.overLimit())) spill(l);
        }
        private void spill(Local l) {
            synchronized (this) {
                if (files == null) files = newFiles(cx, types);
            }
            partition(new Batch(l.rows.v, l.rows.n), payload, 0, files);
            cx.memory.addAndGet(-l.charged);
            l.charged = 0;
            l.rows = new Rows(types);
        }
        @Override void finishLocal(Object o) {
            Local l = (Local) o;
            if (files != null) { spill(l); return; }
            synchronized (parts) { parts.add(l.rows); charged += l.charged; }
        }
        private long charged;
        /** After the input is complete: moves late in-memory parts to the files, or returns all rows. */
        Rows finish() {
            if (files != null) {
                for (Rows r : parts) partition(new Batch(r.v, r.n), payload, 0, files);
                parts.clear();
                release();
                return null;
            }
            Rows all = parts.isEmpty() ? new Rows(types) : parts.get(0);
            for (int i = 1; i < parts.size(); i++) all.append(new Batch(parts.get(i).v, parts.get(i).n));
            return all;
        }
        void release() { cx.memory.addAndGet(-charged); charged = 0; }
    }
    private SpillFile[] newFiles(Ctx cx, Type[] types) {
        SpillFile[] f = new SpillFile[FANOUT];
        for (int i = 0; i < FANOUT; i++) f[i] = cx.newFile(types, prof);
        return f;
    }
    /** Appends key columns to the first count columns and drops rows whose strict keys are NULL (when strict is given). */
    private static Batch withKeys(Evaluator ev, Batch in, int count, boolean[] strict) {
        Batch b = in.dense();
        Vec[] k = ev.eval(b);
        Vec[] c = java.util.Arrays.copyOf(b.cols, count + k.length);
        System.arraycopy(k, 0, c, count, k.length);
        if (strict == null) return new Batch(c, b.n);
        boolean nulls = false;
        for (int i = 0; i < k.length; i++) nulls |= strict[i] && k[i].nul != null;
        if (!nulls) return new Batch(c, b.n);
        int[] sel = new int[b.n];
        int n = 0;
        for (int i = 0; i < b.n; i++) if (!Keys.anyNull(k, strict, i)) sel[n++] = i;
        return new Batch(c, n, sel);
    }
    private static void partition(Batch b, int payload, int depth, SpillFile[] files) {
        if (b.n == 0) return;
        Vec[] keys = java.util.Arrays.copyOfRange(b.cols, payload, b.cols.length);
        Batch d = new Batch(keys, b.n, b.sel).dense();
        long[] h = Keys.hashes(d.cols, b.n);
        int[][] sel = new int[FANOUT][16];
        int[] n = new int[FANOUT];
        for (int i = 0; i < b.n; i++) {
            int p = (int) (h[i] >>> 60 - 4 * depth) & FANOUT - 1;
            if (n[p] == sel[p].length) sel[p] = java.util.Arrays.copyOf(sel[p], n[p] * 2);
            sel[p][n[p]++] = b.row(i);
        }
        for (int p = 0; p < FANOUT; p++)
            for (int from = 0; from < n[p]; from += Vec.SIZE) {
                int m = Math.min(Vec.SIZE, n[p] - from);
                files[p].write(new Batch(b.cols, m, java.util.Arrays.copyOfRange(sel[p], from, from + m)));
            }
    }

    @Override public void run(Ctx cx, Sink sink) {
        switch (kind) {
            case MARK -> { new MarkJoin(this, rel, left, right).run(cx, sink); return; }
            case ASOF, ASOF_LEFT -> { new AsofJoin(this, rel, left, right, spec).run(cx, sink); return; }
            default -> { }
        }
        for (BloomSlot s : slots) s.bloom = null;
        var build = new Build(cx, !spec.leftKeys.isEmpty());
        Ctx.run(right, cx, build);
        Rows rows = build.finish();
        if (rows != null) {
            for (int i = 0; i < slots.size() && cx.settings.runtimeBloom; i++) slots.get(i).bloom = bloom(rows.v[payload + slotKeys.get(i)], rows.n);
            prof.note = "build " + rows.n + " rows" + (slots.isEmpty() ? "" : ", bloom filter");
            if (rows.n == 0 && (kind == JoinKind.INNER || kind == JoinKind.SEMI)) { build.release(); return; }
            var table = new JoinTable(rows, payload, spec.strict);
            Ctx.run(left, cx, new Probe(cx, table, sink));
            if (kind == JoinKind.FULL) emitUnmatched(cx, table, sink);
            build.release();
            return;
        }
        Type[] lt = new Type[left.out.size() + spec.leftKeys.size()];
        for (int i = 0; i < lt.length; i++) lt[i] = i < left.out.size() ? left.out.get(i).type() : spec.leftKeys.get(i - left.out.size()).type();
        SpillFile[] probeFiles = newFiles(cx, lt);
        boolean dropNulls = kind == JoinKind.INNER || kind == JoinKind.SEMI;
        Ctx.run(left, cx, new Sink(this) {
            Object newLocal() { return new Evaluator(spec.leftKeys, left.out, cx.settings.mode); }
            void consume(Object l, Batch b) { partition(withKeys((Evaluator) l, b, left.out.size(), dropNulls ? spec.strict : null), left.out.size(), 0, probeFiles); }
            void finishLocal(Object l) { }
        });
        prof.note = "spilled to " + FANOUT + " partitions";
        for (int p = 0; p < FANOUT; p++) joinFiles(cx, build.types, lt, build.files[p], probeFiles[p], 1, sink);
    }
    private static Bloom bloom(Vec v, int n) {
        Bloom b = Bloom.sized(n);
        for (int i = 0; i < n; i++) if (!v.isNull(i)) b.add(Keys.hash(v, i));
        return b;
    }
    /** Joins one pair of partition files, splitting again while the build side is too large. */
    private void joinFiles(Ctx cx, Type[] bt, Type[] pt, SpillFile bf, SpillFile pf, int depth, Sink sink) {
        bf.seal();
        pf.seal();
        if (sink.done()) return;
        if (bf.rows == 0 && (kind == JoinKind.INNER || kind == JoinKind.SEMI) || pf.rows == 0 && kind != JoinKind.FULL) return;
        boolean tooLarge = bf.bytes * 2 > Math.max(cx.settings.memoryLimit, 1 << 16);
        if (tooLarge && depth < MAX_DEPTH) {
            SpillFile[] b2 = newFiles(cx, bt), p2 = newFiles(cx, pt);
            split(bf, payload, depth, b2);
            split(pf, left.out.size(), depth, p2);
            bf.delete();
            pf.delete();
            for (int p = 0; p < FANOUT; p++) joinFiles(cx, bt, pt, b2[p], p2[p], depth + 1, sink);
            return;
        }
        boolean chunked = tooLarge && kind == JoinKind.INNER;
        if (tooLarge) prof.note = chunked ? "spilled, oversized key joined in chunks" : "spilled, oversized key loaded whole";
        long chunk = Math.max(1 << 16, cx.settings.memoryLimit / 2);
        try (var r = bf.reader()) {
            Batch b = r.next();
            do {
                Rows rows = new Rows(bt);
                for (; b != null && (!chunked || rows.bytes() < chunk); b = r.next()) rows.append(b);
                var table = new JoinTable(rows, payload, spec.strict);
                var probe = new Probe(cx, table, sink);
                cx.parallel(1, probe, (x, local) -> {
                    try (var in = pf.reader()) {
                        for (Batch pb; (pb = in.next()) != null && !sink.done(); ) probe.consumeKeyed((Probe.Local) local, pb);
                    }
                });
                if (kind == JoinKind.FULL) emitUnmatched(cx, table, sink);
            } while (b != null);
        }
        bf.delete();
        pf.delete();
    }
    private static void split(SpillFile f, int payload, int depth, SpillFile[] to) {
        try (var r = f.reader()) { for (Batch b; (b = r.next()) != null; ) partition(b, payload, depth, to); }
        for (SpillFile t : to) t.seal();
    }

    /** Streams left rows against the table. */
    private final class Probe extends Sink {
        private final Ctx cx;
        private final JoinTable t;
        private final Sink down;
        private final boolean pairsOut = kind == JoinKind.INNER || kind == JoinKind.LEFT || kind == JoinKind.FULL || kind == JoinKind.SINGLE;
        Probe(Ctx cx, JoinTable t, Sink down) {
            super(JoinOp.this);
            this.cx = cx;
            this.t = t;
            this.down = down;
        }
        final class Local {
            final Evaluator keys = new Evaluator(spec.leftKeys, left.out, cx.settings.mode);
            final JoinTable.Residual res = new JoinTable.Residual(residual, pairCols, cx.settings.mode);
            final Object downLocal = down.newLocal();
            final int[] pl = new int[Vec.SIZE], pb = new int[Vec.SIZE];
            int n;
            boolean[] hit;
        }
        @Override Object newLocal() { return new Local(); }
        @Override void finishLocal(Object l) { down.finishLocal(((Local) l).downLocal); }
        @Override boolean done() { return down.done(); }
        @Override void consume(Object o, Batch raw) {
            Local l = (Local) o;
            Batch b = raw.dense();
            probe(l, b, l.keys.eval(b));
        }
        void consumeKeyed(Local l, Batch b) {
            int c = left.out.size();
            probe(l, new Batch(java.util.Arrays.copyOf(b.cols, c), b.n), java.util.Arrays.copyOfRange(b.cols, c, b.cols.length));
        }
        private void probe(Local l, Batch b, Vec[] k) {
            long[] h = Keys.hashes(k, b.n);
            l.hit = new boolean[b.n];
            l.n = 0;
            boolean firstOnly = !pairsOut && residual == null;
            for (int i = 0; i < b.n; i++) {
                if (Keys.anyNull(k, spec.strict, i)) continue;
                if (firstOnly) {
                    for (int r = t.first(h[i]); r >= 0; r = t.next(r)) if (t.matches(r, h[i], k, i)) { l.hit[i] = true; break; }
                    continue;
                }
                for (int r = t.first(h[i]); r >= 0; r = t.next(r)) {
                    if (!t.matches(r, h[i], k, i)) continue;
                    l.pl[l.n] = i;
                    l.pb[l.n] = r;
                    if (++l.n == Vec.SIZE) {
                        flush(l, b);
                        if (!pairsOut && l.hit[i] || down.done()) break;
                    }
                }
            }
            flush(l, b);
            if (kind == JoinKind.INNER) return;
            boolean want = kind == JoinKind.SEMI;
            int[] sel = new int[b.n];
            int n = 0;
            for (int i = 0; i < b.n; i++) if (l.hit[i] == want) sel[n++] = i;
            if (n == 0) return;
            if (!pairsOut) { emit(down, l.downLocal, new Batch(b.cols, n, sel)); return; }
            Vec[] c = new Vec[out.size()];
            for (int x = 0; x < c.length; x++) c[x] = x < left.out.size() ? b.cols[x].take(sel, n) : Rows.nulls(out.get(x).type(), n);
            emit(down, l.downLocal, new Batch(c, n));
        }
        private void flush(Local l, Batch b) {
            if (l.n == 0) return;
            int n = l.n;
            l.n = 0;
            Batch pairs = null;
            int[] sel = null;
            if (pairsOut || l.res.present()) {
                Vec[] c = new Vec[pairCols.size()];
                int lc = left.out.size();
                for (int x = 0; x < c.length; x++) c[x] = x < lc ? b.cols[x].take(l.pl, n) : t.rows.v[x - lc].take(l.pb, n);
                pairs = new Batch(c, n);
                if (l.res.present()) {
                    int[] m = new int[1];
                    sel = l.res.filter(pairs, m);
                    n = m[0];
                    pairs = new Batch(c, n, sel);
                }
            }
            for (int i = 0; i < n; i++) {
                int p = sel == null ? i : sel[i];
                if (kind == JoinKind.SINGLE && l.hit[l.pl[p]]) throw new SqlException("scalar subquery returned more than one row");
                l.hit[l.pl[p]] = true;
                if (kind == JoinKind.FULL) t.matched[l.pb[p]] = true;
            }
            if (pairsOut && n > 0) emit(down, l.downLocal, pairs);
        }
    }
    private void emitUnmatched(Ctx cx, JoinTable t, Sink sink) {
        cx.parallel(1, sink, (x, local) -> {
            int[] sel = new int[Vec.SIZE];
            for (int r = 0; r < t.rows.n; ) {
                int n = 0;
                for (; r < t.rows.n && n < sel.length; r++) if (!t.matched[r]) sel[n++] = r;
                Vec[] c = new Vec[out.size()];
                int lc = left.out.size();
                for (int i = 0; i < c.length; i++) c[i] = i < lc ? Rows.nulls(out.get(i).type(), n) : t.rows.v[i - lc].take(sel, n);
                emit(sink, local, new Batch(c, n));
            }
        });
    }
}
