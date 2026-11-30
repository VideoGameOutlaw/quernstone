package quernstone.exec.expr;

import java.util.List;
import quernstone.exec.Settings;
import quernstone.exec.gen.Compiler;
import quernstone.plan.Expr;
import quernstone.type.SqlException;
import quernstone.type.Type;
import quernstone.vec.Batch;
import quernstone.vec.Vec;

/** A filter followed by projections, run as one generated loop when possible and vector-at-a-time otherwise. One instance per thread. */
public final class FusedPipeline {
    private final List<Expr> projections;
    private final List<Expr.Col> input;
    private final Compiler.Compiled compiled;
    private final Evaluator filter, project;
    private boolean[] noNulls = new boolean[Vec.SIZE];

    /** filter may be null. */
    public FusedPipeline(Expr filter, List<Expr> projections, List<Expr.Col> input, Settings.Mode mode) {
        this.projections = projections;
        this.input = input;
        compiled = mode == Settings.Mode.GENERATED ? Compiler.compile(filter, projections, input) : null;
        this.filter = compiled != null || filter == null ? null : new Evaluator(List.of(filter), input, mode, false);
        project = compiled != null ? null : new Evaluator(projections, input, mode, false);
    }
    public boolean generated() { return compiled != null; }

    /** Returns a dense batch with one vector per projection. */
    public Batch apply(Batch b) {
        if (compiled == null) {
            if (filter != null) {
                int[] count = new int[1];
                int[] sel = filter.filter(b, count);
                b = new Batch(b.cols, count[0], sel);
            }
            return new Batch(project.eval(b), b.n);
        }
        int in = input.size(), out = projections.size(), n = b.n;
        long[][] l = new long[in][], ol = new long[out][];
        double[][] d = new double[in][], od = new double[out][];
        Object[][] o = new Object[in][], oo = new Object[out][];
        boolean[][] nul = new boolean[in][], on = new boolean[out][];
        for (int i = 0; i < in; i++) {
            if (!compiled.used()[i]) continue;
            Vec v = b.cols[i];
            l[i] = v.l;
            d[i] = v.d;
            o[i] = v.o;
            if (v.nul == null && noNulls.length < v.capacity()) noNulls = new boolean[v.capacity()];
            nul[i] = v.nul == null ? noNulls : v.nul;
        }
        Vec[] r = new Vec[out];
        for (int k = 0; k < out; k++) {
            Type t = projections.get(k).type();
            r[k] = new Vec(t, n);
            ol[k] = r[k].l;
            od[k] = r[k].d;
            oo[k] = r[k].o;
            if (compiled.nullable()[k]) r[k].nul = on[k] = new boolean[n];
        }
        int m;
        try {
            m = compiled.kernel().run(l, d, o, nul, b.sel, n, ol, od, oo, on, compiled.constants());
        } catch (ArithmeticException e) {
            throw new SqlException("integer overflow", e);
        }
        return new Batch(r, m);
    }
}
