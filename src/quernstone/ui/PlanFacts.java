package quernstone.ui;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import quernstone.exec.Profile;

/** Numbers derived from a profile, shared by the terminal and page renderers. */
public final class PlanFacts {
    /** One operator with its depth, own time and the time of its whole subtree. */
    public record Op(Profile p, int depth, long self, long total, List<Op> children) {
        public long rows() { return p.rowsOut.sum(); }
        /** Actual over estimated rows, both clamped to at least one; NaN without an estimate. */
        public double error() { return p.estRows < 0 ? Double.NaN : Math.max(1, rows()) / Math.max(1, p.estRows); }
    }
    private PlanFacts() { }

    public static Op tree(Profile p) { return tree(p, 0); }
    private static Op tree(Profile p, int depth) {
        var kids = new ArrayList<Op>();
        long self = Math.max(0, p.cpuNanos.sum()), total = self;
        for (Profile c : p.children) { Op k = tree(c, depth + 1); kids.add(k); total += k.total; }
        return new Op(p, depth, self, total, kids);
    }
    public static List<Op> flat(Op root) {
        var r = new ArrayList<Op>();
        walk(root, r);
        return r;
    }
    private static void walk(Op o, List<Op> r) { r.add(o); for (Op c : o.children) walk(c, r); }

    public static String time(long nanos) {
        double ms = nanos / 1e6;
        return ms >= 1000 ? fmt("%.2f s", ms / 1000) : ms >= 100 ? fmt("%.0f ms", ms) : ms >= 1 ? fmt("%.1f ms", ms) : fmt("%.0f µs", ms * 1000);
    }
    public static String count(double n) {
        return n >= 1e9 ? fmt("%.2fB", n / 1e9) : n >= 1e6 ? fmt("%.2fM", n / 1e6) : n >= 1e4 ? fmt("%.1fk", n / 1e3) : fmt("%.0f", n);
    }
    public static String bytes(long n) {
        return n >= 1 << 30 ? fmt("%.2f GB", n / 1073741824.0) : n >= 1 << 20 ? fmt("%.1f MB", n / 1048576.0) : n >= 1024 ? fmt("%.1f kB", n / 1024.0) : n + " B";
    }
    /** "exact", "3.2x more" or "5x fewer" rows than estimated. */
    public static String error(Op o) {
        double e = o.error();
        if (Double.isNaN(e)) return "";
        if (e > 0.91 && e < 1.1) return "as estimated";
        double r = e >= 1 ? e : 1 / e;
        return fmt(r >= 100 ? "%.0fx" : "%.1fx", r) + (e >= 1 ? " more than est." : " fewer than est.");
    }
    static String fmt(String f, Object... a) { return String.format(Locale.ROOT, f, a); }
}
