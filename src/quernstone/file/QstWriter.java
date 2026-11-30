package quernstone.file;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.zip.CRC32C;
import quernstone.codec.Bloom;
import quernstone.codec.DictCodec;
import quernstone.codec.Hash;
import quernstone.codec.IntCodec;
import quernstone.codec.Out;
import quernstone.type.SqlException;
import quernstone.type.Type;
import quernstone.vec.Batch;
import quernstone.vec.Vec;

/** Writes a QST file: row groups of 65,536 rows, column chunks of 2,048-row blocks, a checksummed footer. */
public final class QstWriter {
    static final byte[] MAGIC = {'Q', 'S', 'T', '1'};
    static final int GROUP = 65_536;
    private static final int MAX_ZONE_STRING = 256;

    private final FileChannel ch;
    private long at;
    private final Out footer = new Out();

    private QstWriter(FileChannel ch) { this.ch = ch; }

    /** The file appears under its name only when complete and synced. */
    public static void write(Path p, List<String> names, List<Type> types, List<Batch> batches) {
        if (names.size() != types.size()) throw new SqlException("names and types differ in length");
        Path tmp = p.resolveSibling(p.getFileName() + ".tmp-" + UUID.randomUUID());
        try {
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                new QstWriter(ch).run(names, types, batches);
                ch.force(true);
            }
            Files.move(tmp, p, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            syncDir(p.toAbsolutePath().getParent());
        } catch (IOException e) {
            throw new SqlException("cannot write " + p + ": " + e.getMessage(), e);
        } finally {
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) { /* a stray temporary file is harmless */ }
        }
    }
    private static void syncDir(Path dir) {
        try (FileChannel d = FileChannel.open(dir, StandardOpenOption.READ)) { d.force(true); }
        catch (IOException ignored) { /* some platforms cannot sync a directory */ }
    }
    private void put(byte[] b, int n) throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(b, 0, n);
        while (buf.hasRemaining()) at += ch.write(buf);
    }
    /** Writes checksum and payload and records (offset is implied) the payload length in the footer. */
    private void block(Out o) throws IOException {
        CRC32C c = new CRC32C();
        c.update(o.a, 0, o.n);
        put(new Out(16).i32((int) c.getValue()).done(), 4);
        put(o.a, o.n);
        footer.uvar(o.n);
    }
    private void run(List<String> names, List<Type> types, List<Batch> batches) throws IOException {
        put(MAGIC, 4);
        long rows = 0;
        for (Batch b : batches) rows += b.n;
        footer.uvar(names.size());
        for (int c = 0; c < names.size(); c++) { footer.str(names.get(c)); BlockCodec.writeType(footer, types.get(c)); }
        footer.uvar(rows);
        int groups = Math.toIntExact((rows + GROUP - 1) / GROUP);
        footer.uvar(groups);
        int bi = 0, bo = 0;
        for (int g = 0; g < groups; g++) {
            int n = (int) Math.min(GROUP, rows - (long) g * GROUP);
            Vec[] cols = new Vec[types.size()];
            for (int c = 0; c < cols.length; c++) cols[c] = new Vec(types.get(c), n);
            for (int filled = 0; filled < n; ) {
                Batch b = batches.get(bi);
                int k = Math.min(n - filled, b.n - bo);
                for (int c = 0; c < cols.length; c++) for (int i = 0; i < k; i++) cols[c].copyFrom(filled + i, b.cols[c], b.row(bo + i));
                filled += k;
                if ((bo += k) == b.n) { bi++; bo = 0; }
            }
            footer.uvar(n);
            for (Vec v : cols) chunk(v, n);
        }
        CRC32C c = new CRC32C();
        c.update(footer.a, 0, footer.n);
        put(footer.a, footer.n);
        put(new Out(16).i32((int) c.getValue()).i32(footer.n).bytes(MAGIC).done(), 12);
    }
    private void chunk(Vec v, int n) throws IOException {
        Type t = v.type;
        footer.uvar(at);
        boolean hasNull = t.kind() == Type.Kind.NULL;
        if (v.nul != null) for (int i = 0; i < n; i++) hasNull |= v.nul[i];
        footer.u8(hasNull ? 1 : 0);
        Object[] mm = minMax(v, n);
        BlockCodec.writeScalar(footer, t, mm[0]);
        BlockCodec.writeScalar(footer, t, mm[1]);
        bloom(v, n);
        DictCodec.Dict dict = t.kind() == Type.Kind.VARCHAR ? DictCodec.build(v.o, n, Math.max(1, n / 4)) : null;
        if (dict == null) footer.uvar(0);
        else {
            footer.uvar(dict.values().length + 1);
            Out o = new Out();
            DictCodec.encodeStrings(dict.values(), 0, dict.values().length, o);
            block(o);
        }
        for (int s = 0; s < n; s += Vec.SIZE) {
            int k = Math.min(Vec.SIZE, n - s);
            Vec part = new Vec(t, k);
            for (int i = 0; i < k; i++) part.copyFrom(i, v, s + i);
            Out o = new Out(4096);
            if (dict == null) BlockCodec.encode(part, k, o);
            else if (BlockCodec.nulls(part, k, o)) IntCodec.encode(dict.codes(), s, k, o);
            block(o);
        }
    }
    private void bloom(Vec v, int n) throws IOException {
        Type.Kind kind = v.type.kind();
        if (kind == Type.Kind.BOOLEAN || kind == Type.Kind.NULL || kind == Type.Kind.INTERVAL || v.type.isNested()) { footer.uvar(0); return; }
        long[] h = new long[n];
        int k = 0;
        for (int i = 0; i < n; i++) if (!v.isNull(i)) h[k++] = hash(v.get(i));
        Arrays.sort(h, 0, k);
        int distinct = 0;
        for (int i = 0; i < k; i++) if (i == 0 || h[i] != h[i - 1]) h[distinct++] = h[i];
        if (distinct == 0) { footer.uvar(0); return; }
        Bloom b = Bloom.sized(distinct);
        for (int i = 0; i < distinct; i++) b.add(h[i]);
        footer.uvar(b.words.length);
        Out o = new Out(b.words.length * 8);
        for (long w : b.words) o.i64(w);
        block(o);
    }
    static long hash(Object v) { return Hash.ofObject(v); }

    /** Exact bounds, or nulls where they are unknown: NaN, long or non-BMP strings, nested types. */
    private static Object[] minMax(Vec v, int n) {
        Object[] none = new Object[2];
        Type t = v.type;
        if (t.isNested() || t.kind() == Type.Kind.NULL || t.kind() == Type.Kind.INTERVAL) return none;
        Object lo = null, hi = null;
        for (int i = 0; i < n; i++) {
            if (v.isNull(i)) continue;
            Object x = v.get(i);
            if (x instanceof Double d) {
                if (d.isNaN()) return none;
                x = d + 0.0;
            } else if (x instanceof String s) {
                if (s.length() > MAX_ZONE_STRING) return none;
                for (int k = 0; k < s.length(); k++) if (Character.isSurrogate(s.charAt(k))) return none;
            }
            if (lo == null || compare(x, lo) < 0) lo = x;
            if (hi == null || compare(x, hi) > 0) hi = x;
        }
        return new Object[] {lo, hi};
    }
    private static int compare(Object a, Object b) {
        return switch (a) {
            case Boolean x -> x.compareTo((Boolean) b);
            case Long x -> x.compareTo((Long) b);
            case Double x -> x.compareTo((Double) b);
            case BigDecimal x -> x.compareTo((BigDecimal) b);
            case String x -> x.compareTo((String) b);
            default -> throw new IllegalStateException();
        };
    }
}
