package quernstone.exec.op;

import quernstone.exec.expr.Values;
import quernstone.plan.Expr.SortKey;
import quernstone.vec.Vec;

/** Hashing, equality and ordering of key columns. */
final class Keys {
    private Keys() { }
    static long mix(long h) {
        h = (h ^ (h >>> 32)) * 0x9E3779B97F4A7C15L;
        h = (h ^ (h >>> 29)) * 0xBF58476D1CE4E5B9L;
        return h ^ (h >>> 32);
    }
    static long hash(Vec v, int i) {
        if (v.nul != null && v.nul[i]) return 0x5bd1e995L;
        if (v.l != null) return mix(v.l[i] + 0x1234567);
        if (v.d != null) return mix(Double.doubleToLongBits(v.d[i] + 0.0) + 0x7654321);
        return v.o[i] instanceof String s ? mix(s.hashCode() * 0x100000001B3L + s.length()) : mix(Values.hash(v, i));
    }
    static long[] hashes(Vec[] keys, int n) {
        long[] h = new long[n];
        for (int c = 0; c < keys.length; c++) {
            Vec v = keys[c];
            if (c == 0) for (int i = 0; i < n; i++) h[i] = hash(v, i);
            else for (int i = 0; i < n; i++) h[i] = mix(h[i] * 31 + hash(v, i));
        }
        return h;
    }
    static boolean equal(Vec[] a, int i, Vec[] b, int j) {
        for (int c = 0; c < a.length; c++) {
            Vec x = a[c], y = b[c];
            boolean nx = x.nul != null && x.nul[i], ny = y.nul != null && y.nul[j];
            if (nx || ny) { if (nx != ny) return false; continue; }
            if (x.l != null) { if (x.l[i] != y.l[j]) return false; }
            else if (!Values.equal(x, i, y, j)) return false;
        }
        return true;
    }
    static boolean anyNull(Vec[] v, boolean[] strict, int i) {
        for (int c = 0; c < v.length; c++) if (strict[c] && v[c].nul != null && v[c].nul[i]) return true;
        return false;
    }

    /** Compares rows by sort keys; key columns are aligned with ks. */
    static int compare(Vec[] a, int i, Vec[] b, int j, SortKey[] ks) {
        for (int c = 0; c < ks.length; c++) {
            Vec x = a[c], y = b[c];
            boolean nx = x.nul != null && x.nul[i], ny = y.nul != null && y.nul[j];
            if (nx || ny) {
                if (nx && ny) continue;
                return nx == ks[c].nullsFirst() ? -1 : 1;
            }
            int r = x.l != null ? Long.compare(x.l[i], y.l[j]) : Values.compare(x, i, y, j);
            if (r != 0) return ks[c].desc() ? -r : r;
        }
        return 0;
    }
    interface IntCmp { int compare(int a, int b); }
    /** A stable merge sort of row numbers. */
    static void sort(int[] a, int from, int to, IntCmp cmp) { sort(a.clone(), a, from, to, cmp); }
    private static void sort(int[] src, int[] dst, int lo, int hi, IntCmp c) {
        if (hi - lo < 8) {
            for (int i = lo + 1; i < hi; i++) {
                int x = dst[i], j = i - 1;
                while (j >= lo && c.compare(dst[j], x) > 0) { dst[j + 1] = dst[j]; j--; }
                dst[j + 1] = x;
            }
            return;
        }
        int mid = (lo + hi) >>> 1;
        sort(dst, src, lo, mid, c);
        sort(dst, src, mid, hi, c);
        merge(src, lo, mid, hi, dst, c);
    }
    static void merge(int[] src, int lo, int mid, int hi, int[] dst, IntCmp c) {
        if (c.compare(src[mid - 1], src[mid]) <= 0) { System.arraycopy(src, lo, dst, lo, hi - lo); return; }
        for (int i = lo, p = lo, q = mid; i < hi; i++) dst[i] = q >= hi || p < mid && c.compare(src[p], src[q]) <= 0 ? src[p++] : src[q++];
    }
    /** Sorts 0..n-1, splitting the work over the workers when it is large. */
    static int[] sortedIndex(Ctx cx, int n, IntCmp cmp) {
        int[] a = new int[n];
        for (int i = 0; i < n; i++) a[i] = i;
        int parts = n < 20_000 ? 1 : cx.settings.threads;
        if (parts <= 1) { if (n > 1) sort(a, 0, n, cmp); return a; }
        int[] bounds = new int[parts + 1];
        for (int i = 0; i <= parts; i++) bounds[i] = (int) ((long) n * i / parts);
        int[] base = a;
        cx.parallel(parts, p -> {
            int[] run = java.util.Arrays.copyOfRange(base, bounds[p], bounds[p + 1]);
            sort(run, 0, run.length, cmp);
            System.arraycopy(run, 0, base, bounds[p], run.length);
        });
        int[] other = new int[n];
        for (int step = 1; step < parts; step *= 2) {
            for (int p = 0; p < parts; p += 2 * step) {
                int lo = bounds[p], mid = bounds[Math.min(parts, p + step)], hi = bounds[Math.min(parts, p + 2 * step)];
                if (mid == hi || lo == mid) System.arraycopy(a, lo, other, lo, hi - lo); else merge(a, lo, mid, hi, other, cmp);
            }
            int[] t = a; a = other; other = t;
        }
        return a;
    }
}
