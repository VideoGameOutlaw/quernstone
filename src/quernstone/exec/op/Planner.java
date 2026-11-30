package quernstone.exec.op;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import quernstone.plan.Expr;
import quernstone.plan.Expr.Col;
import quernstone.plan.Rel;
import quernstone.plan.Rel.*;
import quernstone.type.SqlException;

/** Turns an optimised relational tree into physical operators. */
public final class Planner {
    private static final long TOP_N_LIMIT = 100_000;
    private final Map<Rel, Double> estimates;
    private final Map<Integer, Op> sharedOps = new HashMap<>();

    public Planner(Map<Rel, Double> estimates) { this.estimates = estimates; }

    public Op plan(Rel r) {
        Op op = build(r);
        if (estimates != null && estimates.get(r) != null && op.prof.estRows < 0) op.prof.estRows = estimates.get(r);
        return op;
    }
    private Op build(Rel r) {
        return switch (r) {
            case Scan s -> new SourceOps.ScanOp(s);
            case Values v -> new SourceOps.ValuesOp(v);
            case Filter f -> chain(f);
            case Project p -> chain(p);
            case Join j -> {
                if (j.dependent()) throw new SqlException("internal: dependent join reached the executor");
                Op l = plan(j.left()), x = plan(j.right());
                yield new JoinOp(j, l, x);
            }
            case Aggregate a -> new AggOp(a, plan(a.in()));
            case Rel.Window w -> new WindowOp(w, plan(w.in()));
            case Sort s -> new SortOp(s.keys(), plan(s.in()), -1, 0);
            case Limit l -> limit(l);
            case SetOp s -> s.kind() == SetKind.UNION_ALL ? new StreamOps.UnionAllOp(s.cols(), plan(s.left()), plan(s.right())) : new StreamOps.SetDiffOp(s, plan(s.left()), plan(s.right()));
            case Unnest u -> new StreamOps.UnnestOp(u, plan(u.in()));
            case Shared s -> {
                boolean first = !sharedOps.containsKey(s.def().id);
                if (first) sharedOps.put(s.def().id, plan(s.def().plan));
                yield new SourceOps.SharedOp(s, sharedOps.get(s.def().id), first);
            }
            case Recursive x -> {
                var defs = new ArrayList<Integer>();
                recursiveDefs(x.step(), x.id(), defs, new HashSet<>());
                yield new SourceOps.RecursiveOp(x, plan(x.base()), plan(x.step()), defs);
            }
            case RecursiveRef x -> new SourceOps.RecursiveRefOp(x);
        };
    }
    private Op limit(Limit l) {
        if (l.in() instanceof Sort s && l.count() >= 0 && l.count() <= TOP_N_LIMIT && l.offset() <= TOP_N_LIMIT)
            return new SortOp(s.keys(), plan(s.in()), (int) l.count(), (int) l.offset());
        if (l.in() instanceof Project p && p.in() instanceof Sort s) return plan(new Project(new Limit(s, l.count(), l.offset()), p.cols(), p.exprs()));
        return new StreamOps.LimitOp(plan(l.in()), l.count(), l.offset());
    }
    /** Collapses filters and projections from the top down. */
    private Op chain(Rel top) {
        List<Col> out = top.out();
        List<Expr> exprs = new ArrayList<>(out);
        Expr filter = null;
        Rel r = top;
        while (true) {
            if (r instanceof Filter f) {
                filter = filter == null ? f.pred() : Expr.and(f.pred(), filter);
                r = f.in();
            } else if (r instanceof Project p) {
                var all = new ArrayList<>(exprs);
                if (filter != null) all.add(filter);
                List<Expr> moved = StreamOps.inline(all, p.cols(), p.exprs());
                if (moved == null && r != top) break;
                if (moved == null) moved = all;
                exprs = moved.subList(0, exprs.size());
                if (filter != null) filter = moved.get(exprs.size());
                r = p.in();
            } else break;
        }
        Op in = plan(r);
        if (filter != null && Expr.isTrue(filter)) filter = null;
        if (exprs.equals(in.out) && out.equals(in.out)) return filter == null ? in : new StreamOps.FilterOp(in, filter);
        return new StreamOps.FusedOp(out, in, filter, exprs);
    }
    private static void recursiveDefs(Rel r, int id, List<Integer> defs, Set<Integer> seen) {
        if (r instanceof Shared s && seen.add(s.def().id)) {
            if (reads(s.def().plan, id)) defs.add(s.def().id);
            recursiveDefs(s.def().plan, id, defs, seen);
        }
        for (Rel i : r.inputs()) recursiveDefs(i, id, defs, seen);
    }
    private static boolean reads(Rel r, int id) {
        if (r instanceof RecursiveRef x && x.id() == id) return true;
        if (r instanceof Shared s && reads(s.def().plan, id)) return true;
        for (Rel i : r.inputs()) if (reads(i, id)) return true;
        return false;
    }
}
