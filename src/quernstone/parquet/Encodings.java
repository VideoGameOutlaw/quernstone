package quernstone.parquet;

import java.util.Arrays;
import quernstone.codec.Bits;
import quernstone.codec.In;
import quernstone.codec.Out;

/** Parquet value encodings over long[] and byte[][]. */
final class Encodings {
    static final int PLAIN = 0, PLAIN_DICT = 2, RLE = 3, DELTA_BINARY = 5, DELTA_LENGTH = 6, DELTA_BYTES = 7, RLE_DICT = 8, SPLIT = 9;
    private static final int BLOCK = 128, MINI = 4, PER_MINI = BLOCK / MINI;

    private Encodings() { }

    /** The RLE / bit-packed hybrid without its length prefix. */
    static void hybrid(long[] v, int n, int w, Out out) {
        int i = 0;
        while (i < n) {
            int run = 1;
            while (i + run < n && v[i + run] == v[i]) run++;
            if (run >= 8) {
                out.uvar((long) run << 1);
                for (int k = 0; k < (w + 7) / 8; k++) out.u8((int) (v[i] >>> 8 * k));
                i += run;
                continue;
            }
            // Extend a literal section by groups of eight until a long run starts on a group boundary.
            int end = i;
            while (end < n) {
                int r = 1;
                while (r < 8 && end + r < n && v[end + r] == v[end]) r++;
                if (end > i && r >= 8) break;
                end += 8;
            }
            int groups = (Math.min(end, (n - i + 7) / 8 * 8 + i) - i) / 8;
            long[] lit = new long[groups * 8];
            System.arraycopy(v, i, lit, 0, Math.min(lit.length, n - i));
            out.uvar(groups << 1 | 1);
            Bits.pack(lit, 0, lit.length, 0, w, out);
            i = Math.min(n, i + groups * 8);
        }
    }
    static void readHybrid(In in, long[] dst, int n, int w) {
        if (w < 0 || w > 32) throw In.bad("level width");
        int i = 0;
        while (i < n) {
            long h = in.uvar(), k = h >>> 1;
            if ((h & 1) == 0) {
                if (k == 0 || k > Integer.MAX_VALUE) throw In.bad("run length");
                long x = 0;
                for (int b = 0; b < (w + 7) / 8; b++) x |= (long) in.u8() << 8 * b;
                int m = (int) Math.min(k, n - i);
                Arrays.fill(dst, i, i + m, x);
                i += m;
            } else {
                if (k == 0 || k * w > in.left()) throw In.bad("packed run");
                int m = (int) Math.min(k * 8, n - i);
                In part = in.slice((int) k * w);
                Bits.unpack(part, dst, i, m, 0, w);
                i += m;
            }
        }
    }

    static void deltaBinary(long[] v, int n, Out out) {
        out.uvar(BLOCK).uvar(MINI).uvar(n).svar(n == 0 ? 0 : v[0]);
        long[] d = new long[BLOCK];
        for (int i = 1; i < n; i += BLOCK) {
            int k = Math.min(BLOCK, n - i);
            long min = Long.MAX_VALUE;
            for (int j = 0; j < k; j++) { d[j] = v[i + j] - v[i + j - 1]; min = Math.min(min, d[j]); }
            Arrays.fill(d, k, BLOCK, min);
            out.svar(min);
            int[] w = new int[MINI];
            for (int m = 0; m < MINI; m++) {
                long or = 0;
                for (int j = 0; j < PER_MINI; j++) or |= d[m * PER_MINI + j] - min;
                out.u8(w[m] = Bits.width(or));
            }
            for (int m = 0; m * PER_MINI < k; m++) Bits.pack(d, m * PER_MINI, PER_MINI, min, w[m], out);
        }
    }
    /** The value count must be at most max; the result has exactly that many values. */
    static long[] readDeltaBinary(In in, int max) {
        int block = in.len(1 << 20), mini = in.len(1 << 12), n = in.len(max);
        if (block == 0 || block % 128 != 0 || mini == 0 || block % mini != 0 || block / mini % 32 != 0) throw In.bad("delta block size");
        int per = block / mini;
        long[] v = new long[n], buf = new long[per];
        long last = in.svar();
        if (n == 0) return v;
        v[0] = last;
        int i = 1;
        while (i < n) {
            long min = in.svar();
            byte[] w = in.bytes(mini);
            for (int m = 0; m < mini && i < n; m++) {
                int bits = w[m] & 255;
                if (bits > 64) throw In.bad("delta width");
                Bits.unpack(in, buf, 0, per, min, bits);
                for (int j = 0; j < per && i < n; j++) v[i++] = last += buf[j];
            }
        }
        return v;
    }
    static void deltaLength(byte[][] v, int n, Out out) {
        long[] len = new long[n];
        for (int i = 0; i < n; i++) len[i] = v[i].length;
        deltaBinary(len, n, out);
        for (int i = 0; i < n; i++) out.bytes(v[i]);
    }
    static byte[][] readDeltaLength(In in, int max) {
        long[] len = readDeltaBinary(in, max);
        byte[][] r = new byte[len.length][];
        for (int i = 0; i < r.length; i++) r[i] = in.bytes(size(len[i], in));
        return r;
    }
    private static int size(long x, In in) {
        if (x < 0 || x > in.left()) throw In.bad("string length");
        return (int) x;
    }
    static void deltaBytes(byte[][] v, int n, Out out) {
        long[] pre = new long[n];
        byte[][] rest = new byte[n][];
        for (int i = 0; i < n; i++) {
            int k = i == 0 ? 0 : Arrays.mismatch(v[i - 1], v[i]);
            if (k < 0) k = v[i].length;
            pre[i] = k;
            rest[i] = Arrays.copyOfRange(v[i], k, v[i].length);
        }
        deltaBinary(pre, n, out);
        deltaLength(rest, n, out);
    }
    static byte[][] readDeltaBytes(In in, int max) {
        long[] pre = readDeltaBinary(in, max);
        byte[][] r = readDeltaLength(in, max);
        if (r.length != pre.length) throw In.bad("prefix count");
        byte[] last = new byte[0];
        long total = 0;
        for (int i = 0; i < r.length; i++) {
            if (pre[i] < 0 || pre[i] > last.length) throw In.bad("prefix length");
            byte[] s = Arrays.copyOf(last, (int) pre[i] + r[i].length);
            System.arraycopy(r[i], 0, s, (int) pre[i], r[i].length);
            if ((total += s.length) > 1L << 30) throw In.bad("strings above 1 GB in a page");
            r[i] = last = s;
        }
        return r;
    }
}
