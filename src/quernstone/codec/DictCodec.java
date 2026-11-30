package quernstone.codec;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/** Strings: a distinct-value dictionary with integer codes, and the string lists (plain or FSST) it is built from. */
public final class DictCodec {
    private static final int PLAIN = 0, FSST = 1;
    /** Distinct values in first-seen order and the code of every input; null inputs get code 0. */
    public record Dict(String[] values, long[] codes) { }

    private DictCodec() { }
    /** Null when there are more than maxDistinct values. */
    public static Dict build(Object[] v, int n, int maxDistinct) {
        var map = new HashMap<String, Integer>();
        List<String> vals = new ArrayList<>();
        long[] codes = new long[n];
        for (int i = 0; i < n; i++) {
            if (v[i] == null) continue;
            String s = (String) v[i];
            Integer c = map.get(s);
            if (c == null) {
                if (vals.size() >= maxDistinct) return null;
                map.put(s, c = vals.size());
                vals.add(s);
            }
            codes[i] = c;
        }
        return new Dict(vals.toArray(String[]::new), codes);
    }
    /** Writes n strings (null is written as empty), compressed when that is smaller. */
    public static void encodeStrings(Object[] v, int off, int n, Out out) {
        List<byte[]> raw = new ArrayList<>(n);
        long[] len = new long[n];
        long total = 0;
        for (int i = 0; i < n; i++) {
            byte[] b = v[off + i] == null ? new byte[0] : ((String) v[off + i]).getBytes(StandardCharsets.UTF_8);
            raw.add(b);
            total += len[i] = b.length;
        }
        if (total > Integer.MAX_VALUE / 4) throw new quernstone.type.SqlException("string block above 512 MB");
        if (total > 256) {
            Fsst f = Fsst.train(raw);
            Out t = new Out();
            f.writeTable(t);
            long[] clen = new long[n];
            Out body = new Out((int) total);
            for (int i = 0; i < n; i++) { byte[] c = f.encode(raw.get(i)); clen[i] = c.length; body.bytes(c); }
            if (t.n + body.n < total) {
                out.u8(FSST).bytes(t.a, 0, t.n);
                IntCodec.encode(clen, 0, n, out);
                out.bytes(body.a, 0, body.n);
                return;
            }
        }
        out.u8(PLAIN);
        IntCodec.encode(len, 0, n, out);
        for (byte[] b : raw) out.bytes(b);
    }
    public static void decodeStrings(In in, Object[] dst, int n) {
        int mode = in.u8();
        if (mode != PLAIN && mode != FSST) throw In.bad("string encoding");
        Fsst f = mode == FSST ? Fsst.readTable(in) : null;
        long[] len = new long[n];
        IntCodec.decode(in, len, n);
        for (int i = 0; i < n; i++) {
            if (len[i] < 0 || len[i] > in.left()) throw In.bad("string length");
            if (len[i] == 0) { dst[i] = ""; continue; }
            In s = in.slice((int) len[i]);
            if (f == null) dst[i] = new String(s.a, s.p, s.left(), StandardCharsets.UTF_8);
            else dst[i] = new String(f.decode(s), StandardCharsets.UTF_8);
        }
    }
}
