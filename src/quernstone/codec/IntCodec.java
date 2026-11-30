package quernstone.codec;

import java.util.Arrays;

/**
 * 64-bit integers as a constant, as runs, as frame-of-reference bit-packing or as bit-packed deltas.
 * The encoder computes the size of each form and keeps the smallest. Arithmetic wraps, so every input round-trips.
 */
public final class IntCodec {
    static final int CONST = 0, RLE = 1, FOR = 2, DELTA = 3;

    private IntCodec() { }
    public static void encode(long[] v, int off, int n, Out out) {
        if (n == 0) return;
        long min = v[off], max = min, dmin = Long.MAX_VALUE, dmax = Long.MIN_VALUE;
        int runs = 1;
        for (int i = 1; i < n; i++) {
            long x = v[off + i], d = x - v[off + i - 1];
            if (x < min) min = x; else if (x > max) max = x;
            if (d != 0) runs++;
            if (d < dmin) dmin = d;
            if (d > dmax) dmax = d;
        }
        if (min == max) { out.u8(CONST).svar(min); return; }
        int w = Bits.width(max - min), dw = Bits.width(dmax - dmin);
        int rw = Bits.width(n);
        long sizeFor = Bits.packedSize(n, w), sizeDelta = Bits.packedSize(n - 1, dw) + 5;
        long sizeRle = Bits.packedSize(runs, w) + Bits.packedSize(runs, rw) + 3;
        if (sizeRle < sizeFor && sizeRle <= sizeDelta) {
            long[] val = new long[runs], len = new long[runs];
            int k = 0;
            for (int i = 0; i < n; i++) {
                if (i == 0 || v[off + i] != val[k]) { if (i > 0) k++; val[k] = v[off + i]; }
                len[k]++;
            }
            out.u8(RLE).uvar(runs).svar(min).u8(w).u8(rw);
            Bits.pack(val, 0, runs, min, w, out);
            Bits.pack(len, 0, runs, 0, rw, out);
        } else if (sizeDelta < sizeFor) {
            long[] d = new long[n - 1];
            for (int i = 1; i < n; i++) d[i - 1] = v[off + i] - v[off + i - 1];
            out.u8(DELTA).svar(v[off]).svar(dmin).u8(dw);
            Bits.pack(d, 0, n - 1, dmin, dw, out);
        } else {
            out.u8(FOR).svar(min).u8(w);
            Bits.pack(v, off, n, min, w, out);
        }
    }
    private static int width(In in) {
        int w = in.u8();
        if (w > 64) throw In.bad("bit width " + w);
        return w;
    }
    public static void decode(In in, long[] dst, int n) {
        if (n == 0) return;
        switch (in.u8()) {
            case CONST -> Arrays.fill(dst, 0, n, in.svar());
            case RLE -> {
                int runs = in.len(n);
                long min = in.svar();
                int w = width(in), rw = width(in), at = 0;
                long[] val = new long[runs], len = new long[runs];
                Bits.unpack(in, val, 0, runs, min, w);
                Bits.unpack(in, len, 0, runs, 0, rw);
                for (int i = 0; i < runs; i++) {
                    if (len[i] < 0 || len[i] > n - at) throw In.bad("run length");
                    Arrays.fill(dst, at, at + (int) len[i], val[i]);
                    at += (int) len[i];
                }
                if (at != n) throw In.bad("runs cover " + at + " of " + n);
            }
            case FOR -> { long min = in.svar(); Bits.unpack(in, dst, 0, n, min, width(in)); }
            case DELTA -> {
                dst[0] = in.svar();
                long dmin = in.svar();
                Bits.unpack(in, dst, 1, n - 1, dmin, width(in));
                for (int i = 1; i < n; i++) dst[i] += dst[i - 1];
            }
            default -> throw In.bad("integer encoding");
        }
    }
}
