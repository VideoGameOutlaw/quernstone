package quernstone.exec.op;

import java.math.BigInteger;
import quernstone.exec.expr.Values;
import quernstone.plan.Expr.AggCall;
import quernstone.plan.Expr.WinCall;
import quernstone.type.Type;
import quernstone.vec.Vec;

/**
 * Aggregates over the frames of one partition. Exact sums and counts use prefix sums; min, max and double sums use a
 * segment tree; anything else recomputes the frame, reusing the previous row's value when the frame did not change.
 */
final class WindowAgg {
    private WindowAgg() { }

    /** args are per input row; pass (nullable) is the FILTER result; order maps positions base.. to input rows. */
    static void run(WinCall w, Frames f, Vec[] args, Vec pass, int[] order, int base, int n, Vec out) {
        Type t = w.args().isEmpty() ? null : w.args().get(0).type();
        boolean plain = t != null || w.fn().startsWith("count");
        if (plain) switch (w.fn()) {
            case "count", "count_star" -> { prefixCount(w, f, args, pass, order, base, n, out); return; }
            case "sum", "avg" -> {
                if (t.isInt() || t.isDecimal()) { prefixSum(w, f, args[0], pass, order, base, n, out); return; }
                if (t.kind() == Type.Kind.DOUBLE) { tree(w, f, args[0], pass, order, base, n, out); return; }
            }
            case "min", "max" -> { tree(w, f, args[0], pass, order, base, n, out); return; }
            default -> { }
        }
        recompute(w, f, args, pass, order, base, n, out);
    }
    private static boolean passes(Vec pass, int r) { return pass == null || !pass.isNull(r) && pass.l[r] != 0; }

    private static void prefixCount(WinCall w, Frames f, Vec[] args, Vec pass, int[] order, int base, int n, Vec out) {
        boolean skip = w.fn().equals("count") && args.length > 0;
        long[] p = new long[n + 1];
        for (int i = 0; i < n; i++) {
            int r = order[base + i];
            p[i + 1] = p[i] + (passes(pass, r) && !(skip && args[0].isNull(r)) ? 1 : 0);
        }
        int[] rg = new int[6];
        for (int i = 0; i < n; i++) {
            long c = 0;
            for (int k = f.ranges(i, rg) - 1; k >= 0; k--) c += p[rg[2 * k + 1]] - p[rg[2 * k]];
            out.l[order[base + i]] = c;
        }
    }
    private static void prefixSum(WinCall w, Frames f, Vec a, Vec pass, int[] order, int base, int n, Vec out) {
        long[] count = new long[n + 1];
        BigInteger[] big = null;
        long[] sum = new long[n + 1];
        boolean small = a.l != null;
        for (int i = 0; i < n; i++) {
            int r = order[base + i];
            boolean use = passes(pass, r) && !a.isNull(r);
            count[i + 1] = count[i] + (use ? 1 : 0);
            if (small) {
                long v = use ? a.l[r] : 0, s = sum[i] + v;
                if (((sum[i] ^ s) & (v ^ s)) < 0) small = false; else sum[i + 1] = s;
            }
        }
        if (!small) {
            big = new BigInteger[n + 1];
            big[0] = BigInteger.ZERO;
            for (int i = 0; i < n; i++) {
                int r = order[base + i];
                big[i + 1] = !passes(pass, r) || a.isNull(r) ? big[i] : big[i].add(a.l != null ? BigInteger.valueOf(a.l[r]) : (BigInteger) a.o[r]);
            }
        }
        int[] rg = new int[6];
        for (int i = 0; i < n; i++) {
            long c = 0;
            BigInteger s = BigInteger.ZERO;
            for (int k = f.ranges(i, rg) - 1; k >= 0; k--) {
                int lo = rg[2 * k], hi = rg[2 * k + 1];
                c += count[hi] - count[lo];
                s = s.add(small ? BigInteger.valueOf(sum[hi]).subtract(BigInteger.valueOf(sum[lo])) : big[hi].subtract(big[lo]));
            }
            Acc.exact(out, order[base + i], s, c, w.fn().equals("avg"), a.type, w.type());
        }
    }
    private static void tree(WinCall w, Frames f, Vec a, Vec pass, int[] order, int base, int n, Vec out) {
        boolean best = !w.fn().equals("sum") && !w.fn().equals("avg");
        int sign = w.fn().equals("max") ? 1 : -1;
        int size = Integer.highestOneBit(Math.max(1, n - 1)) * 2;
        int[] win = best ? new int[2 * size] : null;
        double[] sum = best ? null : new double[2 * size];
        long[] count = new long[n + 1];
        if (best) java.util.Arrays.fill(win, -1);
        for (int i = 0; i < n; i++) {
            int r = order[base + i];
            boolean use = passes(pass, r) && !a.isNull(r);
            count[i + 1] = count[i] + (use ? 1 : 0);
            if (!use) continue;
            if (best) win[size + i] = r; else sum[size + i] = a.d[r];
        }
        for (int i = size - 1; i > 0; i--) if (best) win[i] = better(a, win[2 * i], win[2 * i + 1], sign); else sum[i] = sum[2 * i] + sum[2 * i + 1];
        int[] rg = new int[6];
        for (int i = 0; i < n; i++) {
            int b = -1;
            double s = 0;
            long c = 0;
            int ranges = f.ranges(i, rg);
            for (int k = 0; k < ranges; k++) {
                c += count[rg[2 * k + 1]] - count[rg[2 * k]];
                for (int lo = rg[2 * k] + size, hi = rg[2 * k + 1] + size; lo < hi; lo >>= 1, hi >>= 1) {
                    if ((lo & 1) == 1) { if (best) b = better(a, b, win[lo], sign); else s += sum[lo]; lo++; }
                    if ((hi & 1) == 1) { hi--; if (best) b = better(a, b, win[hi], sign); else s += sum[hi]; }
                }
            }
            int r = order[base + i];
            if (c == 0) out.nul[r] = true;
            else if (best) out.copyFrom(r, a, b);
            else out.d[r] = w.fn().equals("avg") ? s / c : s;
        }
    }
    private static int better(Vec a, int x, int y, int sign) {
        if (x < 0 || y < 0) return Math.max(x, y);
        return Values.compare(a, x, a, y) * sign >= 0 ? x : y;
    }
    private static void recompute(WinCall w, Frames f, Vec[] args, Vec pass, int[] order, int base, int n, Vec out) {
        var call = new AggCall(w.fn(), false, w.args(), null, java.util.List.of(), w.type());
        int[] rg = new int[6], last = new int[6], idx = new int[n], zero = new int[out.capacity()];
        int lastCount = -1;
        Vec value = null;
        for (int i = 0; i < n; i++) {
            int k = f.ranges(i, rg);
            if (k != lastCount || !java.util.Arrays.equals(rg, 0, 2 * k, last, 0, 2 * k)) {
                int m = 0;
                for (int x = 0; x < k; x++) for (int p = rg[2 * x]; p < rg[2 * x + 1]; p++) if (passes(pass, order[base + p])) idx[m++] = order[base + p];
                Acc acc = Acc.create(call);
                acc.reserve(1);
                acc.update(zero, idx, m, args);
                value = acc.finish(0, 1);
                System.arraycopy(rg, 0, last, 0, 6);
                lastCount = k;
            }
            out.copyFrom(order[base + i], value, 0);
        }
    }
}
