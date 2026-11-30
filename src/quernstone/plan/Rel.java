package quernstone.plan;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;
import quernstone.db.TableData;
import quernstone.plan.Expr.*;

/** A relational operator. After optimisation the same tree is executed directly; the right join input is the build side. */
public sealed interface Rel {
    /** Output columns. Every column has exactly one producer in a plan. */
    List<Col> out();
    List<Rel> inputs();
    Rel withInputs(List<Rel> in);

    /** cols[i] reads table column idx[i]; filter is applied by the scan (and may skip morsels); may be TRUE. */
    record Scan(TableData table, List<Col> cols, int[] idx, Expr filter) implements Rel {
        public List<Col> out() { return cols; }
        public List<Rel> inputs() { return List.of(); }
        public Rel withInputs(List<Rel> in) { return this; }
    }
    record Values(List<Col> cols, List<List<Expr>> rows) implements Rel {
        public List<Col> out() { return cols; }
        public List<Rel> inputs() { return List.of(); }
        public Rel withInputs(List<Rel> in) { return this; }
    }
    record Filter(Rel in, Expr pred) implements Rel {
        public List<Col> out() { return in.out(); }
        public List<Rel> inputs() { return List.of(in); }
        public Rel withInputs(List<Rel> i) { return new Filter(i.get(0), pred); }
    }
    /** An entry whose expr is the very column it defines passes that column through. */
    record Project(Rel in, List<Col> cols, List<Expr> exprs) implements Rel {
        public List<Col> out() { return cols; }
        public List<Rel> inputs() { return List.of(in); }
        public Rel withInputs(List<Rel> i) { return new Project(i.get(0), cols, exprs); }
    }
    /** SEMI/ANTI output the left side; MARK adds a ternary mark column (TRUE if any on TRUE, else NULL if any NULL, else FALSE);
     *  SINGLE is LEFT that fails when a left row has two matches; ASOF kinds keep the closest right row by the one inequality in on. */
    enum JoinKind { INNER, LEFT, FULL, SEMI, ANTI, MARK, SINGLE, ASOF, ASOF_LEFT }
    /** dependent: the right input may refer to columns of the left (LATERAL); gone after unnesting. mark is null unless MARK. */
    record Join(JoinKind kind, Rel left, Rel right, Expr on, Col mark, boolean dependent) implements Rel {
        public List<Col> out() {
            if (kind == JoinKind.SEMI || kind == JoinKind.ANTI) return left.out();
            var r = new ArrayList<Col>(left.out());
            if (kind == JoinKind.MARK) r.add(mark); else r.addAll(right.out());
            return r;
        }
        public List<Rel> inputs() { return List.of(left, right); }
        public Rel withInputs(List<Rel> i) { return new Join(kind, i.get(0), i.get(1), on, mark, dependent); }
    }
    /** No keys: exactly one output row. No aggs: DISTINCT. */
    record Aggregate(Rel in, List<Col> keys, List<Expr> keyExprs, List<Col> aggCols, List<AggCall> aggs) implements Rel {
        public List<Col> out() { var r = new ArrayList<Col>(keys); r.addAll(aggCols); return r; }
        public List<Rel> inputs() { return List.of(in); }
        public Rel withInputs(List<Rel> i) { return new Aggregate(i.get(0), keys, keyExprs, aggCols, aggs); }
    }
    record Window(Rel in, List<Col> cols, List<WinCall> calls) implements Rel {
        public List<Col> out() { var r = new ArrayList<Col>(in.out()); r.addAll(cols); return r; }
        public List<Rel> inputs() { return List.of(in); }
        public Rel withInputs(List<Rel> i) { return new Window(i.get(0), cols, calls); }
    }
    record Sort(Rel in, List<SortKey> keys) implements Rel {
        public List<Col> out() { return in.out(); }
        public List<Rel> inputs() { return List.of(in); }
        public Rel withInputs(List<Rel> i) { return new Sort(i.get(0), keys); }
    }
    /** count < 0 means no limit. Over a Sort this is a top-N. */
    record Limit(Rel in, long count, long offset) implements Rel {
        public List<Col> out() { return in.out(); }
        public List<Rel> inputs() { return List.of(in); }
        public Rel withInputs(List<Rel> i) { return new Limit(i.get(0), count, offset); }
    }
    enum SetKind { UNION_ALL, INTERSECT, INTERSECT_ALL, EXCEPT, EXCEPT_ALL }
    /** Columns match by position and have equal types. INTERSECT and EXCEPT compare with IS NOT DISTINCT FROM. */
    record SetOp(SetKind kind, List<Col> cols, Rel left, Rel right) implements Rel {
        public List<Col> out() { return cols; }
        public List<Rel> inputs() { return List.of(left, right); }
        public Rel withInputs(List<Rel> i) { return new SetOp(kind, cols, i.get(0), i.get(1)); }
    }
    /** Expands lists (zipped, padded with NULL) or one map (two cols: key, value). ordinality (1-based) may be null. outer keeps rows with nothing to expand. */
    record Unnest(Rel in, List<Expr> lists, List<Col> cols, Col ordinality, boolean outer) implements Rel {
        public List<Col> out() { var r = new ArrayList<Col>(in.out()); r.addAll(cols); if (ordinality != null) r.add(ordinality); return r; }
        public List<Rel> inputs() { return List.of(in); }
        public Rel withInputs(List<Rel> i) { return new Unnest(i.get(0), lists, cols, ordinality, outer); }
    }
    /** A subplan computed once and read by several Shared nodes. The plan is replaced in place as it is optimised. */
    final class SharedDef {
        public final int id;
        public Rel plan;
        public SharedDef(int id, Rel plan) { this.id = id; this.plan = plan; }
    }
    /** cols[i] renames def.plan.out()[i]. */
    record Shared(SharedDef def, List<Col> cols) implements Rel {
        public List<Col> out() { return cols; }
        public List<Rel> inputs() { return List.of(); }
        public Rel withInputs(List<Rel> in) { return this; }
    }
    /** step reads the previous iteration through RecursiveRef(id). distinct: UNION rather than UNION ALL. Columns by position. */
    record Recursive(int id, List<Col> cols, Rel base, Rel step, boolean distinct) implements Rel {
        public List<Col> out() { return cols; }
        public List<Rel> inputs() { return List.of(base, step); }
        public Rel withInputs(List<Rel> i) { return new Recursive(id, cols, i.get(0), i.get(1), distinct); }
    }
    record RecursiveRef(int id, List<Col> cols) implements Rel {
        public List<Col> out() { return cols; }
        public List<Rel> inputs() { return List.of(); }
        public Rel withInputs(List<Rel> in) { return this; }
    }

    /** The expressions held directly by this node. */
    default List<Expr> exprs() {
        var r = new ArrayList<Expr>();
        switch (this) {
            case Scan s -> r.add(s.filter());
            case Values v -> v.rows().forEach(r::addAll);
            case Filter f -> r.add(f.pred());
            case Project p -> r.addAll(p.exprs());
            case Join j -> r.add(j.on());
            case Aggregate a -> {
                r.addAll(a.keyExprs());
                for (AggCall c : a.aggs()) {
                    r.addAll(c.args());
                    if (c.filter() != null) r.add(c.filter());
                    for (SortKey k : c.order()) r.add(k.e());
                }
            }
            case Window w -> {
                for (WinCall c : w.calls()) {
                    r.addAll(c.args());
                    if (c.filter() != null) r.add(c.filter());
                    r.addAll(c.partition());
                    for (SortKey k : c.order()) r.add(k.e());
                }
            }
            case Sort s -> { for (SortKey k : s.keys()) r.add(k.e()); }
            case Unnest u -> r.addAll(u.lists());
            case Limit l -> { }
            case SetOp s -> { }
            case Shared s -> { }
            case Recursive s -> { }
            case RecursiveRef s -> { }
        }
        return r;
    }
    /** Applies f bottom-up to every node of every expression of this node only. */
    default Rel mapExprs(UnaryOperator<Expr> f) {
        return switch (this) {
            case Scan s -> new Scan(s.table(), s.cols(), s.idx(), s.filter().map(f));
            case Values v -> new Values(v.cols(), v.rows().stream().map(x -> Expr.mapAll(x, f)).toList());
            case Filter n -> new Filter(n.in(), n.pred().map(f));
            case Project p -> new Project(p.in(), p.cols(), Expr.mapAll(p.exprs(), f));
            case Join j -> new Join(j.kind(), j.left(), j.right(), j.on().map(f), j.mark(), j.dependent());
            case Aggregate a -> new Aggregate(a.in(), a.keys(), Expr.mapAll(a.keyExprs(), f), a.aggCols(), a.aggs().stream().map(c -> Expr.map(c, f)).toList());
            case Window w -> new Window(w.in(), w.cols(), w.calls().stream().map(c -> Expr.map(c, f)).toList());
            case Sort s -> new Sort(s.in(), Expr.mapKeys(s.keys(), f));
            case Unnest u -> new Unnest(u.in(), Expr.mapAll(u.lists(), f), u.cols(), u.ordinality(), u.outer());
            case Limit l -> l;
            case SetOp s -> s;
            case Shared s -> s;
            case Recursive s -> s;
            case RecursiveRef s -> s;
        };
    }
    /** Every column defined anywhere in this subtree, and every column used; free = used - defined. */
    default Set<Col> free() {
        var used = new LinkedHashSet<Col>();
        var defined = new LinkedHashSet<Col>();
        scan(used, defined);
        used.removeAll(defined);
        return used;
    }
    private void scan(Set<Col> used, Set<Col> defined) {
        for (Rel i : inputs()) i.scan(used, defined);
        for (Expr e : exprs()) e.collect(used);
        defined.addAll(out());
        if (this instanceof Join j && (j.kind() == JoinKind.SEMI || j.kind() == JoinKind.ANTI || j.kind() == JoinKind.MARK)) defined.addAll(j.right().out());
    }
    default Rel mapInputs(UnaryOperator<Rel> f) {
        if (inputs().isEmpty()) return this;
        var r = new ArrayList<Rel>();
        for (Rel i : inputs()) r.add(f.apply(i));
        return withInputs(r);
    }
}
