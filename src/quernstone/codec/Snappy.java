package quernstone.codec;

import java.util.Arrays;

/** The Snappy raw format: a length varint, then literals and back-references of up to 64 bytes. */
public final class Snappy {
    private Snappy() { }
    public static byte[] compress(byte[] s) {
        Out out = new Out(s.length / 2 + 32);
        out.uvar(s.length);
        // Offsets are kept within 64 KB, so every copy fits the one- or two-byte forms.
        int[] table = new int[1 << 14];
        Arrays.fill(table, -1);
        int lit = 0, p = 0;
        while (p + 4 <= s.length) {
            int x = (int) Bits.I32.get(s, p), h = x * 0x1e35a7bd >>> 18, c = table[h];
            table[h] = p;
            if (c < 0 || p - c > 65_535 || (int) Bits.I32.get(s, c) != x) { p++; continue; }
            literal(out, s, lit, p - lit);
            int len = 4;
            while (p + len < s.length && s[c + len] == s[p + len]) len++;
            int off = p - c;
            p += len;
            lit = p;
            while (len > 0) {
                int k = len > 64 ? (len < 68 ? 60 : 64) : len;
                if (k >= 4 && k <= 11 && off < 2048) out.u8(1 | k - 4 << 2 | off >> 8 << 5).u8(off);
                else out.u8(2 | k - 1 << 2).u8(off).u8(off >> 8);
                len -= k;
            }
        }
        literal(out, s, lit, s.length - lit);
        return out.done();
    }
    private static void literal(Out out, byte[] s, int at, int n) {
        if (n == 0) return;
        int m = n - 1;
        if (m < 60) out.u8(m << 2);
        else {
            int k = (Bits.width(m) + 7) / 8;
            out.u8(59 + k << 2);
            for (int i = 0; i < k; i++) out.u8(m >> 8 * i);
        }
        out.bytes(s, at, n);
    }
    public static byte[] decompress(byte[] src, int maxLen) {
        In in = new In(src);
        int n = in.len(maxLen), at = 0;
        byte[] d = new byte[n];
        while (in.left() > 0) {
            int tag = in.u8(), len, off;
            switch (tag & 3) {
                case 0 -> {
                    len = tag >> 2;
                    if (len >= 60) {
                        int k = len - 59;
                        len = 0;
                        for (int i = 0; i < k; i++) len |= in.u8() << 8 * i;
                    }
                    len++;
                    if (len <= 0 || len > n - at || len > in.left()) throw In.bad("snappy literal");
                    System.arraycopy(in.a, in.p, d, at, len);
                    in.p += len;
                    at += len;
                    continue;
                }
                case 1 -> { len = (tag >> 2 & 7) + 4; off = tag >> 5 << 8 | in.u8(); }
                case 2 -> { len = (tag >> 2) + 1; off = in.u8() | in.u8() << 8; }
                default -> { len = (tag >> 2) + 1; off = in.i32(); }
            }
            if (off <= 0 || off > at || len > n - at) throw In.bad("snappy copy");
            for (int i = 0; i < len; i++, at++) d[at] = d[at - off];
        }
        if (at != n) throw In.bad("snappy length");
        return d;
    }
}
