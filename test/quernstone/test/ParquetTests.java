package quernstone.test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.zip.CRC32;
import quernstone.parquet.ParquetFile;
import quernstone.parquet.ParquetWriter;
import quernstone.parquet.ParquetWriter.Codec;
import quernstone.parquet.ParquetWriter.Encoding;
import quernstone.parquet.ParquetWriter.Options;
import quernstone.type.Interval;
import quernstone.type.SqlException;
import quernstone.type.Type;
import quernstone.vec.Batch;
import quernstone.vec.Vec;

final class ParquetTests {
    static List<List<Object>> readAll(ParquetFile f) {
        int[] cols = new int[f.names().size()];
        Arrays.setAll(cols, i -> i);
        List<Batch> r = new ArrayList<>();
        for (int g = 0; g < f.groups(); g++) r.addAll(List.of(f.read(g, cols)));
        return FileTests.rows(r, cols.length);
    }
    static List<Options> options() {
        List<Options> o = new ArrayList<>();
        for (Codec c : Codec.values()) for (Encoding e : Encoding.values()) for (int v = 1; v <= 2; v++) o.add(new Options(c, e, v, 3000));
        return o;
    }
    static Batch one(Type t, List<?> values) { return new Batch(new Vec[] {Vec.fromBoxed(t, values)}, values.size()); }

    static void all() {
        T.test("parquet: every type under 30 codec, encoding and page settings", () -> {
            Path dir = Files.createTempDirectory("pq"), p = dir.resolve("t.parquet");
            var bs = FileTests.batches(new Random(11), FileTests.TYPES, 7000);
            var want = FileTests.rows(bs, FileTests.TYPES.size());
            for (Options o : options()) {
                ParquetWriter.write(p, FileTests.names(FileTests.TYPES.size()), FileTests.TYPES, bs, o);
                try (ParquetFile f = ParquetFile.open(p)) {
                    T.eq(FileTests.TYPES, f.types());
                    T.eq(3, f.groups());
                    T.eq(1000, f.groupRows(2));
                    FileTests.same(want, readAll(f));
                    FileTests.same(want.subList(3000, 6000).stream().map(r -> r.subList(13, 14)).toList(), FileTests.rows(List.of(f.read(1, new int[] {13})), 1));
                }
            }
            FileTests.clean(dir);
        });
        T.test("parquet: Dremel levels of the published nested-list example", () -> {
            // [[a,b,c],[d,e,f,g]], [[h],[i,j]]: repetition 0 2 2 1 2 2 2 0 1 2, as in the Dremel literature, plus NULL and empty.
            Type t = Type.list(Type.list(Type.VARCHAR));
            var rows = new ArrayList<Object>(List.of(List.of(List.of("a", "b", "c"), List.of("d", "e", "f", "g")), List.of(List.of("h"), List.of("i", "j")), List.of()));
            rows.add(null);
            rows.add(new ArrayList<>(Arrays.asList(null, List.of(), Arrays.asList("k", null))));
            Path dir = Files.createTempDirectory("pq"), p = dir.resolve("t.parquet");
            ParquetWriter.write(p, List.of("v"), List.of(t), List.of(one(t, rows)), new Options(Codec.NONE, Encoding.PLAIN, 2, 100));
            byte[] b = Files.readAllBytes(p);
            // Version 2 pages keep levels uncompressed: expected entries at two bits (repetition) and three bits (definition).
            int[] rep = {0, 2, 2, 1, 2, 2, 2, 0, 1, 2, 0, 0, 0, 1, 1, 2};
            // Ten definition levels of 5 form a run; then empty list, NULL, NULL element, empty inner list, "k", NULL string.
            int[] def = {1, 0, 2, 3, 5, 4};
            T.check(indexOf(b, levels(rep, 2)) > 0, "repetition levels");
            T.check(indexOf(b, concat(new byte[] {10 << 1, 5}, levels(def, 3))) > 0, "definition levels");
            try (ParquetFile f = ParquetFile.open(p)) { T.eq(rows, readAll(f).stream().map(r -> r.get(0)).toList()); }
            FileTests.clean(dir);
        });
        T.test("parquet: statistics are exact bounds", () -> {
            Path dir = Files.createTempDirectory("pq"), p = dir.resolve("t.parquet");
            var types = List.of(Type.BIGINT, Type.VARCHAR, Type.DOUBLE, Type.DATE);
            Vec[] v = {Vec.fromBoxed(types.get(0), Arrays.asList(5L, null, -3L)), Vec.fromBoxed(types.get(1), List.of("pear", "apple", "zoo")),
                Vec.fromBoxed(types.get(2), List.of(-0.0, 2.5, 1.0)), Vec.fromBoxed(types.get(3), List.of(10L, 20L, 15L))};
            ParquetWriter.write(p, FileTests.names(4), types, List.of(new Batch(v, 3)), Options.DEFAULT);
            try (ParquetFile f = ParquetFile.open(p)) {
                T.eq(-3L, f.min(0, 0));
                T.eq(5L, f.max(0, 0));
                T.eq("apple", f.min(0, 1));
                T.eq("zoo", f.max(0, 1));
                T.eq(0.0, f.min(0, 2));
                T.eq(2.5, f.max(0, 2));
                T.eq(20L, f.max(0, 3));
                T.check(f.hasNull(0, 0) && !f.hasNull(0, 1), "hasNull");
            }
            FileTests.clean(dir);
        });
        T.test("parquet: edge shapes and refusals", () -> {
            Path dir = Files.createTempDirectory("pq"), p = dir.resolve("t.parquet");
            ParquetWriter.write(p, List.of("x"), List.of(Type.BIGINT), List.of(), Options.DEFAULT);
            try (ParquetFile f = ParquetFile.open(p)) { T.eq(0L, f.rows()); T.eq(0, f.groups()); }
            List<Object> nulls = new ArrayList<>(java.util.Collections.nCopies(5000, null));
            ParquetWriter.write(p, List.of("x"), List.of(Type.VARCHAR), List.of(one(Type.VARCHAR, nulls)), Options.DEFAULT);
            try (ParquetFile f = ParquetFile.open(p)) { T.eq(5000L, f.rows()); T.eq(null, readAll(f).get(4999).get(0)); }
            T.fails("interval", () -> ParquetWriter.write(p, List.of("x"), List.of(Type.INTERVAL), List.of(one(Type.INTERVAL, List.of(new Interval(-1, 0, 0)))), Options.DEFAULT));
            Files.writeString(p, "not a parquet file at all");
            T.fails("not a Parquet file", () -> ParquetFile.open(p));
            FileTests.clean(dir);
        });
        T.test("parquet: damaged files never escape SqlException", () -> {
            Path dir = Files.createTempDirectory("pq"), p = dir.resolve("t.parquet"), q = dir.resolve("bad.parquet");
            var bs = FileTests.batches(new Random(5), FileTests.TYPES, 200);
            Random r = new Random(6);
            for (Options o : List.of(new Options(Codec.SNAPPY, Encoding.AUTO, 1, 150), new Options(Codec.LZ4_RAW, Encoding.DELTA_STRINGS, 2, 150))) {
                ParquetWriter.write(p, FileTests.names(FileTests.TYPES.size()), FileTests.TYPES, bs, o);
                byte[] good = Files.readAllBytes(p);
                int footer = ByteBuffer.wrap(good, good.length - 8, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
                int rejected = 0;
                for (int t = 0; t < 2500; t++) {
                    byte[] b = good.clone();
                    // Half of the damage goes to the footer, which the format leaves without a checksum.
                    int at = t % 2 == 0 ? r.nextInt(b.length) : b.length - 8 - footer + r.nextInt(footer + 8);
                    b[at] ^= (byte) (1 << r.nextInt(8));
                    if (t % 25 == 0) b = Arrays.copyOf(b, r.nextInt(b.length));
                    Files.write(q, b);
                    try (ParquetFile f = ParquetFile.open(q)) {
                        readAll(f);
                        for (int c = 0; c < f.names().size(); c++) { f.min(0, c); f.max(0, c); f.hasNull(0, c); }
                    } catch (SqlException e) { rejected++; }
                }
                T.check(rejected > 1500, "rejected only " + rejected);
            }
            FileTests.clean(dir);
        });
        T.test("parquet: an independent Python reader decodes the same values", () -> {
            if (!python()) { System.out.println("     python3 not found, skipped"); return; }
            Path dir = Files.createTempDirectory("pq"), p = dir.resolve("t.parquet");
            var types = FileTests.TYPES;
            var bs = FileTests.batches(new Random(21), types, 2000);
            var rows = FileTests.rows(bs, types.size());
            for (Options o : options()) {
                ParquetWriter.write(p, FileTests.names(types.size()), types, bs, o);
                Process proc = new ProcessBuilder("python3", "-I", "tools/parquet_check.py", p.toString()).redirectErrorStream(true).start();
                String out = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                T.check(proc.waitFor() == 0, o + "\n" + out);
                for (int c : new int[] {0, 1, 2, 3, 4, 5, 7, 8, 9, 10}) {
                    CRC32 crc = new CRC32();
                    int n = 0;
                    for (var row : rows) {
                        Object v = row.get(c);
                        if (v == null) continue;
                        n++;
                        crc.update(switch (v) {
                            case Boolean x -> le(x ? 1 : 0);
                            case Long x -> le(x);
                            case Double x -> le(Double.doubleToRawLongBits(x));
                            case java.math.BigDecimal x -> le(x.unscaledValue().longValueExact());
                            default -> ((String) v).getBytes(StandardCharsets.UTF_8);
                        });
                    }
                    T.check(out.contains("c" + c + " 2000 " + n + " " + crc.getValue() + "\n"), o + " column " + c + "\n" + out);
                }
            }
            FileTests.clean(dir);
        });
    }
    private static boolean python() {
        try { return new ProcessBuilder("python3", "--version").redirectErrorStream(true).start().waitFor() == 0; } catch (Exception e) { return false; }
    }
    private static byte[] le(long v) { return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array(); }
    /** One bit-packed run, built bit by bit. */
    private static byte[] levels(int[] v, int w) {
        int groups = (v.length + 7) / 8;
        byte[] r = new byte[1 + groups * w];
        r[0] = (byte) (groups << 1 | 1);
        for (int i = 0; i < v.length; i++) for (int b = 0; b < w; b++) if ((v[i] >> b & 1) != 0) r[1 + (i * w + b) / 8] |= (byte) (1 << (i * w + b) % 8);
        return r;
    }
    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }
    private static int indexOf(byte[] a, byte[] x) {
        for (int i = 0; i + x.length <= a.length; i++) if (Arrays.equals(a, i, i + x.length, x, 0, x.length)) return i;
        return -1;
    }
}
