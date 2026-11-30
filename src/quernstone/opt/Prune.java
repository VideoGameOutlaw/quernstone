package quernstone.opt;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import quernstone.plan.Expr;
import quernstone.plan.Expr.*;
import quernstone.plan.Rel;
import quernstone.plan.Rel.*;

/** Drops columns nothing above reads. Every node keeps at least one column. */
final class Prune {
    private Prune() { }

    static Rel prune(Rel r) { return node(r, new LinkedHashSet<>(r.out())); }

    private static Set<Col> with(Set<Col> need, Rel r) {
        var s = new LinkedHashSet<>(need);
        for (Expr e : r.exprs()) e.collect(s);
        return s;
    }
    private static Rel node(Rel r, Set<Col> need) {
        return switch (r) {
            case Scan s -> {
                Set<Col> n = with(need, s);
                var keep = keep(s.cols(), n);
                var cols = new ArrayList<Col>();
                int[] idx = new int[keep.size()];
                for (int i = 0; i < idx.length; i++) {
                    cols.add(s.cols().get(keep.get(i)));
                    idx[i] = s.idx()[keep.get(i)];
                }
                yield new Scan(s.table(), cols, idx, s.filter());
            }
            case Values v -> {
                var keep = keep(v.cols(), need);
                yield new Values(pick(v.cols(), keep), v.rows().stream().map(x -> pick(x, keep)).toList());
            }
            case Project p -> {
                var keep = keep(p.cols(), need);
                var n = new Project(p.in(), pick(p.cols(), keep), pick(p.exprs(), keep));
                yield n.withInputs(List.of(node(p.in(), with(Set.of(), n))));
            }
            case Aggregate a -> {
                var keep = new ArrayList<Integer>();
                for (int i = 0; i < a.aggCols().size(); i++) if (need.contains(a.aggCols().get(i))) keep.add(i);
                if (keep.isEmpty() && a.keys().isEmpty() && !a.aggs().isEmpty()) keep.add(0);
                var n = new Aggregate(a.in(), a.keys(), a.keyExprs(), pick(a.aggCols(), keep), pick(a.aggs(), keep));
                yield n.withInputs(List.of(node(a.in(), with(Set.of(), n))));
            }
            case Window w -> {
                var keep = new ArrayList<Integer>();
                for (int i = 0; i < w.cols().size(); i++) if (need.contains(w.cols().get(i))) keep.add(i);
                if (keep.isEmpty()) yield node(w.in(), need);
                var n = new Window(w.in(), pick(w.cols(), keep), pick(w.calls(), keep));
                yield n.withInputs(List.of(node(w.in(), with(need, n))));
            }
            case Join j -> {
                Set<Col> n = with(need, j);
                yield j.withInputs(List.of(node(j.left(), n), node(j.right(), n)));
            }
            case SetOp s when s.kind() == SetKind.UNION_ALL -> {
                var keep = keep(s.cols(), need);
                var l = pick(s.left().out(), keep);
                var q = pick(s.right().out(), keep);
                yield new SetOp(s.kind(), pick(s.cols(), keep), fixed(node(s.left(), new LinkedHashSet<>(l)), l), fixed(node(s.right(), new LinkedHashSet<>(q)), q));
            }
            case SetOp s -> positional(s);
            case Recursive x -> positional(x);
            default -> { Set<Col> n = with(need, r); yield r.mapInputs(i -> node(i, n)); }
        };
    }
    private static Rel positional(Rel r) { return r.mapInputs(i -> fixed(node(i, new LinkedHashSet<>(i.out())), i.out())); }
    private static Rel fixed(Rel r, List<Col> cols) { return RelUtil.project(r, cols); }
    private static List<Integer> keep(List<Col> cols, Set<Col> need) {
        var k = new ArrayList<Integer>();
        for (int i = 0; i < cols.size(); i++) if (need.contains(cols.get(i))) k.add(i);
        if (k.isEmpty() && !cols.isEmpty()) {
            int best = 0;
            for (int i = 0; i < cols.size(); i++) if (cols.get(i).type().phys() != quernstone.type.Type.Phys.OBJECT) { best = i; break; }
            k.add(best);
        }
        return k;
    }
    private static <T> List<T> pick(List<T> l, List<Integer> keep) {
        var r = new ArrayList<T>();
        for (int i : keep) r.add(l.get(i));
        return r;
    }

    /** Pins the column order under every positional consumer, so that join reordering cannot disturb it. */
    static Rel pinOrder(Rel r) {
        return RelUtil.bottomUp(r, n -> {
            if (!(n instanceof SetOp) && !(n instanceof Recursive)) return n;
            return n.mapInputs(i -> i instanceof Project ? i : new Project(i, i.out(), List.copyOf(i.out())));
        });
    }
}
