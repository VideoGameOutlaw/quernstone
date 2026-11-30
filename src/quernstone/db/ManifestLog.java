package quernstone.db;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32C;
import quernstone.type.SqlException;

/**
 * The append-only list of commits. A record is: payload length, payload CRC, CRC of those eight bytes, payload.
 * A record cut short at the end of the file was never acknowledged and is dropped on open. A complete record whose
 * checksum is wrong is damage, and opening fails rather than guessing.
 */
final class ManifestLog implements AutoCloseable {
    private static final byte[] MAGIC = {'Q', 'M', 'A', 'N', '0', '0', '0', '1'};
    private static final int HEAD = 12;
    private final FileChannel ch;
    private long end;
    private boolean broken;
    final List<byte[]> records = new ArrayList<>();

    ManifestLog(Path file) throws IOException {
        ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
        try {
            if (ch.tryLock() == null) throw new SqlException("database is open in another process");
            replay(file);
        } catch (java.nio.channels.OverlappingFileLockException e) {
            ch.close();
            throw new SqlException("database is already open in this process", e);
        } catch (IOException | RuntimeException e) {
            ch.close();
            throw e;
        }
    }

    private void replay(Path file) throws IOException {
        long size = ch.size();
        if (size > Integer.MAX_VALUE) throw new SqlException("manifest is larger than 2 GB");
        ByteBuffer b = ByteBuffer.allocate((int) size);
        while (b.hasRemaining() && ch.read(b, b.position()) >= 0) { }
        b.flip();
        for (int i = 0; i < Math.min(MAGIC.length, b.limit()); i++)
            if (b.get(i) != MAGIC[i]) throw new SqlException(file.getFileName() + " is not a Quernstone manifest");
        if (b.limit() < MAGIC.length) {
            ch.truncate(0);
            write(ByteBuffer.wrap(MAGIC), 0);
            ch.force(true);
            end = MAGIC.length;
            return;
        }
        int p = MAGIC.length;
        while (b.limit() - p >= HEAD) {
            int len = b.getInt(p), crc = b.getInt(p + 4);
            if (crc(b.array(), p, 8) != b.getInt(p + 8) || len < 0) throw new SqlException("manifest is damaged at byte " + p);
            if (b.limit() - p - HEAD < len) break;
            if (crc(b.array(), p + HEAD, len) != crc) throw new SqlException("manifest is damaged at byte " + (p + HEAD));
            records.add(java.util.Arrays.copyOfRange(b.array(), p + HEAD, p + HEAD + len));
            p += HEAD + len;
        }
        end = p;
        if (p < b.limit()) {
            ch.truncate(p);
            ch.force(true);
        }
    }

    /** Returns once the record is on disk. */
    void append(byte[] payload) throws IOException {
        if (broken) throw new IOException("manifest is not writable after an earlier failure; reopen the database");
        ByteBuffer b = ByteBuffer.allocate(HEAD + payload.length);
        b.putInt(payload.length).putInt(crc(payload, 0, payload.length));
        b.putInt(crc(b.array(), 0, 8)).put(payload).flip();
        try {
            write(b, end);
            ch.force(true);
        } catch (IOException e) {
            broken = true;
            throw e;
        }
        end += HEAD + payload.length;
    }
    private void write(ByteBuffer b, long at) throws IOException {
        while (b.hasRemaining()) at += ch.write(b, at);
    }
    static int crc(byte[] a, int off, int len) {
        CRC32C c = new CRC32C();
        c.update(a, off, len);
        return (int) c.getValue();
    }
    @Override public void close() throws IOException { ch.close(); }
}
