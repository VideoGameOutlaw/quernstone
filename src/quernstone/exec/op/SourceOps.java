package quernstone.exec.op;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;
import quernstone.db.TableData;
import quernstone.exec.Settings;
import quernstone.exec.expr.Evaluator;
import quernstone.plan.Expr;
import quernstone.plan.Expr.Call;
import quernstone.plan.Expr.Col;
import quernstone.plan.Expr.Const;
import quernstone.plan.Rel;
import quernstone.vec.Batch;
import quernstone.vec.Vec;

/** Operators that start a pipeline from stored or constant data. */
final class SourceOps {
    private SourceOps() { }

    static final class ScanOp extends Op {
        private final Rel.Scan scan;
        private final List<TableData.ZonePred> zones = new ArrayList<>();
        private final List<Integer> bloomCols = new ArrayList<>();
        private final List<BloomSlot> blooms = new ArrayList<>();

        ScanOp(Rel.Scan s) {
            super(s.cols(), "Scan", s.table().name() + (Expr.isTrue(s.filter()) ? "" : " where " + s.filter()));
            scan = s;
            for (Expr e : Expr.conjuncts(s.filter())) zone(e);
        }
        private void zone(Expr e) {
            if (!(e instanceof Call c) || c.args().size() != 2) return;
            Expr a = c.args().get(0), b = c.args().get(1);
            String op = c.fn();
            if (a instanceof Const) {
                Expr t = a; a = b; b = t;
                op = switch (op) { case "<" -> ">"; case "<=" -> ">="; case ">" -> "<"; case ">=" -> "<="; default -> op; };
            }
            if (a instanceof Col col && b instanceof Const k && k.value() != null && k.type().equals(col.type())
                && List.of("=", "<", "<=", ">", ">=").contains(op)) {
                int i = indexOf(col);
                if (i >= 0) zones.add(new TableData.ZonePred(scan.idx()[i], op, k.value()));
            }
        }
        @Override boolean pushBloom(Col c, BloomSlot slot) {
            int i = indexOf(c);
            if (i < 0) return false;
            bloomCols.add(i);
            blooms.add(slot);
            return true;
        }
        @Override public void run(Ctx cx, Sink sink) {
            boolean filtered = !Expr.isTrue(scan.filter());
            var skipped = new LongAdder();
            TableData t = scan.table();
            cx.parallel(t.morsels(), new StreamSink<Evaluator>(this, sink) {
                Evaluator newState() { return filtered ? new Evaluator(List.of(scan.filter()), out, cx.settings.mode) : null; }
                void consume(Evaluator ev, Object d, Batch b) { apply(ev, d, b, down); }
            }, (m, local) -> {
                Batch[] bs = t.morsel(m, scan.idx(), zones);
                if (bs.length == 0) skipped.increment();
                @SuppressWarnings("unchecked") var l = (StreamSink.Local<Evaluator>) local;
                for (Batch b : bs) {
                    if (sink.done()) return;
                    if (b.n > 0) apply(l.state, l.down, b, sink);
                }
            });
            String note = "";
            if (skipped.sum() > 0) note = skipped.sum() + " of " + t.morsels() + " morsels skipped";
            for (BloomSlot s : blooms) if (s.rejected.sum() > 0) note += (note.isEmpty() ? "" : ", ") + "bloom rejected " + s.rejected.sum() + " rows";
            prof.note = note;
        }
        private void apply(Evaluator ev, Object downLocal, Batch b, Sink sink) {
            if (ev != null) {
                int[] n = new int[1];
                int[] sel = ev.filter(b, n);
                b = new Batch(b.cols, n[0], sel);
            }
            for (int i = 0; i < blooms.size() && b.n > 0; i++) b = bloom(b, blooms.get(i), b.cols[bloomCols.get(i)]);
            emit(sink, downLocal, b);
        }
        private static Batch bloom(Batch b, BloomSlot slot, Vec v) {
            var f = slot.bloom;
            if (f == null || !slot.useful()) return b;
            int[] sel = new int[b.n];
            int n = 0;
            for (int i = 0; i < b.n; i++) {
                int r = b.row(i);
                sel[n] = r;
                if (!v.isNull(r) && f.mightContain(Keys.hash(v, r))) n++;
            }
            slot.tested.add(b.n);
            slot.rejected.add(b.n - n);
            return new Batch(b.cols, n, sel);
        }
    }

    static final class ValuesOp extends Op {
        private final Rel.Values rel;
        ValuesOp(Rel.Values v) { super(v.cols(), "Values", v.rows().size() + " rows"); rel = v; }
        @Override public void run(Ctx cx, Sink sink) {
            int total = rel.rows().size();
            cx.parallel(1, sink, (x, local) -> {
                for (int from = 0; from < total && !sink.done(); from += Vec.SIZE) {
                    int n = Math.min(Vec.SIZE, total - from);
                    Vec[] v = new Vec[out.size()];
                    for (int c = 0; c < v.length; c++) v[c] = new Vec(out.get(c).type(), n);
                    for (int i = 0; i < n; i++) {
                        List<Expr> row = rel.rows().get(from + i);
                        for (int c = 0; c < v.length; c++) v[c].set(i, constant(row.get(c)));
                    }
                    emit(sink, local, new Batch(v, n));
                }
            });
        }
        static Object constant(Expr e) {
            if (e instanceof Const c) return c.value();
            return new Evaluator(List.of(e), List.of(), Settings.Mode.VECTORISED).eval(new Batch(new Vec[0], 1))[0].get(0);
        }
    }

    /** Emits stored batches as parallel morsels. */
    static void emitAll(Op op, Ctx cx, Sink sink, List<Batch> bs) {
        cx.parallel(bs.size(), sink, (i, local) -> op.emit(sink, local, bs.get(i)));
    }

    static final class SharedOp extends Op {
        private final Rel.SharedDef def;
        private final Op plan;
        /** child is listed in the profile only for the first reader. */
        SharedOp(Rel.Shared s, Op plan, boolean first) {
            super(s.cols(), "Shared", "subplan " + s.def().id + (first ? "" : " (computed once)"));
            def = s.def();
            this.plan = plan;
            if (first) prof.children.add(plan.prof);
        }
        @Override public void run(Ctx cx, Sink sink) {
            List<Batch> bs = cx.shared.get(def.id);
            if (bs == null) {
                var c = new Collect(this);
                Ctx.run(plan, cx, c);
                cx.shared.put(def.id, bs = c.batches());
            }
            emitAll(this, cx, sink, bs);
        }
    }

    static final class RecursiveRefOp extends Op {
        private final int id;
        RecursiveRefOp(Rel.RecursiveRef r) { super(r.cols(), "RecursiveRef", "#" + r.id()); id = r.id(); }
        @Override public void run(Ctx cx, Sink sink) { emitAll(this, cx, sink, cx.working.get(id)); }
    }

    static final class RecursiveOp extends Op {
        private final Rel.Recursive rel;
        private final Op base, step;
        private final List<Integer> volatileDefs;
        /** volatileDefs: shared subplans of the step that read the working table, recomputed every round. */
        RecursiveOp(Rel.Recursive r, Op base, Op step, List<Integer> volatileDefs) {
            super(r.cols(), "Recursive", r.distinct() ? "union" : "union all", base, step);
            rel = r;
            this.base = base;
            this.step = step;
            this.volatileDefs = volatileDefs;
        }
        @Override public void run(Ctx cx, Sink sink) {
            GroupTable seen = rel.distinct() ? new GroupTable(Rows.types(out)) : null;
            Op source = base;
            for (int round = 0; ; round++) {
                for (int d : volatileDefs) cx.shared.remove(d);
                var c = new Collect(this);
                Ctx.run(source, cx, c);
                List<Batch> rows = seen == null ? c.batches() : fresh(c.batches(), seen);
                if (rows.isEmpty()) { prof.note = round + " rounds"; return; }
                emitAll(this, cx, sink, rows);
                if (sink.done()) return;
                cx.working.put(rel.id(), rows);
                source = step;
            }
        }
        private static List<Batch> fresh(List<Batch> in, GroupTable seen) {
            var r = new ArrayList<Batch>();
            for (Batch b : in) {
                int[] sel = new int[b.n];
                int n = 0;
                long[] h = Keys.hashes(b.cols, b.n);
                for (int i = 0; i < b.n; i++) {
                    int before = seen.size();
                    if (seen.findOrAdd(b.cols, i, h[i]) == before) sel[n++] = i;
                }
                if (n > 0) r.add(new Batch(b.cols, n, sel).dense());
            }
            return r;
        }
    }
}
