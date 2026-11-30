package quernstone.opt;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import quernstone.plan.Expr;
import quernstone.plan.Expr.*;
import quernstone.plan.Ids;
import quernstone.plan.Rel;
import quernstone.plan.Rel.*;

/** Finds identical subtrees (up to column ids) and computes each once. */
final class CommonSubplan {
    private final Map<String, Integer> seen = new HashMap<>();
    private final Map<String, SharedDef> defs = new HashMap<>();
    private final IdentityHashMap<Rel, String> prints = new IdentityHashMap<>();
    private int found;

    static Rel share(Rel r, List<String> trace) {
        var c = new CommonSubplan();
        c.count(r);
        Rel n = c.replace(r);
        if (c.found > 0) trace.add("common_subplan: " + c.found + " subplans read from a shared result");
        return n;
    }
    private static boolean candidate(Rel r) {
        return (r instanceof Aggregate || r instanceof Join) && reads(r) && !RelUtil.hasVolatile(r) && r.free().isEmpty() && !recursion(r);
    }
    private static boolean reads(Rel r) {
        if (r instanceof Scan) return true;
        return r.inputs().stream().anyMatch(CommonSubplan::reads);
    }
    private static boolean recursion(Rel r) {
        return r instanceof RecursiveRef || r instanceof Recursive || r.inputs().stream().anyMatch(CommonSubplan::recursion);
    }
    private void count(Rel r) {
        if (candidate(r)) {
            String p = print(r);
            prints.put(r, p);
            if (seen.merge(p, 1, Integer::sum) > 1) return;
        }
        r.inputs().forEach(this::count);
    }
    private Rel replace(Rel r) {
        String p = prints.get(r);
        if (p != null && seen.get(p) > 1) {
            SharedDef d = defs.get(p);
            if (d == null) {
                d = new SharedDef(Ids.next(), RelCopy.fresh(r));
                defs.put(p, d);
            }
            found++;
            return new Shared(d, r.out());
        }
        return r.mapInputs(this::replace);
    }

    private static String print(Rel r) {
        var ids = new HashMap<Col, Integer>();
        var sb = new StringBuilder();
        print(r, ids, sb);
        return sb.toString();
    }
    private static int id(Col c, Map<Col, Integer> ids) { return ids.computeIfAbsent(c, k -> ids.size()); }
    private static void print(Rel r, Map<Col, Integer> ids, StringBuilder sb) {
        sb.append(r.getClass().getSimpleName()).append('(');
        for (Rel i : r.inputs()) print(i, ids, sb);
        switch (r) {
            case Scan s -> sb.append(System.identityHashCode(s.table())).append(s.table().name()).append(java.util.Arrays.toString(s.idx()));
            case Values v -> sb.append(v.rows().size()).append('x').append(v.cols().size());
            case Join j -> sb.append(j.kind());
            case Aggregate a -> { for (AggCall c : a.aggs()) sb.append(c.fn()).append(c.distinct()).append(c.args().size()).append(c.filter() != null).append(c.type()).append(keys(c.order())); }
            case Window w -> { for (WinCall c : w.calls()) sb.append(c.fn()).append(c.args().size()).append(c.filter() != null).append(c.partition().size()).append(keys(c.order())).append(c.frame()).append(c.ignoreNulls()).append(c.type()); }
            case Sort s -> sb.append(keys(s.keys()));
            case Limit l -> sb.append(l.count()).append('/').append(l.offset());
            case SetOp s -> sb.append(s.kind());
            case Unnest u -> sb.append(u.lists().size()).append(u.cols().size()).append(u.ordinality() != null).append(u.outer());
            case Shared s -> sb.append(System.identityHashCode(s.def()));
            default -> { }
        }
        if (r instanceof Scan s) for (Col c : s.cols()) sb.append('$').append(id(c, ids));
        for (Expr e : r.exprs()) { sb.append(';'); print(e, ids, sb); }
        for (Col c : r.out()) sb.append('$').append(id(c, ids)).append(c.type());
        sb.append(')');
    }
    private static String keys(List<SortKey> ks) {
        var sb = new StringBuilder("[");
        for (SortKey k : ks) sb.append(k.desc() ? 'd' : 'a').append(k.nullsFirst() ? 'f' : 'l');
        return sb.append(']').toString();
    }
    private static void print(Expr e, Map<Col, Integer> ids, StringBuilder sb) {
        switch (e) {
            case Col c -> sb.append('$').append(id(c, ids));
            case Const c -> sb.append(c.type()).append(':').append(c.value() instanceof String s ? "'" + s.replace("'", "''") + "'" : String.valueOf(c.value()));
            case Call c -> sb.append(c.fn()).append('/').append(c.args().size()).append(c.type());
            case Case c -> sb.append("case").append(c.whens().size()).append(c.type());
            case Cast c -> sb.append("cast").append(c.type()).append(c.lenient());
            case Subquery s -> throw new IllegalStateException("subquery after unnesting");
        }
        sb.append('(');
        for (Expr x : e.children()) { print(x, ids, sb); sb.append(','); }
        sb.append(')');
    }
}
