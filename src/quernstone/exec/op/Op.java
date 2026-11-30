package quernstone.exec.op;

import java.util.List;
import quernstone.exec.Profile;
import quernstone.plan.Expr.Col;
import quernstone.vec.Batch;

/** A physical operator. run pushes every result row into the sink and may be called again (recursion). */
public abstract class Op {
    public final List<Col> out;
    public final Profile prof;
    Op(List<Col> out, String name, String detail, Op... inputs) {
        this.out = out;
        prof = new Profile(name, detail);
        for (Op i : inputs) prof.children.add(i.prof);
    }
    public abstract void run(Ctx cx, Sink sink);

    /** Offers a run-time Bloom filter on one of this operator's output columns to the scan that produces it. */
    boolean pushBloom(Col c, BloomSlot slot) { return false; }

    final void emit(Sink sink, Object local, Batch b) {
        if (b.n == 0) return;
        prof.rowsOut.add(b.n);
        Profile prev = Ctx.enter(sink.owner == null ? prof : sink.owner.prof);
        try { sink.consume(local, b); } finally { Ctx.exit(prev); }
    }
    final int indexOf(Col c) { return out.indexOf(c); }
}
