package quernstone.db;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import quernstone.file.QstFile;
import quernstone.parquet.ParquetFile;
import quernstone.type.SqlException;
import quernstone.vec.Batch;
import quernstone.vec.Vec;

/** An immutable run of rows split into groups; a group is one morsel. */
abstract class Segment {
    final long id;
    final int rows;
    Segment(long id, int rows) { this.id = id; this.rows = rows; }
    abstract int groups();
    abstract int groupRows(int g);
    abstract Batch[] read(int g, int[] cols);
    Object min(int g, int c) { return null; }
    Object max(int g, int c) { return null; }
    boolean mightContain(int g, int c, Object v) { return true; }

    /** Batches held in memory, 32 to a group. */
    static final class Mem extends Segment {
        private static final int PER = 32;
        private final List<Batch> batches;
        Mem(long id, List<Batch> batches) {
            super(id, batches.stream().mapToInt(b -> b.n).sum());
            this.batches = batches;
        }
        @Override int groups() { return (batches.size() + PER - 1) / PER; }
        @Override int groupRows(int g) {
            int n = 0;
            for (int i = g * PER; i < Math.min(batches.size(), (g + 1) * PER); i++) n += batches.get(i).n;
            return n;
        }
        @Override Batch[] read(int g, int[] cols) {
            int from = g * PER, to = Math.min(batches.size(), from + PER);
            Batch[] r = new Batch[to - from];
            for (int i = from; i < to; i++) {
                Batch b = batches.get(i);
                Vec[] v = new Vec[cols.length];
                for (int c = 0; c < cols.length; c++) v[c] = b.cols[cols[c]];
                r[i - from] = new Batch(v, b.n);
            }
            return r;
        }
    }

    /** A QST file, opened on first use. */
    static final class OnDisk extends Segment {
        private final Path path;
        private volatile QstFile file;
        OnDisk(long id, int rows, Path path) { super(id, rows); this.path = path; }
        private QstFile file() {
            QstFile f = file;
            if (f == null) synchronized (this) {
                if ((f = file) == null) {
                    f = QstFile.open(path);
                    if (f.rows() != rows) { f.close(); throw new SqlException("segment " + path.getFileName() + " has " + f.rows() + " rows, the manifest says " + rows); }
                    file = f;
                }
            }
            return f;
        }
        @Override int groups() { return rows == 0 ? 0 : file().groups(); }
        @Override int groupRows(int g) { return file().groupRows(g); }
        @Override Batch[] read(int g, int[] cols) { return file().read(g, cols); }
        @Override Object min(int g, int c) { return file().min(g, c); }
        @Override Object max(int g, int c) { return file().max(g, c); }
        @Override boolean mightContain(int g, int c, Object v) { return file().mightContain(g, c, v); }
        void close() { if (file != null) file.close(); }
    }

    static final class Parquet extends Segment {
        private final ParquetFile file;
        Parquet(ParquetFile f) { super(0, Math.toIntExact(f.rows())); file = f; }
        @Override int groups() { return file.groups(); }
        @Override int groupRows(int g) { return file.groupRows(g); }
        @Override Batch[] read(int g, int[] cols) { return file.read(g, cols); }
        @Override Object min(int g, int c) { return file.min(g, c); }
        @Override Object max(int g, int c) { return file.max(g, c); }
    }

    /** Dense batches of at most Vec.SIZE rows, copied so that no vector is shared with a running operator. */
    static List<Batch> compact(List<Batch> in) {
        var out = new ArrayList<Batch>();
        for (Batch b : in) {
            if (b.n == 0) continue;
            for (int at = 0; at < b.n; at += Vec.SIZE) {
                int n = Math.min(Vec.SIZE, b.n - at);
                int[] sel = new int[n];
                for (int i = 0; i < n; i++) sel[i] = b.row(at + i);
                out.add(new Batch(b.cols, n, sel).dense());
            }
        }
        if (out.size() < 2 || out.stream().mapToInt(b -> b.n).sum() > out.size() * Vec.SIZE / 2) return out;
        var packed = new ArrayList<Batch>();
        Vec[] cur = null;
        int fill = 0;
        for (Batch b : out) for (int i = 0; i < b.n; i++) {
            if (cur == null) {
                cur = new Vec[b.cols.length];
                for (int c = 0; c < cur.length; c++) cur[c] = new Vec(b.cols[c].type, Vec.SIZE);
                fill = 0;
            }
            for (int c = 0; c < cur.length; c++) cur[c].copyFrom(fill, b.cols[c], i);
            if (++fill == Vec.SIZE) { packed.add(new Batch(cur, fill)); cur = null; }
        }
        if (cur != null) packed.add(new Batch(cur, fill));
        return packed;
    }
}
