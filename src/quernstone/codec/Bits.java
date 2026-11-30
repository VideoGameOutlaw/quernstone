package quernstone.codec;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;

/** Least-significant-bit-first packing, the order Parquet also uses. */
public final class Bits {
    static final VarHandle I32 = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    static final VarHandle I64 = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    private Bits() { }
    public static int width(long unsignedMax) { return 64 - Long.numberOfLeadingZeros(unsignedMax); }
    public static int packedSize(int n, int w) { return Math.toIntExact(((long) n * w + 7) / 8); }

    /** Packs v[off..off+n) minus base at w bits each. */
    public static void pack(long[] v, int off, int n, long base, int w, Out out) {
        if (w == 0) return;
        out.need(packedSize(n, w) + 8);
        long mask = w == 64 ? -1 : (1L << w) - 1, acc = 0;
        int fill = 0;
        byte[] a = out.a;
        int p = out.n;
        for (int i = 0; i < n; i++) {
            long x = v[off + i] - base & mask;
            acc |= x << fill;
            fill += w;
            if (fill >= 64) {
                I64.set(a, p, acc);
                p += 8;
                fill -= 64;
                acc = fill == 0 ? 0 : x >>> w - fill;
            }
        }
        for (; fill > 0; fill -= 8, acc >>>= 8) a[p++] = (byte) acc;
        out.n = p;
    }
    public static void unpack(In in, long[] dst, int off, int n, long base, int w) {
        if (w == 0) { java.util.Arrays.fill(dst, off, off + n, base); return; }
        int size = packedSize(n, w);
        if (size > in.left()) throw In.bad("packed run too short");
        byte[] a = in.a;
        int start = in.p, limit = start + size;
        long mask = w == 64 ? -1 : (1L << w) - 1;
        long bit = 0;
        int i = 0;
        if (w <= 56) {
            for (; i < n; i++, bit += w) {
                int at = start + (int) (bit >>> 3);
                if (at + 8 > a.length) break;
                dst[off + i] = ((long) I64.get(a, at) >>> (bit & 7) & mask) + base;
            }
        }
        for (; i < n; i++, bit += w) {
            int at = start + (int) (bit >>> 3), sh = (int) (bit & 7);
            long x = 0;
            for (int k = 0; k < 8 && at + k < limit; k++) x |= (a[at + k] & 255L) << 8 * k;
            x >>>= sh;
            if (sh + w > 64 && at + 8 < limit) x |= (a[at + 8] & 255L) << 64 - sh;
            dst[off + i] = (x & mask) + base;
        }
        in.p = limit;
    }
}
