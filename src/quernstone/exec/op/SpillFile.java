package quernstone.exec.op;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import quernstone.exec.Profile;
import quernstone.type.Interval;
import quernstone.type.SqlException;
import quernstone.type.Type;
import quernstone.vec.Batch;
import quernstone.vec.Vec;

/** A temporary file of batches. Workers serialise; a virtual thread per file does the blocking writes in order. */
final class SpillFile {
    private static final byte[] END = new byte[0];
    private final Type[] types;
    private final Profile prof;
    private final Path path;
    private final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(4);
    private Thread writer;
    private volatile IOException error;
    long rows, bytes;

    SpillFile(Path dir, Type[] types, Profile prof) {
        this.types = types;
        this.prof = prof;
        try { path = Files.createTempFile(dir, "quern-spill-", ".tmp"); }
        catch (IOException e) { throw new SqlException("cannot create a spill file: " + e.getMessage(), e); }
    }
    synchronized void write(Batch b) {
        if (b.n == 0) return;
        byte[] data = encode(b, types);
        rows += b.n;
        bytes += data.length + 4;
        prof.spilledBytes.add(data.length + 4);
        if (writer == null) writer = Thread.ofVirtual().start(this::writeLoop);
        put(data);
    }
    private void put(byte[] d) {
        try { queue.put(d); } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SqlException("query cancelled");
        }
    }
    private void writeLoop() {
        try (var out = new DataOutputStream(new java.io.BufferedOutputStream(Files.newOutputStream(path), 1 << 16))) {
            while (true) {
                byte[] d = queue.take();
                if (d == END) return;
                out.writeInt(d.length);
                out.write(d);
            }
        } catch (IOException e) {
            error = e;
            try { while (queue.take() != END) { } } catch (InterruptedException x) { Thread.currentThread().interrupt(); }
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
    /** Waits for the last write. */
    synchronized void seal() {
        if (writer == null) return;
        put(END);
        try { writer.join(); } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SqlException("query cancelled");
        }
        writer = null;
        if (error != null) throw new SqlException("spill write failed: " + error.getMessage(), error);
    }
    /** Reads batches in the order they were written. */
    final class Reader implements AutoCloseable {
        private final DataInputStream in;
        private long left = rows;
        Reader() {
            seal();
            try { in = new DataInputStream(new BufferedInputStream(Files.newInputStream(path), 1 << 16)); }
            catch (IOException e) { throw new SqlException("spill read failed: " + e.getMessage(), e); }
        }
        Batch next() {
            if (left == 0) return null;
            try {
                byte[] d = new byte[in.readInt()];
                in.readFully(d);
                Batch b = decode(d, types);
                left -= b.n;
                return b;
            } catch (IOException e) { throw new SqlException("spill read failed: " + e.getMessage(), e); }
        }
        @Override public void close() { try { in.close(); } catch (IOException e) { throw new SqlException("spill close failed", e); } }
    }
    Reader reader() { return new Reader(); }
    void delete() {
        if (writer != null) writer.interrupt();
        try { Files.deleteIfExists(path); } catch (IOException e) { throw new SqlException("cannot delete spill file: " + e.getMessage(), e); }
    }

    static byte[] encode(Batch raw, Type[] types) {
        Batch b = raw.dense();
        try {
            var bytes = new ByteArrayOutputStream(b.n * types.length * 8 + 16);
            var out = new DataOutputStream(bytes);
            out.writeInt(b.n);
            for (int c = 0; c < types.length; c++) {
                Vec v = b.cols[c];
                out.writeBoolean(v.nul != null);
                if (v.nul != null) {
                    byte[] bits = new byte[(b.n + 7) / 8];
                    for (int i = 0; i < b.n; i++) if (v.nul[i]) bits[i >> 3] |= (byte) (1 << (i & 7));
                    out.write(bits);
                }
                if (v.l != null) {
                    ByteBuffer bb = ByteBuffer.allocate(b.n * 8);
                    bb.asLongBuffer().put(v.l, 0, b.n);
                    out.write(bb.array());
                } else if (v.d != null) {
                    ByteBuffer bb = ByteBuffer.allocate(b.n * 8);
                    bb.asDoubleBuffer().put(v.d, 0, b.n);
                    out.write(bb.array());
                } else for (int i = 0; i < b.n; i++) if (!v.isNull(i)) write(out, types[c], v.get(i));
            }
            return bytes.toByteArray();
        } catch (IOException e) { throw new SqlException("spill encoding failed", e); }
    }
    static Batch decode(byte[] data, Type[] types) throws IOException {
        var in = new DataInputStream(new java.io.ByteArrayInputStream(data));
        int n = in.readInt();
        Vec[] cols = new Vec[types.length];
        for (int c = 0; c < cols.length; c++) {
            Vec v = cols[c] = new Vec(types[c], n);
            if (in.readBoolean()) {
                byte[] bits = in.readNBytes((n + 7) / 8);
                v.nul = new boolean[n];
                for (int i = 0; i < n; i++) v.nul[i] = (bits[i >> 3] >> (i & 7) & 1) != 0;
            }
            if (v.l != null) ByteBuffer.wrap(in.readNBytes(n * 8)).asLongBuffer().get(v.l);
            else if (v.d != null) ByteBuffer.wrap(in.readNBytes(n * 8)).asDoubleBuffer().get(v.d);
            else for (int i = 0; i < n; i++) if (!v.isNull(i)) v.set(i, read(in, types[c]));
        }
        return new Batch(cols, n);
    }
    private static void writeBytes(DataOutputStream out, byte[] b) throws IOException { out.writeInt(b.length); out.write(b); }
    private static byte[] readBytes(DataInputStream in) throws IOException { return in.readNBytes(in.readInt()); }
    private static void nullable(DataOutputStream out, Type t, Object v) throws IOException {
        out.writeBoolean(v != null);
        if (v != null) write(out, t, v);
    }
    private static Object nullable(DataInputStream in, Type t) throws IOException { return in.readBoolean() ? read(in, t) : null; }
    private static void write(DataOutputStream out, Type t, Object v) throws IOException {
        switch (t.kind()) {
            case BOOLEAN -> out.writeBoolean((Boolean) v);
            case INTEGER, BIGINT, DATE, TIMESTAMP, TIMESTAMPTZ -> out.writeLong((Long) v);
            case DOUBLE -> out.writeDouble((Double) v);
            case DECIMAL -> { BigDecimal d = (BigDecimal) v; out.writeInt(d.scale()); writeBytes(out, d.unscaledValue().toByteArray()); }
            case VARCHAR -> writeBytes(out, encodeText((String) v));
            case INTERVAL -> { Interval i = (Interval) v; out.writeInt(i.months()); out.writeInt(i.days()); out.writeLong(i.micros()); }
            case LIST -> { List<?> l = (List<?>) v; out.writeInt(l.size()); for (Object e : l) nullable(out, t.elem(), e); }
            case STRUCT -> { List<?> l = (List<?>) v; for (int i = 0; i < l.size(); i++) nullable(out, t.fields().get(i).type(), l.get(i)); }
            case MAP -> {
                Map<?, ?> m = (Map<?, ?>) v;
                out.writeInt(m.size());
                for (var e : m.entrySet()) { nullable(out, t.fields().get(0).type(), e.getKey()); nullable(out, t.fields().get(1).type(), e.getValue()); }
            }
            case NULL -> throw new SqlException("a NULL-typed value cannot be written");
        }
    }
    private static Object read(DataInputStream in, Type t) throws IOException {
        return switch (t.kind()) {
            case BOOLEAN -> in.readBoolean();
            case INTEGER, BIGINT, DATE, TIMESTAMP, TIMESTAMPTZ -> in.readLong();
            case DOUBLE -> in.readDouble();
            case DECIMAL -> { int s = in.readInt(); yield new BigDecimal(new BigInteger(readBytes(in)), s); }
            case VARCHAR -> text(readBytes(in));
            case INTERVAL -> new Interval(in.readInt(), in.readInt(), in.readLong());
            case LIST -> { int n = in.readInt(); var l = new ArrayList<Object>(n); for (int i = 0; i < n; i++) l.add(nullable(in, t.elem())); yield l; }
            case STRUCT -> { var l = new ArrayList<Object>(); for (Type.Field f : t.fields()) l.add(nullable(in, f.type())); yield l; }
            case MAP -> {
                int n = in.readInt();
                var m = new LinkedHashMap<Object, Object>();
                for (int i = 0; i < n; i++) { Object k = nullable(in, t.fields().get(0).type()); m.put(k, nullable(in, t.fields().get(1).type())); }
                yield m;
            }
            case NULL -> throw new SqlException("a NULL-typed value cannot be read");
        };
    }
    /** UTF-8 normally; UTF-16 with a marker byte when the string has lone surrogates that UTF-8 would lose. */
    private static byte[] encodeText(String s) {
        byte[] u = s.getBytes(StandardCharsets.UTF_8);
        boolean exact = s.length() == u.length || new String(u, StandardCharsets.UTF_8).equals(s);
        byte[] r = new byte[1 + (exact ? u.length : s.length() * 2)];
        if (exact) System.arraycopy(u, 0, r, 1, u.length);
        else ByteBuffer.wrap(r, 1, s.length() * 2).asCharBuffer().put(s);
        r[0] = (byte) (exact ? 0 : 1);
        return r;
    }
    private static String text(byte[] r) {
        if (r[0] == 0) return new String(r, 1, r.length - 1, StandardCharsets.UTF_8);
        return ByteBuffer.wrap(r, 1, r.length - 1).asCharBuffer().toString();
    }
}
