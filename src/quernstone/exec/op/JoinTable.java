package quernstone.exec.op;

import quernstone.exec.Settings;
import quernstone.exec.expr.Evaluator;
import quernstone.plan.Expr;
import quernstone.vec.Batch;
import quernstone.vec.Vec;

/** A chained hash table over build rows. With no keys every row is a candidate, which makes it a nested-loop join. */
final class JoinTable {
    final Rows rows;
    final Vec[] keys;
    final boolean[] strict;
    private final long[] hash;
    private final int[] next, heads;
    private final int mask;
    /** Build rows that found a partner; used by FULL joins. */
    final boolean[] matched;

    /** rows holds payload columns then key columns. */
    JoinTable(Rows rows, int payload, boolean[] strict) {
        this.rows = rows;
        this.strict = strict;
        int n = rows.n;
        keys = new Vec[rows.v.length - payload];
        System.arraycopy(rows.v, payload, keys, 0, keys.length);
        hash = Keys.hashes(keys, n);
        next = new int[n];
        heads = new int[Math.max(16, Integer.highestOneBit(Math.max(1, n)) * 2)];
        mask = heads.length - 1;
        for (int i = n - 1; i >= 0; i--) {
            if (Keys.anyNull(keys, strict, i)) continue;
            int s = (int) hash[i] & mask;
            next[i] = heads[s];
            heads[s] = i + 1;
        }
        matched = new boolean[n];
    }
    static long overhead(int n) { return 17L * n; }
    int first(long h) { return heads[(int) h & mask] - 1; }
    int next(int r) { return next[r] - 1; }
    boolean matches(int r, long h, Vec[] probe, int i) { return hash[r] == h && Keys.equal(keys, r, probe, i); }

    /** Evaluates the residual on candidate pairs for one worker. */
    static final class Residual {
        private final Evaluator ev;
        Residual(Expr e, java.util.List<quernstone.plan.Expr.Col> cols, Settings.Mode mode) { ev = e == null ? null : new Evaluator(java.util.List.of(e), cols, mode); }
        boolean present() { return ev != null; }
        /** Physical positions of the pairs that pass. */
        int[] filter(Batch pairs, int[] n) { return ev.filter(pairs, n); }
        Vec value(Batch pairs) { return ev.eval(pairs)[0]; }
    }
}
