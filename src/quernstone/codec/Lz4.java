package quernstone.codec;

import java.util.Arrays;

/** The LZ4 block format: token, literals, 16-bit offset, match. */
public final class Lz4 {
    private Lz4() { }
    public static byte[] compress(byte[] s) {
        Out out = new Out(s.length / 2 + 32);
        int[] table = new int[1 << 14];
        Arrays.fill(table, -1);
        int lit = 0, p = 0;
        // The format requires the last five bytes to be literals and no match to start in the last twelve.
        while (p <= s.length - 13) {
            int x = (int) Bits.I32.get(s, p), h = x * 0x9e3779b1 >>> 18, c = table[h];
            table[h] = p;
            if (c < 0 || p - c > 65_535 || (int) Bits.I32.get(s, c) != x) { p++; continue; }
            int len = 4;
            while (p + len < s.length - 5 && s[c + len] == s[p + len]) len++;
            sequence(out, s, lit, p - lit, p - c, len);
            p += len;
            lit = p;
        }
        sequence(out, s, lit, s.length - lit, 0, 0);
        return out.done();
    }
    private static void sequence(Out out, byte[] s, int at, int n, int off, int len) {
        int m = len == 0 ? 0 : len - 4;
        out.u8(Math.min(n, 15) << 4 | Math.min(m, 15));
        extra(out, n);
        out.bytes(s, at, n);
        if (len > 0) { out.u8(off).u8(off >> 8); extra(out, m); }
    }
    private static void extra(Out out, int v) {
        if (v < 15) return;
        for (v -= 15; v >= 255; v -= 255) out.u8(255);
        out.u8(v);
    }
    private static int more(In in, int base, int max) {
        if (base < 15) return base;
        long v = base;
        int b;
        do { v += b = in.u8(); if (v > max) throw In.bad("lz4 length"); } while (b == 255);
        return (int) v;
    }
    public static byte[] decompress(byte[] src, int n) {
        In in = new In(src);
        byte[] d = new byte[n];
        int at = 0;
        while (true) {
            int token = in.u8(), len = more(in, token >> 4, n);
            if (len > n - at || len > in.left()) throw In.bad("lz4 literal");
            System.arraycopy(in.a, in.p, d, at, len);
            in.p += len;
            at += len;
            if (in.left() == 0) break;
            int off = in.u8() | in.u8() << 8, m = more(in, token & 15, n) + 4;
            if (off == 0 || off > at || m > n - at) throw In.bad("lz4 match");
            for (int i = 0; i < m; i++, at++) d[at] = d[at - off];
        }
        if (at != n) throw In.bad("lz4 length");
        return d;
    }
}
