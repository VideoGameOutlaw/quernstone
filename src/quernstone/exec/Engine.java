package quernstone.exec;

import java.util.List;
import java.util.Map;
import quernstone.exec.op.Collect;
import quernstone.exec.op.Ctx;
import quernstone.exec.op.Op;
import quernstone.exec.op.Planner;
import quernstone.plan.Expr.Col;
import quernstone.plan.Rel;
import quernstone.vec.Batch;

/** Runs an optimised plan with morsel-driven parallel pipelines. */
public final class Engine {
    private Engine() { }
    /** batches are dense and in result order. */
    public record Result(List<Col> cols, List<Batch> batches, Profile profile, long nanos) {
        public long rows() {
            long n = 0;
            for (Batch b : batches) n += b.n;
            return n;
        }
    }
    public static Result execute(Rel plan, Settings s) { return execute(plan, s, null); }
    /** estimates maps plan nodes by identity to estimated row counts; it may be null. */
    public static Result execute(Rel plan, Settings s, Map<Rel, Double> estimates) {
        long t = System.nanoTime();
        Op root = new Planner(estimates).plan(plan);
        var sink = new Collect(root);
        try (var cx = new Ctx(s)) { Ctx.run(root, cx, sink); }
        return new Result(plan.out(), sink.batches(), root.prof, System.nanoTime() - t);
    }
}
