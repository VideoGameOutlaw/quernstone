package quernstone.codec;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import quernstone.type.SqlException;

/** A bounded little-endian reader; every overrun is a SqlException. */
public final class In {
    public final byte[] a;
    public int p;
    public final int end;

    public In(byte[] a) { this(a, 0, a.length); }
    public In(byte[] a, int off, int len) {
        if (off < 0 || len < 0 || off > a.length - len) throw bad("range outside the buffer");
        this.a = a; p = off; end = off + len;
    }
    public static SqlException bad(String why) { return new SqlException("corrupt data: " + why); }
    public int left() { return end - p; }
    private int take(int k) {
        if (k < 0 || k > end - p) throw bad("unexpected end");
        int r = p; p += k; return r;
    }
    public int u8() { return a[take(1)] & 255; }
    public int i32() { return (int) Bits.I32.get(a, take(4)); }
    public long i64() { return (long) Bits.I64.get(a, take(8)); }
    public long uvar() {
        long r = 0;
        for (int s = 0; s < 64; s += 7) {
            int b = u8();
            r |= (long) (b & 127) << s;
            if (b < 128) return r;
        }
        throw bad("varint too long");
    }
    public long svar() { long v = uvar(); return v >>> 1 ^ -(v & 1); }
    /** A varint that must lie in 0..max. */
    public int len(int max) {
        long v = uvar();
        if (v < 0 || v > max) throw bad("length " + v + " above " + max);
        return (int) v;
    }
    /** A length of bytes still held by this reader. */
    public int size() { return len(left()); }
    public byte[] bytes(int k) { int s = take(k); return Arrays.copyOfRange(a, s, s + k); }
    public byte[] blob() { return bytes(size()); }
    public String str() { int k = size(), s = take(k); return new String(a, s, k, StandardCharsets.UTF_8); }
    public In slice(int k) { int s = take(k); return new In(a, s, k); }
}
