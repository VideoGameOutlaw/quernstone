package quernstone.exec.gen;

/** The shape of a generated filter-and-project loop. Returns the number of rows written. */
public interface Kernel {
    int run(long[][] longs, double[][] doubles, Object[][] objects, boolean[][] nulls, int[] sel, int n,
            long[][] outLongs, double[][] outDoubles, Object[][] outObjects, boolean[][] outNulls, Object[] constants);
}
