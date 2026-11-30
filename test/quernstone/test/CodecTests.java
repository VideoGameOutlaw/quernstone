package quernstone.test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.function.UnaryOperator;
import quernstone.codec.*;
import quernstone.type.SqlException;

final class CodecTests {
    static byte[] hex(String s) { return java.util.HexFormat.of().parseHex(s.replace(" ", "")); }

    static void all() {
        T.test("codec: bit packing matches a bit-by-bit model at every width", () -> {
            Random r = new Random(1);
            for (int w = 0; w <= 64; w++) for (int n : new int[] {1, 7, 8, 63, 200}) {
                long mask = w == 64 ? -1 : (1L << w) - 1, base = r.nextLong();
                long[] v = new long[n];
                byte[] model = new byte[Bits.packedSize(n, w)];
                for (int i = 0; i < n; i++) {
                    long x = r.nextLong() & mask;
                    v[i] = x + base;
                    for (int b = 0; b < w; b++) if ((x >>> b & 1) != 0) model[(i * w + b) / 8] |= (byte) (1 << (i * w + b) % 8);
                }
                Out o = new Out();
                Bits.pack(v, 0, n, base, w, o);
                T.check(Arrays.equals(model, o.done()), "width " + w + " n " + n);
                long[] d = new long[n];
                Bits.unpack(new In(o.done()), d, 0, n, base, w);
                T.check(Arrays.equals(v, d), "unpack width " + w);
            }
        });
        T.test("codec: integers round-trip and pick the expected form", () -> {
            Random r = new Random(2);
            for (int t = 0; t < 2000; t++) {
                int n = 1 + r.nextInt(3000), kind = t % 6;
                long[] v = new long[n];
                for (int i = 0; i < n; i++) v[i] = switch (kind) {
                    case 0 -> 42;
                    case 1 -> i / 97 * 1_000_003L;
                    case 2 -> 1_000_000_000L + i * 7L + r.nextInt(3);
                    case 3 -> -500 + r.nextInt(1000);
                    case 4 -> r.nextLong();
                    default -> r.nextInt(50) == 0 ? (r.nextBoolean() ? Long.MIN_VALUE : Long.MAX_VALUE) : i;
                };
                Out o = new Out();
                IntCodec.encode(v, 0, n, o);
                long[] d = new long[n];
                In in = new In(o.done());
                IntCodec.decode(in, d, n);
                T.check(Arrays.equals(v, d) && in.left() == 0, "kind " + kind);
                if (n > 1000 && kind < 4) T.eq(kind == 0 ? 0 : kind == 1 ? 1 : kind == 2 ? 3 : 2, (int) o.a[0]);
                if (n == 2048 && kind == 0) T.check(o.n <= 3, "constant size");
            }
        });
        T.test("codec: doubles round-trip bit for bit; decimals shrink", () -> {
            Random r = new Random(3);
            for (int t = 0; t < 300; t++) {
                int n = 1 + r.nextInt(2500), kind = t % 4;
                double[] v = new double[n];
                for (int i = 0; i < n; i++) v[i] = switch (kind) {
                    case 0 -> r.nextInt(100_000) / 100.0;
                    case 1 -> Double.longBitsToDouble(r.nextLong());
                    case 2 -> r.nextInt(9) == 0 ? new double[] {-0.0, Double.NaN, 1 / 0.0, -1 / 0.0, Double.MIN_VALUE}[r.nextInt(5)] : r.nextInt(1000) * 0.5;
                    default -> r.nextGaussian();
                };
                Out o = new Out();
                AlpCodec.encode(v, 0, n, o);
                double[] d = new double[n];
                AlpCodec.decode(new In(o.done()), d, n);
                for (int i = 0; i < n; i++) T.eq(Double.doubleToRawLongBits(v[i]), Double.doubleToRawLongBits(d[i]));
                if (kind == 0 && n > 1000) T.check(o.n < n * 2.6, "two-decimal prices took " + o.n + " bytes for " + n);
            }
        });
        T.test("codec: strings round-trip through the symbol table; URLs shrink", () -> {
            Random r = new Random(4);
            for (int t = 0; t < 60; t++) {
                int n = 1 + r.nextInt(1500);
                Object[] v = new Object[n];
                for (int i = 0; i < n; i++) v[i] = switch (t % 4) {
                    case 0 -> "https://example.org/catalogue/item?id=" + r.nextInt(100_000);
                    case 1 -> random(r, r.nextInt(40));
                    case 2 -> i % 5 == 0 ? "" : "grüße-" + r.nextInt(9) + "-\uD83C\uDF3E";
                    default -> "a".repeat(r.nextInt(300));
                };
                Out o = new Out();
                DictCodec.encodeStrings(v, 0, n, o);
                Object[] d = new Object[n];
                In in = new In(o.done());
                DictCodec.decodeStrings(in, d, n);
                T.check(Arrays.equals(v, d) && in.left() == 0, "kind " + t % 4);
                if (t % 4 == 0 && n > 500) T.check(o.n < n * 20, "URLs took " + o.n / n + " bytes each");
            }
        });
        T.test("codec: dictionary codes follow first appearance", () -> {
            var d = DictCodec.build(new Object[] {"b", "a", null, "b", "c"}, 5, 3);
            T.eq(List.of("b", "a", "c"), List.of(d.values()));
            T.eq(List.of(0L, 1L, 0L, 0L, 2L), Arrays.stream(d.codes()).boxed().toList());
            T.eq(null, DictCodec.build(new Object[] {"x", "y"}, 2, 1));
        });
        T.test("codec: hand-made Snappy streams", () -> {
            T.eq("abcabcabcabc", text(Snappy.decompress(hex("0c 08 616263 22 0300"), 100)));
            // One-byte-offset copy: length 4 + 0, offset 1.
            T.eq("aaaaa", text(Snappy.decompress(hex("05 00 61 01 01"), 100)));
            // Four-byte-offset copy of length 4.
            T.eq("wxyzwxyz", text(Snappy.decompress(hex("08 0c 7778797a 0f 04000000"), 100)));
            // A literal whose length needs an extra byte (60 + 1 = 61 bytes).
            byte[] lit = new byte[64];
            lit[0] = 61; lit[1] = (byte) (60 << 2); lit[2] = 60;
            Arrays.fill(lit, 3, 64, (byte) 'q');
            T.eq("q".repeat(61), text(Snappy.decompress(lit, 100)));
            T.fails("snappy copy", () -> Snappy.decompress(hex("05 00 61 01 02"), 100));
            T.fails("snappy literal", () -> Snappy.decompress(hex("02 08 616263"), 100));
            T.eq("[3, 8, 97, 98, 99]", Arrays.toString(Snappy.compress("abc".getBytes())));
        });
        T.test("codec: hand-made LZ4 blocks", () -> {
            // 1 literal, match of 4 + 5 at offset 1, then 5 literals.
            T.eq("a".repeat(10) + "bcdef", text(Lz4.decompress(hex("15 61 0100 50 6263646566"), 15)));
            // Extended literal length: 15 + 5.
            T.eq("z".repeat(20), text(Lz4.decompress(hex("f0 05" + "7a".repeat(20)), 20)));
            T.fails("lz4 match", () -> Lz4.decompress(hex("15 61 0200 50 6263646566"), 15));
            T.fails("corrupt", () -> Lz4.decompress(hex("50 6162"), 5));
        });
        T.test("codec: Snappy and LZ4 round-trip and compress", () -> {
            Random r = new Random(5);
            for (int t = 0; t < 400; t++) {
                byte[] b = new byte[r.nextInt(t % 20 == 0 ? 200_000 : 3000)];
                if (t % 3 == 0) r.nextBytes(b);
                else for (int i = 0; i < b.length; i++) b[i] = i > 40 && r.nextInt(12) != 0 ? b[i - 1 - r.nextInt(t % 3 == 1 ? 1 : 40)] : (byte) r.nextInt(4);
                byte[] s = Snappy.compress(b), l = Lz4.compress(b);
                T.check(Arrays.equals(b, Snappy.decompress(s, b.length)), "snappy");
                T.check(Arrays.equals(b, Lz4.decompress(l, b.length)), "lz4");
                if (t % 3 == 1 && b.length > 1000) T.check(s.length < b.length / 2 && l.length < b.length / 2, "runs did not shrink");
            }
        });
        T.test("codec: corrupted streams raise SqlException and nothing else", () -> {
            Random r = new Random(6);
            byte[] text = "the quick brown fox jumps over the lazy dog and the quick brown cat ".repeat(20).getBytes();
            fuzz(r, Snappy.compress(text), b -> Snappy.decompress(b, 10_000));
            fuzz(r, Lz4.compress(text), b -> Lz4.decompress(b, text.length));
            for (int k = 0; k < 4; k++) {
                long[] v = new long[500];
                for (int i = 0; i < 500; i++) v[i] = switch (k) { case 0 -> 5; case 1 -> i / 50; case 2 -> i * 3L; default -> r.nextInt(99); };
                Out o = new Out();
                IntCodec.encode(v, 0, 500, o);
                fuzz(r, o.done(), b -> { IntCodec.decode(new In(b), new long[500], 500); return b; });
            }
            double[] d = new double[500];
            for (int i = 0; i < 500; i++) d[i] = i % 50 == 0 ? Math.PI * i : i / 10.0;
            Out o = new Out();
            AlpCodec.encode(d, 0, 500, o);
            fuzz(r, o.done(), b -> { AlpCodec.decode(new In(b), new double[500], 500); return b; });
            Object[] s = new Object[500];
            for (int i = 0; i < 500; i++) s[i] = "prefix/shared/" + i;
            Out p = new Out();
            DictCodec.encodeStrings(s, 0, 500, p);
            fuzz(r, p.done(), b -> { DictCodec.decodeStrings(new In(b), new Object[500], 500); return b; });
        });
        T.test("codec: Bloom filter has no false negatives and few false positives", () -> {
            Bloom b = Bloom.sized(50_000);
            for (long i = 0; i < 50_000; i++) b.add(Hash.ofLong(i));
            int wrong = 0;
            for (long i = 0; i < 50_000; i++) T.check(b.mightContain(Hash.ofLong(i)), "lost key");
            for (long i = 1_000_000; i < 1_100_000; i++) if (b.mightContain(Hash.ofLong(i))) wrong++;
            T.check(wrong < 2500, "false positives " + wrong + " of 100000");
        });
        T.test("codec: equal values hash alike", () -> {
            T.eq(Hash.ofDouble(0.0), Hash.ofDouble(-0.0));
            T.eq(Hash.ofObject(new BigDecimal("1.50")), Hash.ofObject(new BigDecimal("1.5")));
            T.eq(Hash.ofObject(new BigDecimal("0.00")), Hash.ofObject(BigDecimal.ZERO));
            T.eq(Hash.ofObject(7L), Hash.ofLong(7));
            var seen = new java.util.HashSet<Long>();
            for (int i = 0; i < 100_000; i++) seen.add(Hash.ofString("k" + i));
            T.eq(100_000, seen.size());
        });
    }
    static String random(Random r, int n) {
        var sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append((char) (32 + r.nextInt(400)));
        return sb.toString();
    }
    private static String text(byte[] b) { return new String(b, StandardCharsets.UTF_8); }
    /** Flips bits, truncates and overwrites; a wrong result is allowed, any exception but SqlException is not. */
    private static void fuzz(Random r, byte[] good, UnaryOperator<byte[]> f) {
        for (int t = 0; t < 4000; t++) {
            byte[] b = good.clone();
            int k = 1 + r.nextInt(3);
            for (int i = 0; i < k; i++) if (r.nextBoolean()) b[r.nextInt(b.length)] ^= (byte) (1 << r.nextInt(8)); else b[r.nextInt(b.length)] = (byte) r.nextInt();
            if (r.nextInt(8) == 0) b = Arrays.copyOf(b, r.nextInt(b.length));
            try { f.apply(b); } catch (SqlException expected) { /* this is the contract */ }
        }
    }
}
