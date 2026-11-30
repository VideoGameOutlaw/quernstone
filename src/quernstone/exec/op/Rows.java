package quernstone.exec.op;

import java.util.Arrays;
import java.util.List;
import quernstone.plan.Expr.Col;
import quernstone.type.Type;
import quernstone.vec.Batch;
import quernstone.vec.Vec;

/** Growable dense columns: the row store of every pipeline breaker. */
final class Rows {
    final Vec[] v;
    int n;
    /** Bytes of string and nested values, counted as rows arrive. */
    private long objectBytes;
    private int capacity = 64;

    Rows(Type[] types) {
        v = new Vec[types.length];
        for (int i = 0; i < types.length; i++) v[i] = new Vec(types[i], capacity);
    }
    static Type[] types(List<Col> cols) { return cols.stream().map(Col::type).toArray(Type[]::new); }
    Type[] types() { return Arrays.stream(v).map(x -> x.type).toArray(Type[]::new); }

    /** An estimate of the heap held. */
    long bytes() { return (long) capacity * 9 * v.length + objectBytes; }

    private void reserve(int more) {
        if (n + more <= capacity) return;
        capacity = Math.max(n + more, capacity + (capacity >> 1));
        for (Vec x : v) grow(x, capacity);
    }
    static void grow(Vec x, int cap) {
        if (x.l != null) x.l = Arrays.copyOf(x.l, cap);
        else if (x.d != null) x.d = Arrays.copyOf(x.d, cap);
        else x.o = Arrays.copyOf(x.o, cap);
        if (x.nul != null) x.nul = Arrays.copyOf(x.nul, cap);
    }
    void append(Batch b) { append(b.cols, b.sel, b.n); }
    void append(Vec[] src, int[] sel, int m) {
        reserve(m);
        for (int c = 0; c < v.length; c++) {
            Vec s = src[c], t = v[c];
            if (t.l != null) { if (sel == null) System.arraycopy(s.l, 0, t.l, n, m); else for (int i = 0; i < m; i++) t.l[n + i] = s.l[sel[i]]; }
            else if (t.d != null) { if (sel == null) System.arraycopy(s.d, 0, t.d, n, m); else for (int i = 0; i < m; i++) t.d[n + i] = s.d[sel[i]]; }
            else {
                long size = 0;
                for (int i = 0; i < m; i++) {
                    Object x = t.o[n + i] = s.o[sel == null ? i : sel[i]];
                    if (x instanceof String str) size += 40 + str.length(); else if (x != null) size += 64;
                }
                objectBytes += size;
            }
            if (s.nul != null) {
                if (t.nul == null) t.nul = new boolean[capacity];
                if (sel == null) System.arraycopy(s.nul, 0, t.nul, n, m); else for (int i = 0; i < m; i++) t.nul[n + i] = s.nul[sel[i]];
            }
        }
        n += m;
    }
    void appendRow(Vec[] src, int i) {
        reserve(1);
        for (int c = 0; c < v.length; c++) {
            v[c].copyFrom(n, src[c], i);
            if (v[c].o != null) objectBytes += v[c].o[n] instanceof String s ? 40 + s.length() : 64;
        }
        n++;
    }
    /** A dense copy of rows from..from+m. */
    Batch slice(int from, int m) {
        int[] sel = new int[m];
        for (int i = 0; i < m; i++) sel[i] = from + i;
        return take(sel, m);
    }
    Batch take(int[] sel, int m) {
        Vec[] c = new Vec[v.length];
        for (int i = 0; i < c.length; i++) c[i] = v[i].take(sel, m);
        return new Batch(c, m);
    }
    static Vec nulls(Type t, int m) {
        Vec r = new Vec(t, m);
        r.nul = new boolean[m];
        Arrays.fill(r.nul, true);
        return r;
    }
}
