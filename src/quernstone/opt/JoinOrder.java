package quernstone.opt;

import static quernstone.opt.RelUtil.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import quernstone.plan.Expr;
import quernstone.plan.Expr.*;
import quernstone.plan.Rel;
import quernstone.plan.Rel.*;

/**
 * Enumerates join trees of one inner-join region with DPhyp (Moerkotte and Neumann, "Dynamic Programming Strikes Back").
 * Relations are bits of a long; a predicate over several relations is a hyperedge. Each connected subgraph and complement
 * pair is handed to the memo, so every valid bushy tree without needless cross products is considered exactly once.
 */
public final class JoinOrder {
    record Edge(long l, long r) { }
    record Pred(Expr e, long rels) { }
    public interface Sink { void pair(long a, long b); }

    final List<Rel> leaves;
    final List<Pred> preds = new ArrayList<>();
    private final List<Edge> edges = new ArrayList<>();
    private Sink sink;
    private java.util.function.LongPredicate known;
    private int budget;

    public JoinOrder(List<Rel> leaves, List<Expr> on) {
        this.leaves = leaves;
        Map<Col, Integer> owner = new HashMap<>();
        for (int i = 0; i < leaves.size(); i++) for (Col c : leaves.get(i).out()) owner.put(c, i);
        for (Expr e : on) {
            long s = rels(e.cols(), owner);
            preds.add(new Pred(e, s));
            if (Long.bitCount(s) < 2) continue;
            if (e instanceof Call c && c.args().size() == 2) {
                long a = rels(c.args().get(0).cols(), owner), b = rels(c.args().get(1).cols(), owner);
                if (a != 0 && b != 0 && (a & b) == 0) { edges.add(new Edge(a, b)); continue; }
            }
            for (long m = s; m != 0; m &= m - 1) {
                long one = m & -m;
                if (Long.bitCount(s) > 2 || one == (s & -s)) edges.add(new Edge(one, s & ~one));
            }
        }
        connect();
    }
    private static long rels(Set<Col> cols, Map<Col, Integer> owner) {
        long s = 0;
        for (Col c : cols) s |= 1L << owner.get(c);
        return s;
    }
    /** Components no predicate connects are joined by artificial hyperedges (cross products). */
    private void connect() {
        int n = leaves.size();
        long all = n == 64 ? -1 : (1L << n) - 1;
        var comps = new ArrayList<Long>();
        long left = all;
        while (left != 0) {
            long c = left & -left;
            for (boolean grew = true; grew;) {
                grew = false;
                for (Edge e : edges) {
                    long u = e.l | e.r;
                    if ((u & c) != 0 && (u & ~c) != 0) { c |= u; grew = true; }
                }
            }
            comps.add(c);
            left &= ~c;
        }
        for (int i = 0; i < comps.size(); i++) for (int j = i + 1; j < comps.size(); j++) edges.add(new Edge(comps.get(i), comps.get(j)));
    }

    /** Emits pairs in an order where both parts were built before. known tells whether a set has a plan. Returns false when the work limit is hit. */
    public boolean enumerate(java.util.function.LongPredicate known, Sink sink) {
        this.sink = sink;
        this.known = known;
        budget = 60_000;
        int n = leaves.size();
        for (int v = n - 1; v >= 0 && budget > 0; v--) {
            long s = 1L << v;
            emitCsg(s);
            csgRec(s, s | (s - 1));
        }
        return budget > 0;
    }
    private void csgRec(long s1, long x) {
        long nb = neighbours(s1, x);
        for (long n = nb & -nb; n != 0 && budget > 0; n = nb & (n - nb)) if (known.test(s1 | n)) emitCsg(s1 | n);
        for (long n = nb & -nb; n != 0 && budget > 0; n = nb & (n - nb)) csgRec(s1 | n, x | nb);
    }
    private void emitCsg(long s1) {
        long x = s1 | ((s1 & -s1) - 1);
        long nb = neighbours(s1, x);
        for (long rest = nb; rest != 0 && budget > 0;) {
            long v = Long.highestOneBit(rest);
            rest &= ~v;
            if (connected(s1, v)) emit(s1, v);
            cmpRec(s1, v, x | (nb & (v | (v - 1))));
        }
    }
    private void cmpRec(long s1, long s2, long x) {
        long nb = neighbours(s2, x);
        for (long n = nb & -nb; n != 0 && budget > 0; n = nb & (n - nb)) if (known.test(s2 | n) && connected(s1, s2 | n)) emit(s1, s2 | n);
        for (long n = nb & -nb; n != 0 && budget > 0; n = nb & (n - nb)) cmpRec(s1, s2 | n, x | nb);
    }
    private void emit(long a, long b) {
        budget--;
        sink.pair(a, b);
    }
    private boolean connected(long a, long b) {
        for (Edge e : edges) {
            if ((e.l & ~a) == 0 && (e.r & ~b) == 0 || (e.r & ~a) == 0 && (e.l & ~b) == 0) return true;
        }
        return false;
    }
    /** The representative (lowest bit) of every hypernode reachable from s outside x. */
    private long neighbours(long s, long x) {
        long r = 0;
        for (Edge e : edges) {
            if ((e.l & ~s) == 0 && (e.r & (s | x)) == 0) r |= e.r & -e.r;
            if ((e.r & ~s) == 0 && (e.l & (s | x)) == 0) r |= e.l & -e.l;
        }
        return r;
    }
    /** Predicates first applicable when a and b come together. */
    List<Expr> between(long a, long b) {
        var r = new ArrayList<Expr>();
        for (Pred p : preds) {
            if ((p.rels & ~(a | b)) == 0 && (p.rels & ~a) != 0 && (p.rels & ~b) != 0) r.add(p.e);
            else if (p.rels == 0 && Long.bitCount(a | b) == leaves.size()) r.add(p.e);
        }
        return r;
    }
    /** Collects an inner-join region: its leaves and all its predicates. */
    static void collect(Rel r, List<Rel> leaves, List<Expr> on) {
        if (r instanceof Join j && j.kind() == JoinKind.INNER && !j.dependent()) {
            collect(j.left(), leaves, on);
            collect(j.right(), leaves, on);
            on.addAll(Expr.conjuncts(j.on()));
        } else {
            leaves.add(r);
        }
    }
    /** Moves predicates over a single leaf onto that leaf; the join graph only sees what connects relations. */
    static void absorb(List<Rel> leaves, List<Expr> on) {
        on.removeIf(e -> {
            Set<Col> need = e.cols();
            if (need.isEmpty()) return false;
            for (int i = 0; i < leaves.size(); i++) {
                if (!leaves.get(i).out().containsAll(need)) continue;
                leaves.set(i, new Filter(leaves.get(i), e));
                return true;
            }
            return false;
        });
    }
}
