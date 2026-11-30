package quernstone.codec;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** A growing little-endian byte buffer. */
public final class Out {
    public byte[] a;
    public int n;

    public Out() { this(256); }
    public Out(int cap) { a = new byte[Math.max(16, cap)]; }
    public void need(int k) { if (a.length - n < k) a = Arrays.copyOf(a, Math.max(Math.addExact(n, k), a.length * 2)); }
    public Out u8(int v) { need(1); a[n++] = (byte) v; return this; }
    public Out i32(int v) { need(4); Bits.I32.set(a, n, v); n += 4; return this; }
    public Out i64(long v) { need(8); Bits.I64.set(a, n, v); n += 8; return this; }
    public Out uvar(long v) {
        need(10);
        while ((v & ~0x7fL) != 0) { a[n++] = (byte) (v | 0x80); v >>>= 7; }
        a[n++] = (byte) v;
        return this;
    }
    public Out svar(long v) { return uvar(v << 1 ^ v >> 63); }
    public Out bytes(byte[] b) { return bytes(b, 0, b.length); }
    public Out bytes(byte[] b, int off, int len) { need(len); System.arraycopy(b, off, a, n, len); n += len; return this; }
    public Out blob(byte[] b) { return uvar(b.length).bytes(b); }
    public Out str(String s) { return blob(s.getBytes(StandardCharsets.UTF_8)); }
    public byte[] done() { return Arrays.copyOf(a, n); }
}
