package quernstone.db;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import quernstone.type.Type;
import quernstone.vec.Batch;
import quernstone.vec.Vec;

/** A table in one snapshot: segments and, for each, the rows deleted so far. Nothing here changes after construction. */
final class StoredTable implements TableData {
    final long id;
    private final String name;
    private final List<String> names;
    private final List<Type> types;
    final List<Segment> segments;
    final List<BitSet> deleted;
    private final long rows;
    /** Per morsel: segment, group, first row position in the segment, first row id. */
    private int[] mSeg, mGroup, mPos;
    private long[] mId;
    private volatile TableStats stats;

    StoredTable(long id, String name, List<String> names, List<Type> types, List<Segment> segments, List<BitSet> deleted) {
        this.id = id; this.name = name; this.names = names; this.types = types; this.segments = segments; this.deleted = deleted;
        long n = 0;
        for (int i = 0; i < segments.size(); i++) n += segments.get(i).rows - deleted.get(i).cardinality();
        rows = n;
    }
    private synchronized void layout() {
        if (mSeg != null) return;
        var list = new ArrayList<long[]>();
        long base = 0;
        for (int s = 0; s < segments.size(); s++) {
            int pos = 0;
            for (int g = 0; g < segments.get(s).groups(); g++) {
                list.add(new long[] {s, g, pos, base + pos});
                pos += segments.get(s).groupRows(g);
            }
            base += segments.get(s).rows;
        }
        int n = list.size();
        int[] a = new int[n], b = new int[n], c = new int[n];
        long[] d = new long[n];
        for (int i = 0; i < n; i++) { long[] x = list.get(i); a[i] = (int) x[0]; b[i] = (int) x[1]; c[i] = (int) x[2]; d[i] = x[3]; }
        mGroup = b; mPos = c; mId = d; mSeg = a;
    }
    StoredTable withSegment(Segment s) {
        var segs = new ArrayList<>(segments);
        var dels = new ArrayList<>(deleted);
        segs.add(s);
        dels.add(new BitSet());
        return new StoredTable(id, name, names, types, List.copyOf(segs), List.copyOf(dels));
    }
    StoredTable withDeletes(long segment, int[] positions) {
        var dels = new ArrayList<>(deleted);
        for (int i = 0; i < segments.size(); i++) if (segments.get(i).id == segment) {
            BitSet b = (BitSet) dels.get(i).clone();
            for (int p : positions) {
                if (p >= segments.get(i).rows) throw new quernstone.type.SqlException("deleted row is outside its segment");
                b.set(p);
            }
            dels.set(i, b);
            return new StoredTable(id, name, names, types, segments, List.copyOf(dels));
        }
        throw new quernstone.type.SqlException("delete refers to an unknown segment");
    }

    @Override public String name() { return name; }
    @Override public List<String> names() { return names; }
    @Override public List<Type> types() { return types; }
    @Override public long rows() { return rows; }
    @Override public int morsels() { layout(); return mSeg.length; }

    @Override public Batch[] morsel(int m, int[] cols, List<ZonePred> preds) {
        layout();
        Segment seg = segments.get(mSeg[m]);
        for (ZonePred p : preds) if (p.col() >= 0 && !canMatch(seg, mGroup[m], p)) return new Batch[0];
        int real = 0;
        for (int c : cols) if (c >= 0) real++;
        int[] want = new int[Math.max(1, real)];
        int k = 0;
        for (int c : cols) if (c >= 0) want[k++] = c;
        Batch[] raw = seg.read(mGroup[m], want);
        var out = new ArrayList<Batch>(raw.length);
        int pos = mPos[m];
        long rowId = mId[m];
        BitSet dead = deleted.get(mSeg[m]);
        for (Batch b : raw) {
            Vec[] v = new Vec[cols.length];
            k = 0;
            for (int c = 0; c < cols.length; c++) {
                if (cols[c] >= 0) { v[c] = b.cols[k++]; continue; }
                long[] ids = new long[b.n];
                for (int i = 0; i < b.n; i++) ids[i] = rowId + i;
                v[c] = Vec.ofLongs(Type.BIGINT, ids, null);
            }
            int next = dead.nextSetBit(pos);
            if (next < 0 || next >= pos + b.n) out.add(new Batch(v, b.n));
            else {
                int[] sel = new int[b.n];
                int n = 0;
                for (int i = 0; i < b.n; i++) if (!dead.get(pos + i)) sel[n++] = i;
                if (n > 0) out.add(new Batch(v, n, sel));
            }
            pos += b.n;
            rowId += b.n;
        }
        return out.toArray(new Batch[0]);
    }

    private static boolean canMatch(Segment s, int g, ZonePred p) {
        Object lo = s.min(g, p.col()), hi = s.max(g, p.col()), v = p.value();
        if (lo != null && hi != null && comparable(lo, v)) {
            int cl = cmp(lo, v), ch = cmp(hi, v);
            boolean ok = switch (p.op()) {
                case "=" -> cl <= 0 && ch >= 0;
                case "<" -> cl < 0;
                case "<=" -> cl <= 0;
                case ">" -> ch > 0;
                case ">=" -> ch >= 0;
                default -> true;
            };
            if (!ok) return false;
        }
        return !p.op().equals("=") || s.mightContain(g, p.col(), v);
    }
    private static boolean comparable(Object a, Object b) { return a.getClass() == b.getClass() && a instanceof Comparable; }
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static int cmp(Object a, Object b) {
        if (a instanceof BigDecimal x) return x.compareTo((BigDecimal) b);
        return ((Comparable) a).compareTo(b);
    }

    @Override public TableStats stats() {
        TableStats s = stats;
        if (s == null) synchronized (this) {
            if ((s = stats) == null) s = stats = StatsBuilder.build(this);
        }
        return s;
    }
}
