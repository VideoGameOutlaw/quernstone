package quernstone.exec.op;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import quernstone.exec.expr.Evaluator;
import quernstone.exec.expr.FusedPipeline;
import quernstone.plan.Expr;
import quernstone.plan.Expr.Col;
import quernstone.plan.Rel;
import quernstone.type.Type;
import quernstone.vec.Batch;
import quernstone.vec.Vec;

/** Operators that work batch by batch and keep no rows. */
final class StreamOps {
    private StreamOps() { }

    /** A collapsed chain of filters and projections. */
    static final class FusedOp extends Op {
        private final Op in;
        private final Expr filter;
        private final List<Expr> exprs;
        FusedOp(List<Col> out, Op in, Expr filter, List<Expr> exprs) {
            super(out, filter == null ? "Project" : "Filter", filter == null ? exprs.toString() : filter.toString(), in);
            this.in = in;
            this.filter = filter;
            this.exprs = exprs;
        }
        @Override boolean pushBloom(Col c, BloomSlot slot) {
            int i = indexOf(c);
            return i >= 0 && exprs.get(i) instanceof Col x && in.pushBloom(x, slot);
        }
        @Override public void run(Ctx cx, Sink sink) {
            Ctx.run(in, cx, new StreamSink<FusedPipeline>(this, sink) {
                FusedPipeline newState() { return new FusedPipeline(filter, exprs, in.out, cx.settings.mode); }
                void consume(FusedPipeline f, Object d, Batch b) { emit(down, d, f.apply(b)); }
            });
        }
    }
    /** A filter that keeps its input columns only needs a selection vector. */
    static final class FilterOp extends Op {
        private final Op in;
        private final Expr pred;
        FilterOp(Op in, Expr pred) {
            super(in.out, "Filter", pred.toString(), in);
            this.in = in;
            this.pred = pred;
        }
        @Override boolean pushBloom(Col c, BloomSlot slot) { return in.pushBloom(c, slot); }
        @Override public void run(Ctx cx, Sink sink) {
            Ctx.run(in, cx, new StreamSink<Evaluator>(this, sink) {
                Evaluator newState() { return new Evaluator(List.of(pred), out, cx.settings.mode); }
                void consume(Evaluator ev, Object d, Batch b) {
                    int[] n = new int[1];
                    int[] sel = ev.filter(b, n);
                    emit(down, d, new Batch(b.cols, n[0], sel));
                }
            });
        }
    }

    static final class LimitOp extends Op {
        private final Op in;
        private final long count, offset;
        LimitOp(Op in, long count, long offset) {
            super(in.out, "Limit", (count < 0 ? "all" : count) + (offset > 0 ? " offset " + offset : ""), in);
            this.in = in;
            this.count = count;
            this.offset = offset;
        }
        @Override public void run(Ctx cx, Sink sink) {
            var seen = new AtomicLong();
            long end = count < 0 || count > Long.MAX_VALUE - offset ? Long.MAX_VALUE : offset + count;
            if (end == 0 || count == 0) return;
            Ctx.run(in, cx, new StreamSink<Object>(this, sink) {
                Object newState() { return null; }
                void consume(Object s, Object d, Batch b) {
                    long from = seen.getAndAdd(b.n);
                    int lo = (int) Math.max(0, Math.min(b.n, offset - from)), hi = (int) Math.max(0, Math.min(b.n, end - from));
                    if (lo >= hi) return;
                    int[] sel = new int[hi - lo];
                    for (int i = 0; i < sel.length; i++) sel[i] = b.row(lo + i);
                    emit(down, d, new Batch(b.cols, sel.length, sel));
                }
                @Override boolean done() { return seen.get() >= end || down.done(); }
            });
        }
    }

    static final class UnionAllOp extends Op {
        private final Op l, r;
        UnionAllOp(List<Col> out, Op l, Op r) {
            super(out, "UnionAll", "", l, r);
            this.l = l;
            this.r = r;
        }
        @Override public void run(Ctx cx, Sink sink) {
            for (Op in : List.of(l, r)) {
                if (sink.done()) return;
                Ctx.run(in, cx, new StreamSink<Object>(this, sink) {
                    Object newState() { return null; }
                    void consume(Object s, Object d, Batch b) { emit(down, d, b); }
                });
            }
        }
    }

    /** INTERSECT and EXCEPT, with and without ALL: counts every distinct row on both sides. */
    static final class SetDiffOp extends Op {
        private final Rel.SetKind kind;
        private final Op l, r;
        SetDiffOp(Rel.SetOp s, Op l, Op r) {
            super(s.cols(), s.kind().name(), "", l, r);
            kind = s.kind();
            this.l = l;
            this.r = r;
        }
        @Override public void run(Ctx cx, Sink sink) {
            var table = new GroupTable(Rows.types(out));
            long[][] counts = new long[2][64];
            for (int side = 0; side < 2; side++) {
                var c = new Collect(this);
                Ctx.run(side == 0 ? l : r, cx, c);
                for (Batch b : c.batches()) {
                    long[] h = Keys.hashes(b.cols, b.n);
                    for (int i = 0; i < b.n; i++) {
                        int g = side == 0 ? table.findOrAdd(b.cols, i, h[i]) : table.find(b.cols, i, h[i]);
                        if (g < 0) continue;
                        if (g >= counts[0].length) for (int k = 0; k < 2; k++) counts[k] = java.util.Arrays.copyOf(counts[k], g * 2);
                        counts[side][g]++;
                    }
                }
            }
            cx.parallel(1, sink, (x, local) -> {
                int[] sel = new int[Vec.SIZE];
                int n = 0;
                for (int g = 0; g < table.size(); g++) {
                    long a = counts[0][g], b = counts[1][g];
                    long copies = switch (kind) {
                        case INTERSECT -> b > 0 ? 1 : 0;
                        case INTERSECT_ALL -> Math.min(a, b);
                        case EXCEPT -> b > 0 ? 0 : 1;
                        case EXCEPT_ALL -> Math.max(0, a - b);
                        case UNION_ALL -> throw new IllegalStateException();
                    };
                    for (; copies > 0; copies--) {
                        sel[n++] = g;
                        if (n == sel.length) { emit(sink, local, table.keys.take(sel, n)); n = 0; }
                    }
                }
                emit(sink, local, table.keys.take(sel, n));
            });
        }
    }

    static final class UnnestOp extends Op {
        private final Rel.Unnest rel;
        private final Op in;
        UnnestOp(Rel.Unnest u, Op in) {
            super(u.out(), "Unnest", u.lists().toString(), in);
            rel = u;
            this.in = in;
        }
        @Override boolean pushBloom(Col c, BloomSlot slot) { return in.out.contains(c) && in.pushBloom(c, slot); }
        private final class State {
            Evaluator ev;
            int[] sel = new int[Vec.SIZE];
            Vec[] extra;
            int n;
            void reset() {
                extra = new Vec[rel.cols().size() + (rel.ordinality() == null ? 0 : 1)];
                for (int i = 0; i < extra.length; i++) extra[i] = new Vec(i < rel.cols().size() ? rel.cols().get(i).type() : Type.BIGINT, Vec.SIZE);
                n = 0;
            }
        }
        @Override public void run(Ctx cx, Sink sink) {
            Ctx.run(in, cx, new StreamSink<State>(this, sink) {
                State newState() {
                    State s = new State();
                    s.ev = new Evaluator(rel.lists(), in.out, cx.settings.mode);
                    s.reset();
                    return s;
                }
                void consume(State s, Object d, Batch b) {
                    Vec[] lists = s.ev.eval(b);
                    for (int i = 0; i < b.n; i++) {
                        if (down.done()) break;
                        boolean map = lists[0].type.kind() == Type.Kind.MAP;
                        int len = 0;
                        List<?>[] vals = new List<?>[rel.cols().size()];
                        if (map) {
                            Map<?, ?> m = (Map<?, ?>) lists[0].get(i);
                            if (m != null) { vals[0] = new ArrayList<Object>(m.keySet()); vals[1] = new ArrayList<Object>(m.values()); len = m.size(); }
                        } else for (int c = 0; c < lists.length; c++) {
                            vals[c] = (List<?>) lists[c].get(i);
                            if (vals[c] != null) len = Math.max(len, vals[c].size());
                        }
                        boolean pad = len == 0 && rel.outer();
                        for (int k = 0; k < len || pad; k++) {
                            s.sel[s.n] = b.row(i);
                            for (int c = 0; c < vals.length; c++) s.extra[c].set(s.n, vals[c] != null && k < vals[c].size() ? vals[c].get(k) : null);
                            if (rel.ordinality() != null) s.extra[vals.length].set(s.n, pad ? null : (Object) (long) (k + 1));
                            if (++s.n == Vec.SIZE) flush(s, d, b);
                            pad = false;
                        }
                    }
                    flush(s, d, b);
                }
                private void flush(State s, Object d, Batch b) {
                    if (s.n == 0) return;
                    Vec[] c = new Vec[out.size()];
                    int left = in.out.size();
                    for (int i = 0; i < left; i++) c[i] = b.cols[i].take(s.sel, s.n);
                    for (int i = 0; i < s.extra.length; i++) c[left + i] = s.extra[i];
                    int n = s.n;
                    s.reset();
                    emit(down, d, new Batch(c, n));
                }
            });
        }
    }

    /** Substitutes a projection into expressions above it, or returns null when that would repeat work. */
    static List<Expr> inline(List<Expr> above, List<Col> cols, List<Expr> exprs) {
        var once = new HashSet<Col>();
        boolean[] ok = {true};
        for (Expr e : above) e.map(x -> {
            if (x instanceof Col c) {
                int i = cols.indexOf(c);
                if (i >= 0 && !(exprs.get(i) instanceof Col) && !(exprs.get(i) instanceof Expr.Const) && !once.add(c)) ok[0] = false;
            }
            return x;
        });
        if (!ok[0]) return null;
        return Expr.mapAll(above, x -> x instanceof Col c && cols.indexOf(c) >= 0 ? exprs.get(cols.indexOf(c)) : x);
    }
}
