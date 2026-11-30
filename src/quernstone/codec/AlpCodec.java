package quernstone.codec;

/**
 * Doubles that came from short decimals are stored as integers: round(v * 10^e / 10^f), packed by IntCodec.
 * Decoding divides by 10^e, which is correctly rounded while both operands are exact, so it returns the double nearest to
 * the decimal. (e, f) is picked on a sample; a value whose bits do not survive the trip is an exception kept raw at its position.
 */
public final class AlpCodec {
    private static final int RAW = 0, ALP = 1, MAX_E = 18;
    private static final double[] POW = new double[MAX_E + 1], INV = new double[MAX_E + 1];
    static {
        for (int i = 0; i <= MAX_E; i++) { POW[i] = Double.parseDouble("1e" + i); INV[i] = Double.parseDouble("1e-" + i); }
    }

    private AlpCodec() { }
    private static boolean exact(double v, long x, int e, int f) {
        return Double.doubleToRawLongBits(x * POW[f] / POW[e]) == Double.doubleToRawLongBits(v);
    }
    public static void encode(double[] v, int off, int n, Out out) {
        if (n == 0) return;
        int bestE = 0, bestF = 0, step = Math.max(1, n / 32);
        long best = Long.MAX_VALUE;
        for (int e = 0; e <= MAX_E; e++) for (int f = 0; f <= e; f++) {
            long min = Long.MAX_VALUE, max = Long.MIN_VALUE;
            int bad = 0, seen = 0;
            for (int i = 0; i < n; i += step) {
                double x = v[off + i];
                long q = Math.round(x * POW[e] * INV[f]);
                seen++;
                if (exact(x, q, e, f)) { if (q < min) min = q; if (q > max) max = q; } else bad++;
            }
            long cost = bad * 80L + (seen - bad) * (long) (bad == seen ? 0 : Bits.width(max - min));
            if (cost < best) { best = cost; bestE = e; bestF = f; }
        }
        long[] q = new long[n];
        int[] ex = new int[n];
        int bad = 0;
        for (int i = 0; i < n; i++) {
            double x = v[off + i];
            q[i] = Math.round(x * POW[bestE] * INV[bestF]);
            if (!exact(x, q[i], bestE, bestF)) ex[bad++] = i;
        }
        Out t = new Out();
        if (bad < n) {
            long fill = 0;
            for (int i = 0, k = 0; i < n; i++) if (k < bad && ex[k] == i) k++; else { fill = q[i]; break; }
            for (int k = 0; k < bad; k++) q[ex[k]] = fill;
            t.u8(bestE).u8(bestF);
            IntCodec.encode(q, 0, n, t);
            t.uvar(bad);
            for (int k = 0; k < bad; k++) t.uvar(k == 0 ? ex[0] : ex[k] - ex[k - 1]).i64(Double.doubleToRawLongBits(v[off + ex[k]]));
        }
        if (bad == n || t.n >= 8 * n) {
            out.u8(RAW);
            for (int i = 0; i < n; i++) out.i64(Double.doubleToRawLongBits(v[off + i]));
        } else out.u8(ALP).bytes(t.a, 0, t.n);
    }
    public static void decode(In in, double[] dst, int n) {
        if (n == 0) return;
        switch (in.u8()) {
            case RAW -> {
                if (in.left() < 8L * n) throw In.bad("doubles too short");
                for (int i = 0; i < n; i++) dst[i] = Double.longBitsToDouble(in.i64());
            }
            case ALP -> {
                int e = in.u8(), f = in.u8();
                if (e > MAX_E || f > e) throw In.bad("decimal exponent");
                long[] q = new long[n];
                IntCodec.decode(in, q, n);
                double pf = POW[f], pe = POW[e];
                for (int i = 0; i < n; i++) dst[i] = q[i] * pf / pe;
                int bad = in.len(n), at = 0;
                for (int k = 0; k < bad; k++) {
                    at += in.len(n - 1 - at);
                    dst[at] = Double.longBitsToDouble(in.i64());
                }
            }
            default -> throw In.bad("double encoding");
        }
    }
}
