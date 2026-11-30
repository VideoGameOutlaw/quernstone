package quernstone.exec.op;

import java.util.ArrayList;
import java.util.List;
import quernstone.exec.expr.Evaluator;
import quernstone.plan.Expr;
import quernstone.plan.Expr.Call;
import quernstone.plan.Expr.Col;
import quernstone.plan.Rel;
import quernstone.type.Type;
import quernstone.vec.Batch;
import quernstone.vec.Vec;

/** Adds the ternary result of "any right row satisfies on" to each left row. */
final class MarkJoin {
    private final JoinOp op;
    private final Op left, right;
    private final JoinSpec safe;
    private final Expr rest;
    /** The single "=" when that is all there is besides null-safe keys: then no pair needs evaluating. */
    private final JoinSpec whole;
    private final boolean indexed;
    private final List<Col> pairCols;

    MarkJoin(JoinOp op, Rel.Join j, Op left, Op right) {
        this.op = op;
        this.left = left;
        this.right = right;
        safe = op.spec;
        rest = Expr.and(safe.residual);
        whole = new JoinSpec(rest, left.out, right.out, false);
        indexed = safe.residual.size() == 1 && whole.residual.isEmpty() && rest instanceof Call c && c.fn().equals("=");
        pairCols = new ArrayList<>(left.out);
        pairCols.addAll(right.out);
    }
    /** Rows of the right side, payload columns then key expressions. */
    private Rows collect(Ctx cx, List<Expr> keys) {
        int pay = right.out.size();
        Type[] types = new Type[pay + keys.size()];
        for (int i = 0; i < types.length; i++) types[i] = i < pay ? right.out.get(i).type() : keys.get(i - pay).type();
        Rows all = new Rows(types);
        var c = new Collect(op);
        Ctx.run(right, cx, c);
        var ev = new Evaluator(keys, right.out, cx.settings.mode);
        for (Batch b : c.batches()) {
            Vec[] v = java.util.Arrays.copyOf(b.cols, types.length);
            Vec[] k = ev.eval(b);
            System.arraycopy(k, 0, v, pay, k.length);
            all.append(new Batch(v, b.n));
        }
        return all;
    }
    void run(Ctx cx, Sink sink) { if (indexed) runIndexed(cx, sink); else runGeneral(cx, sink); }

    private void runIndexed(Ctx cx, Sink sink) {
        int safeCount = safe.rightKeys.size(), pay = right.out.size();
        var keys = new ArrayList<>(safe.rightKeys);
        keys.addAll(whole.rightKeys);
        Rows rows = collect(cx, keys);
        Vec[] all = java.util.Arrays.copyOfRange(rows.v, pay, rows.v.length), group = java.util.Arrays.copyOf(all, safeCount);
        Type[] types = rows.types();
        var values = new GroupTable(java.util.Arrays.copyOfRange(types, pay, types.length));
        var groups = new GroupTable(java.util.Arrays.copyOfRange(types, pay, pay + safeCount));
        boolean[] hasNull = new boolean[Math.max(1, rows.n)];
        long[] hv = Keys.hashes(all, rows.n), hg = Keys.hashes(group, rows.n);
        for (int i = 0; i < rows.n; i++) {
            int g = groups.findOrAdd(group, i, hg[i]);
            if (all[safeCount].isNull(i)) hasNull[g] = true; else values.findOrAdd(all, i, hv[i]);
        }
        op.prof.note = values.size() + " distinct values";
        var lk = new ArrayList<>(safe.leftKeys);
        lk.addAll(whole.leftKeys);
        Ctx.run(left, cx, new StreamSink<Evaluator>(op, sink) {
            Evaluator newState() { return new Evaluator(lk, left.out, cx.settings.mode); }
            void consume(Evaluator ev, Object d, Batch raw) {
                Batch b = raw.dense();
                Vec[] k = ev.eval(b), gk = java.util.Arrays.copyOf(k, safeCount);
                long[] h = Keys.hashes(k, b.n), gh = Keys.hashes(gk, b.n);
                Vec mark = new Vec(Type.BOOLEAN, b.n);
                for (int i = 0; i < b.n; i++) {
                    int g = groups.find(gk, i, gh[i]);
                    if (g < 0) continue;
                    if (k[safeCount].isNull(i)) mark.setNull(i);
                    else if (values.find(k, i, h[i]) >= 0) mark.l[i] = 1;
                    else if (hasNull[g]) mark.setNull(i);
                }
                emit(b, mark, down, d);
            }
        });
    }
    private void emit(Batch b, Vec mark, Sink down, Object d) {
        Vec[] c = java.util.Arrays.copyOf(b.cols, b.cols.length + 1);
        c[b.cols.length] = mark;
        op.emit(down, d, new Batch(c, b.n));
    }
    private static final class State { Evaluator keys, pred; final int[] pl = new int[Vec.SIZE], pb = new int[Vec.SIZE]; }

    private void runGeneral(Ctx cx, Sink sink) {
        boolean trivial = Expr.isTrue(rest);
        var table = new JoinTable(collect(cx, safe.rightKeys), right.out.size(), new boolean[safe.rightKeys.size()]);
        Ctx.run(left, cx, new StreamSink<State>(op, sink) {
            State newState() {
                State s = new State();
                s.keys = new Evaluator(safe.leftKeys, left.out, cx.settings.mode);
                if (!trivial) s.pred = new Evaluator(List.of(rest), pairCols, cx.settings.mode);
                return s;
            }
            void consume(State s, Object d, Batch raw) {
                Batch b = raw.dense();
                Vec[] k = s.keys.eval(b);
                long[] h = Keys.hashes(k, b.n);
                Vec mark = new Vec(Type.BOOLEAN, b.n);
                int n = 0;
                for (int i = 0; i < b.n; i++) {
                    for (int r = table.first(h[i]); r >= 0; r = table.next(r)) {
                        if (!table.matches(r, h[i], k, i)) continue;
                        if (trivial) { mark.l[i] = 1; break; }
                        s.pl[n] = i;
                        s.pb[n] = r;
                        if (++n == Vec.SIZE) {
                            evaluate(s, b, n, mark);
                            n = 0;
                            if (mark.l[i] != 0) break;
                        }
                    }
                }
                evaluate(s, b, n, mark);
                emit(b, mark, down, d);
            }
            private void evaluate(State s, Batch b, int n, Vec mark) {
                if (n == 0) return;
                Vec[] c = new Vec[pairCols.size()];
                int lc = left.out.size();
                for (int x = 0; x < c.length; x++) c[x] = x < lc ? b.cols[x].take(s.pl, n) : table.rows.v[x - lc].take(s.pb, n);
                Vec v = s.pred.eval(new Batch(c, n))[0];
                for (int p = 0; p < n; p++) {
                    int i = s.pl[p];
                    if (mark.l[i] != 0) continue;
                    if (v.isNull(p)) mark.setNull(i);
                    else if (v.l[p] != 0) {
                        mark.l[i] = 1;
                        if (mark.nul != null) mark.nul[i] = false;
                    }
                }
            }
        });
    }
}
