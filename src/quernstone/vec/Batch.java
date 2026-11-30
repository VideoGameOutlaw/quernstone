package quernstone.vec;

/** A set of equal-length column vectors with an optional selection vector. n counts the live rows. */
public final class Batch {
    public final Vec[] cols;
    public final int n;
    public final int[] sel;

    public Batch(Vec[] cols, int n) { this(cols, n, null); }
    public Batch(Vec[] cols, int n, int[] sel) { this.cols = cols; this.n = n; this.sel = sel; }

    public int row(int i) { return sel == null ? i : sel[i]; }
    /** The same rows without a selection vector. */
    public Batch dense() {
        if (sel == null) return this;
        Vec[] c = new Vec[cols.length];
        for (int i = 0; i < c.length; i++) c[i] = cols[i] == null ? null : cols[i].take(sel, n);
        return new Batch(c, n);
    }
}
