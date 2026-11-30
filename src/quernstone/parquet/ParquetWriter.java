package quernstone.parquet;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.zip.CRC32;
import quernstone.codec.Bits;
import quernstone.codec.Lz4;
import quernstone.codec.Out;
import quernstone.codec.Snappy;
import quernstone.type.Interval;
import quernstone.type.SqlException;
import quernstone.type.Type;
import quernstone.vec.Batch;
import quernstone.vec.Vec;

/** Writes Apache Parquet files. */
public final class ParquetWriter {
    public enum Codec {
        NONE(0), SNAPPY(1), LZ4_RAW(7);
        final int id;
        Codec(int id) { this.id = id; }
    }
    /** AUTO picks a dictionary when values repeat, else a delta encoding for integers and strings. DELTA_STRINGS is DELTA_BYTE_ARRAY. */
    public enum Encoding { AUTO, PLAIN, DICT, DELTA, DELTA_STRINGS }
    public record Options(Codec codec, Encoding encoding, int pageVersion, int groupRows) {
        public static final Options DEFAULT = new Options(Codec.SNAPPY, Encoding.AUTO, 1, 122_880);
        public Options {
            if (pageVersion != 1 && pageVersion != 2) throw new SqlException("Parquet data page version must be 1 or 2");
            if (groupRows < 1) throw new SqlException("row group size must be positive");
        }
    }
    static final byte[] MAGIC = {'P', 'A', 'R', '1'};
    private static final int PAGE = 20_000;

    private final FileChannel ch;
    private final Options opt;
    private long at;

    private ParquetWriter(FileChannel ch, Options opt) { this.ch = ch; this.opt = opt; }

    public static void write(Path p, List<String> names, List<Type> types, List<Batch> batches, Options opt) {
        Path tmp = p.resolveSibling(p.getFileName() + ".tmp-" + UUID.randomUUID());
        try {
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                new ParquetWriter(ch, opt).run(names, types, batches);
                ch.force(true);
            }
            Files.move(tmp, p, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new SqlException("cannot write " + p + ": " + e.getMessage(), e);
        } finally {
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) { /* a stray temporary file is harmless */ }
        }
    }
    private void put(byte[] b) throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(b);
        while (buf.hasRemaining()) at += ch.write(buf);
    }
    private void run(List<String> names, List<Type> types, List<Batch> batches) throws IOException {
        if (names.isEmpty()) throw new SqlException("Parquet needs at least one column");
        List<Node> roots = new ArrayList<>(), leaves = new ArrayList<>();
        List<Object> schema = new ArrayList<>();
        schema.add(new Thrift.Struct().put(4, "schema").put(5, names.size()));
        for (int c = 0; c < names.size(); c++) {
            Node n = Node.of(names.get(c), types.get(c), true, 0, 0, List.of());
            roots.add(n);
            n.leaves(leaves);
            n.write(schema);
        }
        put(MAGIC);
        long rows = 0;
        List<Object> groups = new ArrayList<>();
        Dremel.Leaf[] cols = null;
        int n = 0;
        for (Batch b : batches) {
            for (int i = 0; i < b.n; i++) {
                if (cols == null) cols = leaves.stream().map(Dremel.Leaf::new).toArray(Dremel.Leaf[]::new);
                int row = b.row(i);
                for (int c = 0; c < roots.size(); c++) {
                    Node root = roots.get(c);
                    Vec v = b.cols[c];
                    if (!Dremel.flat(root)) Dremel.shred(root, v.get(row), 0, 0, cols);
                    else if (v.isNull(row)) cols[root.leaf].level(0, 0);
                    else { cols[root.leaf].level(0, 1); cols[root.leaf].value(v, row); }
                }
                rows++;
                if (++n == opt.groupRows) { groups.add(group(cols, n)); cols = null; n = 0; }
            }
        }
        if (n > 0) groups.add(group(cols, n));
        List<Object> orders = new ArrayList<>();
        for (int i = 0; i < leaves.size(); i++) orders.add(new Thrift.Struct().put(1, new Thrift.Struct()));
        Out f = new Out();
        Thrift.write(f, new Thrift.Struct().put(1, 2).put(2, schema).put(3, rows).put(4, groups).put(6, "quernstone").put(7, orders));
        f.i32(f.n).bytes(MAGIC);
        put(f.done());
    }
    private Thrift.Struct group(Dremel.Leaf[] cols, int rows) throws IOException {
        List<Object> chunks = new ArrayList<>();
        long size = 0;
        for (Dremel.Leaf l : cols) {
            Thrift.Struct meta = chunk(l, rows);
            size += meta.i64(6);
            chunks.add(new Thrift.Struct().put(2, 0L).put(3, meta));
        }
        return new Thrift.Struct().put(1, chunks).put(2, size).put(3, (long) rows);
    }

    /** Physical values: exactly one of the arrays is set. */
    record Raw(long[] l, double[] d, byte[][] b) {
        Object key(int i) { return l != null ? (Object) l[i] : d != null ? (Object) Double.doubleToRawLongBits(d[i]) : new String(b[i], StandardCharsets.ISO_8859_1); }
        Raw take(int[] idx) {
            long[] ll = l == null ? null : new long[idx.length];
            double[] dd = d == null ? null : new double[idx.length];
            byte[][] bb = b == null ? null : new byte[idx.length][];
            for (int i = 0; i < idx.length; i++) {
                if (l != null) ll[i] = l[idx[i]]; else if (d != null) dd[i] = d[idx[i]]; else bb[i] = b[idx[i]];
            }
            return new Raw(ll, dd, bb);
        }
        Raw range(int from, int to) {
            return new Raw(l == null ? null : Arrays.copyOfRange(l, from, to), d == null ? null : Arrays.copyOfRange(d, from, to), b == null ? null : Arrays.copyOfRange(b, from, to));
        }
    }
    private static Raw raw(Dremel.Leaf c) {
        Node n = c.node;
        if (n.physical == Node.P_DOUBLE) return new Raw(null, c.vals.d, null);
        if (n.physical <= Node.P_INT64) return new Raw(n.type.kind() == Type.Kind.NULL ? new long[0] : c.vals.l, null, null);
        byte[][] b = new byte[c.count][];
        for (int i = 0; i < c.count; i++) b[i] = switch (n.type.kind()) {
            case VARCHAR -> ((String) c.vals.o[i]).getBytes(StandardCharsets.UTF_8);
            case DECIMAL -> fixed16((BigInteger) c.vals.o[i]);
            default -> interval((Interval) c.vals.o[i]);
        };
        return new Raw(null, null, b);
    }
    private static byte[] fixed16(BigInteger x) {
        byte[] s = x.toByteArray(), r = new byte[16];
        if (s.length > 16) throw new SqlException("decimal does not fit 128 bits");
        if (x.signum() < 0) Arrays.fill(r, (byte) -1);
        System.arraycopy(s, 0, r, 16 - s.length, s.length);
        return r;
    }
    private static byte[] interval(Interval v) {
        long ms = v.micros() / 1000;
        if (v.micros() % 1000 != 0 || v.months() < 0 || v.days() < 0 || ms < 0 || ms > 0xffffffffL)
            throw new SqlException("Parquet cannot hold the interval " + v + ": it needs non-negative whole milliseconds");
        return ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putInt(v.months()).putInt(v.days()).putInt((int) ms).array();
    }
    private static void plain(Raw r, int n, Node node, Out out) {
        for (int i = 0; i < n; i++) switch (node.physical) {
            case Node.P_INT32 -> out.i32((int) r.l[i]);
            case Node.P_INT64 -> out.i64(r.l[i]);
            case Node.P_DOUBLE -> out.i64(Double.doubleToRawLongBits(r.d[i]));
            case Node.P_BYTES -> out.i32(r.b[i].length).bytes(r.b[i]);
            case Node.P_FIXED -> out.bytes(r.b[i]);
            default -> { Bits.pack(r.l, 0, n, 0, 1, out); return; }
        }
    }
    private int encode(Raw r, int n, Node node, Out out) {
        boolean ints = node.physical == Node.P_INT32 || node.physical == Node.P_INT64, bytes = node.physical == Node.P_BYTES;
        if (opt.encoding == Encoding.PLAIN || !ints && !bytes) { plain(r, n, node, out); return Encodings.PLAIN; }
        if (ints) { Encodings.deltaBinary(r.l, n, out); return Encodings.DELTA_BINARY; }
        if (opt.encoding == Encoding.DELTA_STRINGS) { Encodings.deltaBytes(r.b, n, out); return Encodings.DELTA_BYTES; }
        Encodings.deltaLength(r.b, n, out);
        return Encodings.DELTA_LENGTH;
    }
    private byte[] compress(byte[] b) {
        return switch (opt.codec) { case NONE -> b; case SNAPPY -> Snappy.compress(b); case LZ4_RAW -> Lz4.compress(b); };
    }
    /** Writes header and body; returns the uncompressed size including the header. */
    private long page(Thrift.Struct h, int plainSize, byte[] body) throws IOException {
        CRC32 c = new CRC32();
        c.update(body);
        Out o = new Out();
        Thrift.write(o, h.put(2, plainSize).put(3, body.length).put(4, (int) c.getValue()));
        put(o.done());
        put(body);
        return o.n + plainSize;
    }
    private Thrift.Struct chunk(Dremel.Leaf c, int rows) throws IOException {
        Node node = c.node;
        Raw raw = raw(c);
        long start = at, size = 0, dictAt = -1;
        long[] codes = null;
        int width = 0;
        boolean mayDict = (opt.encoding == Encoding.AUTO || opt.encoding == Encoding.DICT) && node.physical != Node.P_BOOL && c.count > 0;
        if (mayDict) {
            var map = new HashMap<Object, Integer>();
            List<Integer> first = new ArrayList<>();
            codes = new long[c.count];
            int limit = opt.encoding == Encoding.DICT ? Integer.MAX_VALUE : Math.max(1, c.count / 2);
            for (int i = 0; i < c.count; i++) {
                Object key = raw.key(i);
                Integer k = map.get(key);
                if (k == null) {
                    if (first.size() >= limit) { codes = null; break; }
                    map.put(key, k = first.size());
                    first.add(i);
                }
                codes[i] = k;
            }
            if (codes != null) {
                Out o = new Out();
                plain(raw.take(first.stream().mapToInt(Integer::intValue).toArray()), first.size(), node, o);
                byte[] body = o.done();
                dictAt = at;
                size += page(new Thrift.Struct().put(1, 2).put(7, new Thrift.Struct().put(1, first.size()).put(2, Encodings.PLAIN)), body.length, compress(body));
                width = Math.max(1, Bits.width(first.size() - 1));
            }
        }
        long dataAt = at;
        int enc = Encodings.PLAIN;
        for (int s = 0, v = 0; s < c.n; ) {
            int e = Math.min(c.n, s + PAGE);
            while (e < c.n && c.rep[e] != 0) e++;
            int vals = 0, pageRows = 0;
            for (int i = s; i < e; i++) { if (c.def[i] == node.def) vals++; if (c.rep[i] == 0) pageRows++; }
            Out body = new Out();
            if (codes != null) {
                body.u8(width);
                Encodings.hybrid(Arrays.copyOfRange(codes, v, v + vals), vals, width, body);
                enc = Encodings.RLE_DICT;
            } else enc = encode(raw.range(v, v + vals), vals, node, body);
            Out reps = levels(c.rep, s, e, node.rep), defs = levels(c.def, s, e, node.def);
            Thrift.Struct h = new Thrift.Struct();
            if (opt.pageVersion == 1) {
                Out all = new Out();
                if (node.rep > 0) all.i32(reps.n).bytes(reps.a, 0, reps.n);
                if (node.def > 0) all.i32(defs.n).bytes(defs.a, 0, defs.n);
                all.bytes(body.a, 0, body.n);
                h.put(1, 0).put(5, new Thrift.Struct().put(1, e - s).put(2, enc).put(3, Encodings.RLE).put(4, Encodings.RLE));
                size += page(h, all.n, compress(all.done()));
            } else {
                byte[] comp = compress(body.done());
                Out all = new Out();
                all.bytes(reps.a, 0, reps.n).bytes(defs.a, 0, defs.n).bytes(comp);
                h.put(1, 3).put(8, new Thrift.Struct().put(1, e - s).put(2, e - s - vals).put(3, pageRows).put(4, enc)
                    .put(5, defs.n).put(6, reps.n).put(7, opt.codec != Codec.NONE));
                size += page(h, reps.n + defs.n + body.n, all.done());
            }
            s = e;
            v += vals;
        }
        List<Object> encs = new ArrayList<>(List.of(Encodings.RLE, enc));
        if (dictAt >= 0) encs.add(Encodings.PLAIN);
        return new Thrift.Struct().put(1, node.physical).put(2, encs).put(3, new ArrayList<Object>(node.path)).put(4, opt.codec.id)
            .put(5, (long) c.n).put(6, size).put(7, at - start).put(9, dataAt).put(11, dictAt < 0 ? null : (Object) dictAt).put(12, stats(c, raw));
    }
    private static Out levels(int[] v, int s, int e, int max) {
        Out o = new Out();
        if (max == 0) return o;
        long[] l = new long[e - s];
        for (int i = s; i < e; i++) l[i - s] = v[i];
        Encodings.hybrid(l, l.length, Bits.width(max), o);
        return o;
    }
    private static Thrift.Struct stats(Dremel.Leaf c, Raw r) {
        Node node = c.node;
        long nulls = 0;
        for (int i = 0; i < c.n; i++) if (c.def[i] < node.def) nulls++;
        Thrift.Struct s = new Thrift.Struct().put(3, nulls);
        if (c.count == 0) return s;
        byte[] lo = null, hi = null;
        if (r.l != null) {
            long min = r.l[0], max = min;
            for (int i = 1; i < c.count; i++) { min = Math.min(min, r.l[i]); max = Math.max(max, r.l[i]); }
            lo = scalar(node, min);
            hi = scalar(node, max);
        } else if (r.d != null) {
            double min = r.d[0], max = min;
            for (int i = 0; i < c.count; i++) { if (Double.isNaN(r.d[i])) return s; min = Math.min(min, r.d[i]); max = Math.max(max, r.d[i]); }
            // The format asks for -0.0 as a minimum and +0.0 as a maximum.
            lo = new Out().i64(Double.doubleToRawLongBits(min == 0 ? -0.0 : min)).done();
            hi = new Out().i64(Double.doubleToRawLongBits(max == 0 ? 0.0 : max)).done();
        } else if (node.type.kind() == Type.Kind.VARCHAR) {
            lo = hi = r.b[0];
            for (byte[] b : r.b) { if (Arrays.compareUnsigned(b, lo) < 0) lo = b; if (Arrays.compareUnsigned(b, hi) > 0) hi = b; }
            if (lo.length > 256 || hi.length > 256) return s;
        } else return s;
        return s.put(5, hi).put(6, lo).put(7, true).put(8, true);
    }
    private static byte[] scalar(Node n, long v) {
        return switch (n.physical) {
            case Node.P_BOOL -> new byte[] {(byte) v};
            case Node.P_INT32 -> new Out().i32((int) v).done();
            default -> new Out().i64(v).done();
        };
    }
}
