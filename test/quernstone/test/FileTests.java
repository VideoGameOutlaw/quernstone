package quernstone.test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Random;
import quernstone.file.QstFile;
import quernstone.file.QstWriter;
import quernstone.type.Interval;
import quernstone.type.SqlException;
import quernstone.type.Type;
import quernstone.vec.Batch;
import quernstone.vec.Vec;

final class FileTests {
    static final Type STRUCT = Type.struct(List.of(new Type.Field("a", Type.BIGINT), new Type.Field("b", Type.list(Type.VARCHAR))));
    static final List<Type> TYPES = List.of(Type.BOOLEAN, Type.INTEGER, Type.BIGINT, Type.DOUBLE, Type.decimal(7, 2), Type.decimal(15, 4), Type.decimal(38, 6),
        Type.VARCHAR, Type.DATE, Type.TIMESTAMP, Type.TIMESTAMPTZ, Type.INTERVAL, Type.list(Type.DOUBLE), STRUCT,
        Type.map(Type.VARCHAR, Type.list(Type.BIGINT)), Type.list(STRUCT), Type.NULL);

    static Object random(Random r, Type t, int row) {
        if (r.nextInt(9) == 0) return null;
        return switch (t.kind()) {
            case NULL -> null;
            case BOOLEAN -> r.nextBoolean();
            case INTEGER -> (long) r.nextInt(2000) - 1000;
            case BIGINT -> r.nextInt(20) == 0 ? r.nextLong() : row * 10L;
            case DOUBLE -> r.nextInt(50) == 0 ? -0.0 : r.nextInt(10_000) / 8.0;
            case DECIMAL -> new BigDecimal(new BigInteger(Math.min(120, t.p() * 3), r).mod(BigInteger.TEN.pow(t.p())).multiply(BigInteger.valueOf(r.nextBoolean() ? 1 : -1)), t.s());
            case VARCHAR -> row % 7000 < 3500 ? "tag-" + r.nextInt(30) : CodecTests.random(r, r.nextInt(20));
            case DATE -> 10_000L + r.nextInt(9000);
            case TIMESTAMP, TIMESTAMPTZ -> 1_600_000_000_000_000L + r.nextInt() * 1_000L;
            case INTERVAL -> new Interval(r.nextInt(40), r.nextInt(40), r.nextInt(1_000_000) * 1000L);
            case LIST -> {
                var l = new ArrayList<>();
                for (int k = r.nextInt(4); k > 0; k--) l.add(random(r, t.elem(), row));
                yield l;
            }
            case STRUCT -> {
                var l = new ArrayList<>();
                for (Type.Field f : t.fields()) l.add(random(r, f.type(), row));
                yield l;
            }
            case MAP -> {
                var m = new LinkedHashMap<>();
                for (int k = r.nextInt(3); k > 0; k--) m.put("k" + k, random(r, t.fields().get(1).type(), row));
                yield m;
            }
        };
    }
    /** Batches of uneven sizes, some with a selection vector that skips every second physical row. */
    static List<Batch> batches(Random r, List<Type> types, int rows) {
        List<Batch> out = new ArrayList<>();
        for (int at = 0; at < rows; ) {
            int n = Math.min(rows - at, 1 + r.nextInt(Vec.SIZE / 2));
            boolean sel = r.nextBoolean();
            int step = sel ? 2 : 1;
            Vec[] v = new Vec[types.size()];
            for (int c = 0; c < v.length; c++) {
                v[c] = new Vec(types.get(c), n * step);
                for (int i = 0; i < n * step; i++) v[c].set(i, random(r, types.get(c), at + i / step));
            }
            int[] s = null;
            if (sel) { s = new int[n]; for (int i = 0; i < n; i++) s[i] = i * 2; }
            out.add(new Batch(v, n, s));
            at += n;
        }
        return out;
    }
    static List<List<Object>> rows(List<Batch> bs, int cols) {
        List<List<Object>> r = new ArrayList<>();
        for (Batch b : bs) for (int i = 0; i < b.n; i++) {
            Object[] row = new Object[cols];
            for (int c = 0; c < cols; c++) row[c] = b.cols[c].get(b.row(i));
            r.add(Arrays.asList(row));
        }
        return r;
    }
    static void same(List<List<Object>> want, List<List<Object>> got) {
        T.eq(want.size(), got.size());
        for (int i = 0; i < want.size(); i++) if (!want.get(i).equals(got.get(i))) throw new AssertionError("row " + i + "\nwant " + want.get(i) + "\n got " + got.get(i));
    }
    static List<String> names(int n) { var l = new ArrayList<String>(); for (int i = 0; i < n; i++) l.add("c" + i); return l; }

    static void all() {
        T.test("qst: every type round-trips through groups, blocks and selections", () -> {
            Path dir = Files.createTempDirectory("qst"), p = dir.resolve("t.qst");
            for (int n : new int[] {0, 1, 2047, 2049, 9000}) {
                var bs = batches(new Random(n), TYPES, n);
                QstWriter.write(p, names(TYPES.size()), TYPES, bs);
                try (QstFile f = QstFile.open(p)) {
                    T.eq((long) n, f.rows());
                    T.eq(TYPES, f.types());
                    T.eq(names(TYPES.size()), f.names());
                    same(rows(bs, TYPES.size()), readAll(f));
                    if (n > 0) T.eq(rows(bs, TYPES.size()).get(0).get(5), f.read(0, new int[] {5})[0].cols[0].get(0));
                }
            }
            try (var l = Files.list(dir)) { T.eq(1L, l.count()); }
            clean(dir);
        });
        T.test("qst: 200k rows, zone maps and Bloom filters prune only what is absent", () -> {
            Path dir = Files.createTempDirectory("qst"), p = dir.resolve("t.qst");
            var types = List.of(Type.BIGINT, Type.VARCHAR, Type.decimal(10, 2), Type.DOUBLE);
            List<Batch> bs = new ArrayList<>();
            for (int at = 0; at < 200_000; at += 2000) {
                Vec[] v = {new Vec(types.get(0), 2000), new Vec(types.get(1), 2000), new Vec(types.get(2), 2000), new Vec(types.get(3), 2000)};
                for (int i = 0; i < 2000; i++) {
                    v[0].l[i] = (at + i) * 2L;
                    v[1].o[i] = "name" + (at + i) % 1000;
                    v[2].l[i] = at + i;
                    if (i % 100 == 7) v[3].setNull(i); else v[3].d[i] = at + i;
                }
                bs.add(new Batch(v, 2000));
            }
            QstWriter.write(p, names(4), types, bs);
            try (QstFile f = QstFile.open(p)) {
                T.eq(4, f.groups());
                T.eq(65_536, f.groupRows(0));
                T.eq(65_536L * 2, f.min(1, 0));
                T.eq(65_536L * 4 - 2, f.max(1, 0));
                T.eq("name0", f.min(0, 1));
                T.eq("name999", f.max(0, 1));
                T.eq(new BigDecimal("655.35"), f.max(0, 2));
                T.check(!f.hasNull(0, 0) && f.hasNull(0, 3), "hasNull");
                int odd = 0;
                for (long k = 0; k < 5000; k++) {
                    T.check(f.mightContain(0, 0, k * 2), "bloom lost a key");
                    if (f.mightContain(0, 0, k * 2 + 1)) odd++;
                }
                T.check(odd < 300, "bloom false positives " + odd);
                T.check(f.mightContain(0, 2, new BigDecimal("1.1")) && f.mightContain(0, 2, 3L), "decimal forms");
                T.check(f.mightContain(0, 3, 5.0) && f.mightContain(0, 0, "text"), "unknown forms stay possible");
                Batch b = f.read(2, new int[] {1})[0];
                T.eq(1, b.cols.length);
                T.check(b.cols[0].o[0] == b.cols[0].o[1000], "dictionary strings are shared");
                var threads = new ArrayList<Thread>();
                var errors = new java.util.concurrent.atomic.AtomicInteger();
                var done = new java.util.concurrent.atomic.AtomicInteger();
                for (int t = 0; t < 4; t++) {
                    int g = t;
                    threads.add(Thread.ofVirtual().start(() -> {
                        for (int k = 0; k < 5; k++) if (f.read(g, new int[] {0})[1].cols[0].l[5] != (g * 65_536L + 2048 + 5) * 2) errors.incrementAndGet();
                        done.incrementAndGet();
                    }));
                }
                for (Thread t : threads) t.join();
                T.eq(0, errors.get());
                T.eq(4, done.get());
            }
            T.check(Files.size(p) < 2_500_000, "file size " + Files.size(p));
            clean(dir);
        });
        T.test("qst: zone maps stay unknown for NaN and all-NULL columns", () -> {
            Path dir = Files.createTempDirectory("qst"), p = dir.resolve("t.qst");
            Vec d = new Vec(Type.DOUBLE, 2), n = new Vec(Type.BIGINT, 2);
            d.d[0] = 1; d.d[1] = Double.NaN;
            n.setNull(0); n.setNull(1);
            QstWriter.write(p, names(2), List.of(Type.DOUBLE, Type.BIGINT), List.of(new Batch(new Vec[] {d, n}, 2)));
            try (QstFile f = QstFile.open(p)) {
                T.eq(null, f.max(0, 0));
                T.eq(null, f.min(0, 1));
                T.eq(null, f.read(0, new int[] {1})[0].cols[0].get(0));
            }
            clean(dir);
        });
        T.test("qst: 3000 damaged files are all rejected", () -> {
            Path dir = Files.createTempDirectory("qst"), p = dir.resolve("t.qst"), q = dir.resolve("bad.qst");
            var bs = batches(new Random(5), TYPES, 300);
            QstWriter.write(p, names(TYPES.size()), TYPES, bs);
            var want = rows(bs, TYPES.size());
            Object[] probe = new Object[TYPES.size()];
            for (int c = 0; c < probe.length; c++) for (var row : want) if (row.get(c) != null) probe[c] = row.get(c);
            byte[] good = Files.readAllBytes(p);
            Random r = new Random(6);
            int rejected = 0;
            for (int t = 0; t < 3000; t++) {
                byte[] b = good.clone();
                b[r.nextInt(b.length)] ^= (byte) (1 << r.nextInt(8));
                if (t % 10 == 0) b = Arrays.copyOf(b, r.nextInt(b.length));
                Files.write(q, b);
                try (QstFile f = QstFile.open(q)) {
                    same(want, readAll(f));
                    for (int c = 0; c < TYPES.size(); c++) f.mightContain(0, c, probe[c]);
                } catch (SqlException e) { rejected++; }
            }
            T.check(rejected == 3000, "rejected " + rejected);
            clean(dir);
        });
    }
    static List<List<Object>> readAll(QstFile f) {
        int[] cols = new int[f.names().size()];
        Arrays.setAll(cols, i -> i);
        List<Batch> r = new ArrayList<>();
        for (int g = 0; g < f.groups(); g++) r.addAll(List.of(f.read(g, cols)));
        return rows(r, cols.length);
    }
    static void clean(Path dir) throws java.io.IOException {
        try (var l = Files.list(dir)) { for (Path p : l.toList()) Files.delete(p); }
        Files.delete(dir);
    }
}
