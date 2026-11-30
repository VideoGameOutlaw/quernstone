package quernstone.parquet;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;
import quernstone.codec.Bits;
import quernstone.codec.In;
import quernstone.codec.Lz4;
import quernstone.codec.Snappy;
import quernstone.type.Interval;
import quernstone.type.SqlException;
import quernstone.type.Type;
import quernstone.vec.Batch;
import quernstone.vec.Vec;

/** Reads Apache Parquet files: data pages v1 and v2, uncompressed, Snappy and LZ4_RAW. */
public final class ParquetFile implements AutoCloseable {
    private record Group(int rows, List<Thrift.Struct> chunks) { }
    private static final int MAX_PAGE = 1 << 28;

    private final Path path;
    private final FileChannel ch;
    private final List<Node> roots;
    private final List<Node> leaves = new ArrayList<>();
    private final List<Group> groups = new ArrayList<>();
    private final long size;
    private long rows;

    public static ParquetFile open(Path p) {
        try {
            FileChannel ch = FileChannel.open(p, StandardOpenOption.READ);
            try { return new ParquetFile(p, ch); }
            catch (RuntimeException | OutOfMemoryError e) {
                ch.close();
                throw e instanceof SqlException s ? s : new SqlException("corrupt Parquet file " + p, e);
            }
        } catch (IOException e) { throw new SqlException("cannot open " + p + ": " + e.getMessage(), e); }
    }
    private ParquetFile(Path p, FileChannel ch) throws IOException {
        path = p;
        this.ch = ch;
        size = ch.size();
        if (size < 12) throw new SqlException("not a Parquet file: " + p);
        In tail = new In(bytes(size - 8, 8));
        int len = tail.i32();
        if (!Arrays.equals(tail.bytes(4), ParquetWriter.MAGIC) || !Arrays.equals(bytes(0, 4), ParquetWriter.MAGIC)) throw new SqlException("not a Parquet file: " + p);
        if (len < 0 || len > size - 12) throw In.bad("footer length");
        Thrift.Struct meta = Thrift.read(new In(bytes(size - 8 - len, len)));
        roots = new Node.Parser(meta.structs(2)).parse();
        for (Node n : roots) n.leaves(leaves);
        rows = meta.i64(3);
        long sum = 0;
        for (Thrift.Struct g : meta.structs(4)) {
            long r = g.i64(3);
            if (r < 0 || r > 1 << 28) throw In.bad("row group size");
            List<Thrift.Struct> cs = new ArrayList<>();
            for (Thrift.Struct c : g.structs(1)) cs.add(c.struct(3));
            if (cs.size() != leaves.size()) throw In.bad("column count");
            groups.add(new Group((int) r, cs));
            sum += r;
        }
        if (sum != rows) throw In.bad("row count");
    }
    @Override public void close() {
        try { ch.close(); } catch (IOException e) { throw new SqlException("cannot close " + path, e); }
    }
    public long rows() { return rows; }
    public List<String> names() { return roots.stream().map(n -> n.name).toList(); }
    public List<Type> types() { return roots.stream().map(n -> n.type).toList(); }
    public int groups() { return groups.size(); }
    public int groupRows(int g) { return groups.get(g).rows; }
    /** The smallest value of a flat column in a group, or null when unknown. */
    public Object min(int g, int c) { return bound(g, c, 6, 8); }
    public Object max(int g, int c) { return bound(g, c, 5, 7); }
    public boolean hasNull(int g, int c) {
        Node n = roots.get(c);
        if (!Dremel.flat(n)) return true;
        Thrift.Struct s = groups.get(g).chunks.get(n.leaf).structOrNull(12);
        return n.optional && (s == null || !s.has(3) || s.i64(3) != 0);
    }
    private Object bound(int g, int c, int field, int exact) {
        Node n = roots.get(c);
        Thrift.Struct s = Dremel.flat(n) ? groups.get(g).chunks.get(n.leaf).structOrNull(12) : null;
        if (s == null || !s.has(field) || !s.bool(exact, true)) return null;
        In in = new In(s.bin(field));
        Vec v;
        if (n.physical == Node.P_BYTES && n.type.kind() == Type.Kind.VARCHAR) {
            String x = new String(in.a, StandardCharsets.UTF_8);
            // Above this point UTF-8 and UTF-16 order differ.
            return x.chars().anyMatch(k -> k >= 0xD800) ? null : x;
        }
        if (n.physical > Node.P_DOUBLE || n.physical == Node.P_INT96 || n.physical == Node.P_FLOAT) return null;
        if (n.type == Type.BIGINT && n.physical == Node.P_INT32) return null;
        v = convert(n, plain(in, 1, n), 1);
        Object x = v.get(0);
        return x instanceof Double d ? d.isNaN() ? null : (Object) (d + 0.0) : x;
    }
    private byte[] bytes(long off, int len) throws IOException {
        if (off < 0 || len < 0 || off > size - len) throw In.bad("range outside " + path);
        ByteBuffer b = ByteBuffer.allocate(len);
        while (b.hasRemaining()) if (ch.read(b, off + b.position()) < 0) throw In.bad("file shorter than expected");
        return b.array();
    }

    /** The requested top-level columns of a row group in dense batches of at most 2,048 rows. */
    public Batch[] read(int g, int[] cols) {
        Group group = groups.get(g);
        int parts = (group.rows + Vec.SIZE - 1) / Vec.SIZE;
        Vec[][] out = new Vec[parts][cols.length];
        try {
            for (int c = 0; c < cols.length; c++) column(group, roots.get(cols[c]), out, c);
        } catch (SqlException e) {
            throw e;
        } catch (IOException e) {
            throw new SqlException("cannot read " + path + ": " + e.getMessage(), e);
        } catch (RuntimeException | OutOfMemoryError e) {
            throw new SqlException("corrupt Parquet data in " + path, e);
        }
        Batch[] r = new Batch[parts];
        for (int i = 0; i < parts; i++) r[i] = new Batch(out[i], Math.min(Vec.SIZE, group.rows - i * Vec.SIZE));
        return r;
    }
    private void column(Group group, Node root, Vec[][] out, int c) throws IOException {
        List<Node> mine = new ArrayList<>();
        collect(root, mine);
        Dremel.Leaf[] ls = new Dremel.Leaf[leaves.size()];
        for (Node n : mine) ls[n.leaf] = chunk(group, n);
        boolean flat = Dremel.flat(root);
        Dremel.Leaf one = ls[root.leaf];
        if (flat && one.n != group.rows) throw In.bad("column length");
        for (int p = 0; p < out.length; p++) {
            int n = Math.min(Vec.SIZE, group.rows - p * Vec.SIZE);
            Vec v = new Vec(root.type, n);
            for (int i = 0; i < n; i++) {
                if (!flat) v.set(i, Dremel.assemble(root, ls));
                else if (one.def[one.at++] < root.def) v.setNull(i);
                else v.copyFrom(i, one.vals, one.valAt++);
            }
            out[p][c] = v;
        }
        for (Node n : mine) if (ls[n.leaf].at != ls[n.leaf].n) throw In.bad("levels left over");
    }
    private static void collect(Node n, List<Node> out) {
        if (n.shape == Node.Shape.LEAF) out.add(n);
        else for (Node k : n.kids) collect(k, out);
    }
    private static byte[] decompress(int codec, byte[] b, int len) {
        if (codec == 0) { if (b.length != len) throw In.bad("page size"); return b; }
        if (len < 0 || len > MAX_PAGE || len > b.length * 256L + 64) throw In.bad("page size");
        byte[] r = switch (codec) {
            case 1 -> Snappy.decompress(b, len);
            case 7 -> Lz4.decompress(b, len);
            default -> throw new SqlException("unsupported Parquet codec " + codec);
        };
        if (r.length != len) throw In.bad("page size");
        return r;
    }
    private Dremel.Leaf chunk(Group group, Node n) throws IOException {
        Thrift.Struct m = group.chunks.get(n.leaf);
        if (m.i32(1) != n.physical) throw In.bad("column type");
        long total = m.i64(7), start = m.i64(9);
        if (m.has(11) && m.i64(11) > 0 && m.i64(11) < start) start = m.i64(11);
        if (total < 0 || total > Integer.MAX_VALUE - 8) throw In.bad("chunk size");
        int codec = m.i32(4);
        long count = m.i64(5);
        if (count < 0 || count > 1 << 28) throw In.bad("value count");
        In in = new In(bytes(start, (int) total));
        Dremel.Leaf leaf = new Dremel.Leaf(n);
        List<Vec> parts = new ArrayList<>();
        Vec dict = null;
        int dictN = 0;
        while (leaf.n < count) {
            Thrift.Struct h = Thrift.read(in);
            int kind = h.i32(1), plainLen = h.i32(2), len = h.i32(3);
            byte[] body = in.bytes(len);
            if (h.has(4)) {
                CRC32 c = new CRC32();
                c.update(body);
                if ((int) c.getValue() != h.i32(4)) throw new SqlException("page checksum mismatch in " + path);
            }
            if (kind == 2) {
                byte[] raw = decompress(codec, body, plainLen);
                dictN = count(h.struct(7).i32(1), raw.length * 8L);
                dict = convert(n, plain(new In(raw), dictN, n), dictN);
                continue;
            }
            if (kind != 0 && kind != 3) continue;
            Thrift.Struct d = h.struct(kind == 0 ? 5 : 8);
            int vals = count(d.i32(1), count - leaf.n), enc = d.i32(kind == 0 ? 2 : 4);
            long[] rep = new long[vals], def = new long[vals];
            In data;
            if (kind == 0) {
                data = new In(decompress(codec, body, plainLen));
                if (n.rep > 0) { level(d.i32(4)); Encodings.readHybrid(data.slice(data.i32()), rep, vals, Bits.width(n.rep)); }
                if (n.def > 0) { level(d.i32(3)); Encodings.readHybrid(data.slice(data.i32()), def, vals, Bits.width(n.def)); }
            } else {
                In head = new In(body);
                In r = head.slice(d.i32(6)), f = head.slice(d.i32(5));
                if (n.rep > 0) Encodings.readHybrid(r, rep, vals, Bits.width(n.rep));
                if (n.def > 0) Encodings.readHybrid(f, def, vals, Bits.width(n.def));
                byte[] rest = head.bytes(head.left());
                int lv = d.i32(5) + d.i32(6);
                data = new In(d.bool(7, true) && rest.length > 0 ? decompress(codec, rest, plainLen - lv) : rest);
            }
            int present = 0;
            for (int i = 0; i < vals; i++) {
                if (rep[i] > n.rep || def[i] > n.def) throw In.bad("level");
                leaf.level((int) rep[i], (int) def[i]);
                if (def[i] == n.def) present++;
            }
            if (present > 0) {
                Vec v;
                if (enc == Encodings.RLE_DICT || enc == Encodings.PLAIN_DICT) {
                    if (dict == null) throw In.bad("no dictionary");
                    long[] code = new long[present];
                    Encodings.readHybrid(data, code, present, data.u8());
                    int[] idx = new int[present];
                    for (int i = 0; i < present; i++) {
                        if (code[i] >= dictN) throw In.bad("dictionary index");
                        idx[i] = (int) code[i];
                    }
                    v = dict.take(idx, present);
                } else v = convert(n, values(data, present, n, enc), present);
                parts.add(v);
                leaf.count += present;
            }
        }
        Vec all = new Vec(n.type, leaf.count);
        int at = 0;
        for (Vec v : parts) {
            int k = v.capacity();
            Object from = v.l != null ? v.l : v.d != null ? v.d : v.o, to = all.l != null ? all.l : all.d != null ? all.d : all.o;
            System.arraycopy(from, 0, to, at, k);
            at += k;
        }
        leaf.vals = all;
        return leaf;
    }
    private static void level(int enc) { if (enc != Encodings.RLE) throw new SqlException("unsupported Parquet level encoding " + enc); }
    private static int count(int n, long max) {
        if (n < 0 || n > max) throw In.bad("value count");
        return n;
    }

    private static ParquetWriter.Raw longs(long[] l) { return new ParquetWriter.Raw(l, null, null); }
    private static ParquetWriter.Raw plain(In in, int n, Node node) {
        long need = switch (node.physical) {
            case Node.P_BOOL -> (n + 7) / 8;
            case Node.P_INT32, Node.P_FLOAT, Node.P_BYTES -> 4L * n;
            case Node.P_INT96 -> 12L * n;
            case Node.P_FIXED -> (long) node.fixedLen * n;
            default -> 8L * n;
        };
        if (in.left() < need) throw In.bad("values end early");
        switch (node.physical) {
            case Node.P_FLOAT, Node.P_DOUBLE -> {
                double[] d = new double[n];
                for (int i = 0; i < n; i++) d[i] = node.physical == Node.P_FLOAT ? Float.intBitsToFloat(in.i32()) : Double.longBitsToDouble(in.i64());
                return new ParquetWriter.Raw(null, d, null);
            }
            case Node.P_BYTES, Node.P_FIXED -> {
                byte[][] b = new byte[n][];
                for (int i = 0; i < n; i++) b[i] = in.bytes(node.physical == Node.P_FIXED ? node.fixedLen : in.i32());
                return new ParquetWriter.Raw(null, null, b);
            }
            default -> {
                long[] l = new long[n];
                if (node.physical == Node.P_BOOL) Bits.unpack(in, l, 0, n, 0, 1);
                else for (int i = 0; i < n; i++) l[i] = switch (node.physical) {
                    case Node.P_INT32 -> in.i32();
                    case Node.P_INT64 -> in.i64();
                    // INT96: nanoseconds of the day, then the Julian day number.
                    default -> { long nanos = in.i64(); yield (in.i32() - 2_440_588L) * Interval.DAY + Math.floorDiv(nanos, 1000L); }
                };
                return longs(l);
            }
        }
    }
    private static ParquetWriter.Raw values(In in, int n, Node node, int enc) {
        ParquetWriter.Raw r = null;
        if (enc == Encodings.PLAIN) return plain(in, n, node);
        boolean ints = node.physical == Node.P_INT32 || node.physical == Node.P_INT64;
        if (enc == Encodings.RLE && node.physical == Node.P_BOOL) {
            long[] l = new long[n];
            Encodings.readHybrid(in.slice(in.i32()), l, n, 1);
            return longs(l);
        }
        if (enc == Encodings.DELTA_BINARY && ints) {
            long[] l = Encodings.readDeltaBinary(in, n);
            if (node.physical == Node.P_INT32) for (int i = 0; i < l.length; i++) l[i] = (int) l[i];
            r = longs(l);
            if (l.length != n) throw In.bad("value count");
        }
        if (enc == Encodings.DELTA_LENGTH && node.physical == Node.P_BYTES) r = new ParquetWriter.Raw(null, null, Encodings.readDeltaLength(in, n));
        if (enc == Encodings.DELTA_BYTES && (node.physical == Node.P_BYTES || node.physical == Node.P_FIXED)) r = new ParquetWriter.Raw(null, null, Encodings.readDeltaBytes(in, n));
        if (enc == Encodings.SPLIT && (ints || node.physical == Node.P_FLOAT || node.physical == Node.P_DOUBLE)) {
            int w = node.physical == Node.P_INT32 || node.physical == Node.P_FLOAT ? 4 : 8;
            byte[] s = in.bytes(Math.multiplyExact(n, w)), t = new byte[n * w];
            for (int i = 0; i < n; i++) for (int k = 0; k < w; k++) t[i * w + k] = s[k * n + i];
            return plain(new In(t), n, node);
        }
        if (r == null) throw new SqlException("unsupported Parquet encoding " + enc);
        if (r.b() != null && r.b().length != n) throw In.bad("value count");
        return r;
    }
    /** Turns physical values into a vector of the column's SQL type. */
    private static Vec convert(Node node, ParquetWriter.Raw r, int n) {
        Type t = node.type;
        if (r.d() != null) return Vec.ofDoubles(r.d(), null);
        if (r.l() != null && t.phys() == Type.Phys.LONG) {
            long[] l = r.l();
            if (t.kind() == Type.Kind.BIGINT && node.physical == Node.P_INT32) for (int i = 0; i < n; i++) l[i] &= 0xffffffffL;
            if (node.unit == 1000) for (int i = 0; i < n; i++) l[i] = Math.multiplyExact(l[i], 1000L);
            if (node.unit == -1000) for (int i = 0; i < n; i++) l[i] = Math.floorDiv(l[i], 1000L);
            return Vec.ofLongs(t, l, null);
        }
        Vec v = new Vec(t, n);
        for (int i = 0; i < n; i++) {
            switch (t.kind()) {
                case DECIMAL -> v.set(i, new BigDecimal(r.l() != null ? BigInteger.valueOf(r.l()[i]) : r.b()[i].length == 0 ? BigInteger.ZERO : new BigInteger(r.b()[i]), t.s()));
                case INTERVAL -> {
                    In in = new In(r.b()[i]);
                    v.o[i] = new Interval(in.i32(), in.i32(), (in.i32() & 0xffffffffL) * 1000);
                }
                case NULL -> { }
                default -> v.o[i] = new String(r.b()[i], node.physical == Node.P_FIXED ? StandardCharsets.ISO_8859_1 : StandardCharsets.UTF_8);
            }
        }
        return v;
    }
}
