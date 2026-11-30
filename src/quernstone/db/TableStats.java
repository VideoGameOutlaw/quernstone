package quernstone.db;

import java.util.List;

/** rows plus one entry per column. histogram: equi-depth bounds as doubles for ordered numeric/time columns (b0..bk), else null. */
public record TableStats(double rows, List<ColStats> cols) {
    public record ColStats(double ndv, double nullFraction, double[] histogram) { }
}
