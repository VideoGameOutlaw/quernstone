package quernstone.opt;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import quernstone.plan.Expr;
import quernstone.plan.Expr.*;
import quernstone.plan.Rel;
import quernstone.plan.Rel.*;

/** Structural invariants every unnested plan must keep. */
public final class Validator {
    private Validator() { }

    public static boolean check(Rel root) {
        node(root);
        var defs = new LinkedHashSet<SharedDef>();
        RelUtil.defs(root, defs);
        for (SharedDef d : defs) node(d.plan);
        return true;
    }
    private static void node(Rel r) {
        Set<Col> in = new HashSet<>();
        for (Rel i : r.inputs()) {
            node(i);
            for (Col c : i.out()) if (!in.add(c)) fail("column " + c + " produced by both inputs", r);
        }
        if (r instanceof Scan s) {
            in.addAll(s.cols());
            if (s.cols().size() != s.idx().length) fail("scan arity", r);
        }
        for (Expr e : r.exprs()) {
            if (e.hasSubquery()) fail("subquery left", r);
            for (Col c : e.cols()) if (!in.contains(c)) fail("column " + c + " is not available", r);
        }
        if (new HashSet<>(r.out()).size() != r.out().size()) fail("duplicate output column", r);
        switch (r) {
            case Join j -> {
                if (j.dependent()) fail("dependent join left", r);
                if ((j.kind() == JoinKind.MARK) != (j.mark() != null)) fail("mark column", r);
            }
            case Project p -> { if (p.cols().size() != p.exprs().size()) fail("project arity", r); }
            case Aggregate a -> {
                if (a.keys().size() != a.keyExprs().size() || a.aggCols().size() != a.aggs().size()) fail("aggregate arity", r);
            }
            case SetOp s -> { if (s.left().out().size() != s.cols().size() || s.right().out().size() != s.cols().size()) fail("set operation arity", r); }
            case Shared s -> { if (s.cols().size() != s.def().plan.out().size()) fail("shared arity", r); }
            case Recursive x -> { if (x.base().out().size() != x.cols().size() || x.step().out().size() != x.cols().size()) fail("recursive arity", r); }
            default -> { }
        }
    }
    private static void fail(String why, Rel at) {
        throw new IllegalStateException("invalid plan: " + why + " at " + at.getClass().getSimpleName() + " " + at.exprs());
    }
}
