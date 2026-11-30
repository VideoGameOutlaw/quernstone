package quernstone.codec;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/**
 * A static symbol table in the style of FSST: up to 255 byte strings of 1..8 bytes become one-byte codes and 255
 * escapes a literal byte. Training starts empty and, five times over, encodes a sample with the current table, counts
 * symbols and adjacent pairs, and keeps the candidates with the largest (count * length).
 */
public final class Fsst {
    private static final int ESC = 255, SAMPLE = 6_144;
    private final byte[][] sym;
    /** Candidate codes by first byte, longest first. */
    private final int[][] byFirst = new int[256][];

    private Fsst(List<byte[]> symbols) {
        sym = symbols.toArray(byte[][]::new);
        List<List<Integer>> lists = new ArrayList<>();
        for (int i = 0; i < 256; i++) lists.add(new ArrayList<>());
        for (int i = 0; i < sym.length; i++) lists.get(sym[i][0] & 255).add(i);
        for (int i = 0; i < 256; i++) {
            lists.get(i).sort((x, y) -> sym[y].length - sym[x].length);
            byFirst[i] = lists.get(i).stream().mapToInt(Integer::intValue).toArray();
        }
    }
    private int match(byte[] s, int p) {
        next:
        for (int c : byFirst[s[p] & 255]) {
            byte[] y = sym[c];
            if (y.length > s.length - p) continue;
            for (int k = 1; k < y.length; k++) if (y[k] != s[p + k]) continue next;
            return c;
        }
        return -1;
    }
    public static Fsst train(List<byte[]> strings) {
        List<byte[]> sample = new ArrayList<>();
        int total = 0, step = Math.max(1, strings.size() / 512);
        for (int i = 0; i < strings.size() && total < SAMPLE; i += step) {
            byte[] s = strings.get(i);
            if (s.length > 1024) s = java.util.Arrays.copyOf(s, 1024);
            sample.add(s);
            total += s.length;
        }
        Fsst t = new Fsst(List.of());
        for (int round = 0; round < 5; round++) {
            var count = new HashMap<String, Integer>();
            for (byte[] s : sample) {
                int prev = -1, prevLen = 0;
                for (int p = 0; p < s.length; ) {
                    int c = t.match(s, p), len = c < 0 ? 1 : t.sym[c].length;
                    count.merge(latin(s, p, len), 1, Integer::sum);
                    if (prev >= 0 && prevLen + len <= 8) count.merge(latin(s, prev, prevLen + len), 1, Integer::sum);
                    prev = p; prevLen = len;
                    p += len;
                }
            }
            t = new Fsst(count.entrySet().stream()
                .filter(e -> e.getValue() > 1)
                .sorted((x, y) -> {
                    int g = Integer.compare(y.getValue() * y.getKey().length(), x.getValue() * x.getKey().length());
                    return g != 0 ? g : x.getKey().compareTo(y.getKey());
                })
                .limit(ESC).map(e -> e.getKey().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)).toList());
        }
        return t;
    }
    private static String latin(byte[] s, int p, int len) { return new String(s, p, len, java.nio.charset.StandardCharsets.ISO_8859_1); }

    public byte[] encode(byte[] s) {
        Out out = new Out(s.length + 8);
        for (int p = 0; p < s.length; ) {
            int c = match(s, p);
            if (c < 0) out.u8(ESC).u8(s[p++]);
            else { out.u8(c); p += sym[c].length; }
        }
        return out.done();
    }
    public byte[] decode(In in) {
        Out out = new Out(in.left() * 3);
        while (in.left() > 0) {
            int c = in.u8();
            if (c == ESC) out.u8(in.u8());
            else if (c < sym.length) out.bytes(sym[c]);
            else throw In.bad("string symbol");
        }
        return out.done();
    }
    public void writeTable(Out out) {
        out.u8(sym.length);
        for (byte[] s : sym) out.u8(s.length).bytes(s);
    }
    public static Fsst readTable(In in) {
        int n = in.u8();
        List<byte[]> l = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int k = in.u8();
            if (k < 1 || k > 8) throw In.bad("symbol length");
            l.add(in.bytes(k));
        }
        return new Fsst(l);
    }
}
