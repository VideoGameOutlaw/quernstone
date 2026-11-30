package quernstone.db;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import quernstone.codec.Hash;
import quernstone.vec.Batch;
import quernstone.vec.Vec;

/** Column statistics from evenly spaced morsels: HyperLogLog distinct counts, null fractions and equi-depth histograms. */
final class StatsBuilder {
    private static final int BUCKETS = 64, HISTOGRAM_SAMPLE = 16384, MAX_ROWS = 262_144;
    private StatsBuilder() { }

    static TableStats build(TableData t) {
        int cols = t.types().size();
        int[] all = new int[cols];
        for (int i = 0; i < cols; i++) all[i] = i;
        var batches = new ArrayList<Batch>();
        long seen = 0;
        int m = t.morsels();
        int take = (int) Math.max(1, Math.min(m, Math.ceil((double) MAX_ROWS / Math.max(1, t.rows() / Math.max(1, m)))));
        for (int i = 0; i < take && m > 0; i++)
            for (Batch b : t.morsel((int) ((long) i * m / take), all, List.of())) { batches.add(b); seen += b.n; }
        var stats = new ArrayList<TableStats.ColStats>();
        for (int c = 0; c < cols; c++) stats.add(column(batches, c, seen, t.rows()));
        return new TableStats(t.rows(), stats);
    }

    private static TableStats.ColStats column(List<Batch> batches, int c, long seen, long rows) {
        if (seen == 0) return new TableStats.ColStats(0, 0, null);
        byte[] reg = new byte[4096];
        long nulls = 0, stride = Math.max(1, seen / HISTOGRAM_SAMPLE), k = 0;
        double[] sample = new double[(int) (seen / stride) + 1];
        int sn = 0;
        boolean ordered = false;
        for (Batch b : batches) {
            Vec v = b.cols[c];
            ordered = v.type.isNumeric() || v.type.isTime();
            for (int i = 0; i < b.n; i++) {
                int r = b.row(i);
                if (v.isNull(r)) { nulls++; k++; continue; }
                long h = v.l != null ? Hash.ofLong(v.l[r]) : v.d != null ? Hash.ofDouble(v.d[r]) : Hash.ofObject(v.o[r]);
                int bucket = (int) (h >>> 52);
                byte rank = (byte) (Long.numberOfLeadingZeros(h << 12 | 0xFFF) + 1);
                if (rank > reg[bucket]) reg[bucket] = rank;
                if (ordered && k++ % stride == 0 && sn < sample.length) {
                    double x = number(v.get(r));
                    if (!Double.isNaN(x)) sample[sn++] = x;
                }
            }
        }
        double ndv = Math.min(estimate(reg), seen - nulls);
        if (rows > seen && ndv > 0.3 * (seen - nulls)) ndv *= (double) rows / seen;
        double[] hist = null;
        if (ordered && sn > 1) {
            Arrays.sort(sample, 0, sn);
            hist = new double[BUCKETS + 1];
            for (int i = 0; i <= BUCKETS; i++) hist[i] = sample[(int) ((long) i * (sn - 1) / BUCKETS)];
        }
        return new TableStats.ColStats(Math.max(ndv, nulls < seen ? 1 : 0), (double) nulls / seen, hist);
    }
    private static double number(Object o) {
        return o instanceof BigDecimal b ? b.doubleValue() : ((Number) o).doubleValue();
    }
    private static double estimate(byte[] reg) {
        double sum = 0;
        int zero = 0, m = reg.length;
        for (byte r : reg) { sum += Math.scalb(1.0, -r); if (r == 0) zero++; }
        double e = 0.7213 / (1 + 1.079 / m) * m * m / sum;
        return e <= 2.5 * m && zero > 0 ? m * Math.log((double) m / zero) : e;
    }
}
