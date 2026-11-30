package quernstone.file;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32C;
import quernstone.codec.Bloom;
import quernstone.codec.DictCodec;
import quernstone.codec.In;
import quernstone.codec.IntCodec;
import quernstone.type.SqlException;
import quernstone.type.Type;
import quernstone.vec.Batch;
import quernstone.vec.Vec;

/** Reads a QST file. Reads are positional, so one instance serves many threads. */
public final class QstFile implements AutoCloseable {
    private record Chunk(long offset, boolean hasNull, Object min, Object max, int bloomWords, int bloomLen, int dictSize, int dictLen, int[] lens) { }
    private record Group(int rows, Chunk[] chunks) { }

    private final Path path;
    private final FileChannel ch;
    private final List<String> names = new ArrayList<>();
    private final List<Type> types = new ArrayList<>();
    private Group[] groups;
    private Bloom[][] blooms;
    private long rows;

    private QstFile(Path p, FileChannel ch) { path = p; this.ch = ch; }

    public static QstFile open(Path p) {
        FileChannel ch;
        try { ch = FileChannel.open(p, StandardOpenOption.READ); }
        catch (IOException e) { throw new SqlException("cannot open " + p + ": " + e.getMessage(), e); }
        try {
            QstFile f = new QstFile(p, ch);
            f.footer();
            return f;
        } catch (RuntimeException e) {
            try { ch.close(); } catch (IOException ignored) { /* the first error matters */ }
            throw e instanceof SqlException ? e : new SqlException("corrupt file " + p, e);
        }
    }
    @Override public void close() {
        try { ch.close(); } catch (IOException e) { throw new SqlException("cannot close " + path, e); }
    }
    public long rows() { return rows; }
    public int groups() { return groups.length; }
    public int groupRows(int g) { return groups[g].rows; }
    public List<String> names() { return names; }
    public List<Type> types() { return types; }
    public Object min(int g, int c) { return groups[g].chunks[c].min; }
    public Object max(int g, int c) { return groups[g].chunks[c].max; }
    public boolean hasNull(int g, int c) { return groups[g].chunks[c].hasNull; }

    private byte[] bytes(long off, int len) {
        try {
            if (off < 0 || len < 0 || off > ch.size() - len) throw In.bad("block outside " + path);
            ByteBuffer b = ByteBuffer.allocate(len);
            while (b.hasRemaining()) {
                int k = ch.read(b, off + b.position());
                if (k < 0) throw In.bad("file shorter than expected");
            }
            return b.array();
        } catch (IOException e) { throw new SqlException("cannot read " + path + ": " + e.getMessage(), e); }
    }
    private In block(byte[] chunk, int at, int len) {
        In head = new In(chunk, at, 4);
        CRC32C c = new CRC32C();
        In body = new In(chunk, at + 4, len);
        c.update(chunk, at + 4, len);
        if (head.i32() != (int) c.getValue()) throw new SqlException("checksum mismatch in " + path);
        return body;
    }
    private void footer() {
        long size;
        try { size = ch.size(); } catch (IOException e) { throw new SqlException("cannot read " + path, e); }
        if (size < 16) throw new SqlException("not a QST file: " + path);
        byte[] tail = bytes(size - 12, 12);
        if (!Arrays.equals(Arrays.copyOfRange(tail, 8, 12), QstWriter.MAGIC) || !Arrays.equals(bytes(0, 4), QstWriter.MAGIC)) throw new SqlException("not a QST file: " + path);
        In t = new In(tail);
        int crc = t.i32(), len = t.i32();
        if (len < 0 || len > size - 16) throw In.bad("footer length");
        byte[] raw = bytes(size - 12 - len, len);
        CRC32C c = new CRC32C();
        c.update(raw);
        if ((int) c.getValue() != crc) throw new SqlException("footer checksum mismatch in " + path);
        In in = new In(raw);
        int cols = in.size();
        for (int i = 0; i < cols; i++) { names.add(in.str()); types.add(BlockCodec.readType(in, 0)); }
        rows = in.uvar();
        groups = new Group[in.size()];
        long sum = 0;
        for (int g = 0; g < groups.length; g++) {
            int n = in.len(QstWriter.GROUP);
            Chunk[] cs = new Chunk[cols];
            for (int i = 0; i < cols; i++) {
                long off = in.uvar();
                boolean hasNull = in.u8() != 0;
                Object min = BlockCodec.readScalar(in, types.get(i)), max = BlockCodec.readScalar(in, types.get(i));
                int words = in.len(1 << 23), bloomLen = words == 0 ? 0 : in.len(Integer.MAX_VALUE - 8);
                int dict = in.len(QstWriter.GROUP + 1), dictLen = dict == 0 ? 0 : in.len(Integer.MAX_VALUE - 8);
                int[] lens = new int[(n + Vec.SIZE - 1) / Vec.SIZE];
                for (int k = 0; k < lens.length; k++) lens[k] = in.len(Integer.MAX_VALUE - 8);
                cs[i] = new Chunk(off, hasNull, min, max, words, bloomLen, dict, dictLen, lens);
            }
            groups[g] = new Group(n, cs);
            sum += n;
        }
        if (sum != rows || in.left() != 0) throw In.bad("footer rows");
        blooms = new Bloom[groups.length][cols];
    }
    /** False only when the column certainly has no such value in the group. */
    public boolean mightContain(int g, int c, Object v) {
        Chunk k = groups[g].chunks[c];
        Object x = coerce(v, types.get(c));
        if (x == null || k.bloomWords == 0) return true;
        Bloom b = blooms[g][c];
        if (b == null) {
            In in = block(bytes(k.offset, 4 + k.bloomLen), 0, k.bloomLen);
            if (k.bloomLen != k.bloomWords * 8L) throw In.bad("bloom size");
            long[] w = new long[k.bloomWords];
            for (int i = 0; i < w.length; i++) w[i] = in.i64();
            blooms[g][c] = b = new Bloom(w);
        }
        return b.mightContain(QstWriter.hash(x));
    }
    /** The value as the column would store it, or null when that is not certain. */
    private static Object coerce(Object v, Type t) {
        return switch (t.kind()) {
            case INTEGER, BIGINT, DATE, TIMESTAMP, TIMESTAMPTZ -> v instanceof Long ? v : null;
            case DOUBLE -> v instanceof Double ? v : null;
            case DECIMAL -> v instanceof BigDecimal ? v : v instanceof Long l ? BigDecimal.valueOf(l) : null;
            case VARCHAR -> v instanceof String ? v : null;
            default -> null;
        };
    }
    /** The requested columns of a row group, in dense batches of at most 2,048 rows. */
    public Batch[] read(int g, int[] cols) {
        Group group = groups[g];
        int parts = (group.rows + Vec.SIZE - 1) / Vec.SIZE;
        Vec[][] v = new Vec[parts][cols.length];
        try {
            for (int c = 0; c < cols.length; c++) chunk(group.chunks[cols[c]], types.get(cols[c]), group.rows, v, c);
        } catch (SqlException e) {
            throw e;
        } catch (RuntimeException | OutOfMemoryError e) {
            throw new SqlException("corrupt data in " + path, e);
        }
        Batch[] r = new Batch[parts];
        for (int i = 0; i < parts; i++) r[i] = new Batch(v[i], Math.min(Vec.SIZE, group.rows - i * Vec.SIZE));
        return r;
    }
    private void chunk(Chunk k, Type t, int rows, Vec[][] out, int c) {
        long start = k.offset + (k.bloomWords == 0 ? 0 : 4L + k.bloomLen), total = k.dictSize == 0 ? 0 : 4L + k.dictLen;
        for (int l : k.lens) total += 4L + l;
        if (total > Integer.MAX_VALUE - 8) throw In.bad("chunk size");
        byte[] raw = bytes(start, (int) total);
        int at = 0;
        Object[] dict = null;
        if (k.dictSize > 0) {
            if (t.kind() != Type.Kind.VARCHAR) throw In.bad("dictionary type");
            dict = new Object[k.dictSize - 1];
            DictCodec.decodeStrings(block(raw, 0, k.dictLen), dict, dict.length);
            at = 4 + k.dictLen;
        }
        for (int b = 0; b < k.lens.length; b++) {
            int n = Math.min(Vec.SIZE, rows - b * Vec.SIZE);
            In in = block(raw, at, k.lens[b]);
            at += 4 + k.lens[b];
            Vec v;
            if (dict == null) v = BlockCodec.decode(in, t, n);
            else {
                v = new Vec(t, n);
                v.nul = BlockCodec.readNulls(in, n);
                if (in.left() > 0) {
                    long[] code = new long[n];
                    IntCodec.decode(in, code, n);
                    for (int i = 0; i < n; i++) if (!v.isNull(i)) {
                        if (code[i] < 0 || code[i] >= dict.length) throw In.bad("dictionary code");
                        v.o[i] = dict[(int) code[i]];
                    }
                }
            }
            out[b][c] = v;
        }
    }
}
