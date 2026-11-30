package quernstone.ui;

import static quernstone.ui.PlanFacts.bytes;
import static quernstone.ui.PlanFacts.count;
import static quernstone.ui.PlanFacts.fmt;
import static quernstone.ui.PlanFacts.time;

import java.util.Comparator;
import java.util.List;
import quernstone.exec.Profile;

/** A measured plan as a 1440 x 900 page: an icicle whose block widths are operator time, on a dressed millstone. */
public final class PlanPage {
    private static final String SANS = "'Avenir Next','Gill Sans','Segoe UI',sans-serif", MONO = "ui-monospace,'SF Mono',Menlo,Consolas,monospace", SERIF = "'Iowan Old Style',Palatino,'Palatino Linotype',Georgia,serif";
    private static final int W = 1440, H = 900, M = 56, RAIL = 296, GAP = 40;
    private final StringBuilder s = new StringBuilder();
    private final PlanFacts.Op root;
    private final List<PlanFacts.Op> ops;
    private final long total;
    private final String sql;
    private final long wallNanos;
    private final int threads;

    private PlanPage(Profile p, String sql, long wallNanos, int threads) {
        root = PlanFacts.tree(p);
        ops = PlanFacts.flat(root);
        total = Math.max(1, root.total());
        this.sql = sql.strip().replaceAll(";\\s*$", "").replaceAll("(?i)^explain\\s+(analyze\\s+)?", "");
        this.wallNanos = wallNanos;
        this.threads = threads;
    }

    public static String svg(Profile p, String sql, long wallNanos, int threads) {
        PlanPage g = new PlanPage(p, sql, wallNanos, threads);
        g.draw();
        return g.s.toString();
    }

    public static String html(Profile p, String sql, long wallNanos, int threads) {
        PlanPage g = new PlanPage(p, sql, wallNanos, threads);
        g.draw();
        return """
            <!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
            <title>Quernstone plan</title><style>
            *{box-sizing:border-box}body{margin:0;background:#e4e0d7;color:#2b2a27;font-family:%s}
            .sheet svg{display:block;width:100%%;max-width:1440px;height:auto;margin:0 auto}
            .b{cursor:default}.b:hover .face{stroke:#2b2a27;stroke-width:2}
            .ledger{max-width:1440px;margin:0 auto;padding:28px 56px 72px}
            h1{display:none;font:500 34px/1.1 %s;margin:0 0 6px}h2{font:500 24px/1.2 %s;margin:0 0 18px}
            pre{font:13px/1.55 %s;white-space:pre-wrap;overflow-wrap:anywhere;margin:0 0 32px;max-width:100ch}
            .wrap{overflow-x:auto}table{border-collapse:collapse;width:100%%;font-size:14px;min-width:760px}
            th{font-weight:500;text-align:left;color:#6d675c;border-bottom:1.5px solid #2b2a27;padding:6px 16px 6px 0}
            td{border-bottom:1px solid #cbc5b8;padding:8px 16px 8px 0;vertical-align:top}td.n,th.n{text-align:right;font-family:%s;font-size:13px;white-space:nowrap}
            td small{display:block;color:#6d675c;font-family:%s;font-size:12px;overflow-wrap:anywhere}
            .cards{display:none}
            @media(max-width:760px){.sheet,.wrap,.ledger h2{display:none}h1{display:block}.ledger{padding:24px 16px 48px}.cards{display:block}
            .card{background:#f3f0e9;padding:10px 12px;margin:0 0 8px}.card b{font-weight:600}.card i{font-style:normal;float:right;font:13px %s}
            .card p{margin:4px 0 0;font:12px/1.5 %s;color:#5c574d;overflow-wrap:anywhere}.track{height:4px;background:#d8d2c5;margin-top:8px}.track u{display:block;height:4px;background:#c08a2c}}
            </style></head><body><div class="sheet">""".formatted(SANS, SERIF, SERIF, MONO, MONO, MONO, MONO, MONO)
            + g.s + "</div><main class=\"ledger\"><h1>Plan, as measured</h1><h2>Query</h2><pre>" + esc(g.sql) + "</pre><h2>Every operator</h2>" + g.table() + g.cards() + "</main></body></html>";
    }

    private String table() {
        var t = new StringBuilder("<div class=\"wrap\"><table><tr><th>Operator</th><th class=\"n\">Own time</th><th class=\"n\">Rows out</th><th class=\"n\">Estimated</th><th>Notes</th></tr>");
        for (PlanFacts.Op o : ops)
            t.append("<tr><td style=\"padding-left:").append(o.depth() * 18).append("px\">").append(esc(o.p().name)).append("<small>").append(esc(PlanText.clip(o.p().detail, 220)))
                .append("</small></td><td class=\"n\">").append(time(o.self())).append("</td><td class=\"n\">").append(count(o.rows())).append("</td><td class=\"n\">")
                .append(o.p().estRows < 0 ? "" : count(o.p().estRows)).append("</td><td><small>").append(esc(notes(o))).append("</small></td></tr>");
        return t.append("</table></div>").toString();
    }
    private String cards() {
        var t = new StringBuilder("<div class=\"cards\">");
        for (PlanFacts.Op o : ops)
            t.append("<div class=\"card\" style=\"margin-left:").append(Math.min(o.depth(), 6) * 8).append("px\"><i>").append(time(o.self())).append("</i><b>").append(esc(o.p().name)).append("</b><p>")
                .append(esc(PlanText.clip(o.p().detail, 160))).append("</p><p>").append(count(o.rows())).append(" rows").append(o.p().estRows < 0 ? "" : ", " + PlanFacts.error(o))
                .append(notes(o).isEmpty() ? "" : "; " + esc(notes(o))).append("</p><div class=\"track\"><u style=\"width:").append(fmt("%.1f", 100.0 * o.self() / total)).append("%\"></u></div></div>");
        return t.append("</div>").toString();
    }
    private static String notes(PlanFacts.Op o) {
        String n = o.p().note;
        long sp = o.p().spilledBytes.sum();
        return sp == 0 ? n : (n.isEmpty() ? "" : n + "; ") + "spilled " + bytes(sp);
    }

    private void draw() {
        s.append(fmt("<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 %d %d\" width=\"%d\" height=\"%d\" role=\"img\" aria-label=\"Measured query plan\">", W, H, W, H));
        s.append("<defs><linearGradient id=\"bg\" x1=\"0\" y1=\"0\" x2=\"0.35\" y2=\"1\"><stop offset=\"0\" stop-color=\"#efece5\"/><stop offset=\"1\" stop-color=\"#e1dcd2\"/></linearGradient>"
            + "<clipPath id=\"sheet\"><rect width=\"1440\" height=\"900\"/></clipPath></defs><rect width=\"1440\" height=\"900\" fill=\"url(#bg)\"/><g clip-path=\"url(#sheet)\">");
        millstone(690, 830, 500);
        header();
        icicle();
        rail();
        s.append("</g></svg>");
    }

    /** The dressing of a runner stone: ten harps of parallel furrows between the eye and the skirt. */
    private void millstone(double cx, double cy, double r) {
        s.append("<g fill=\"none\" stroke=\"#b9b1a2\" stroke-opacity=\".5\">");
        for (double k : new double[] {1, .972, .30, .16, .145}) s.append(fmt("<circle cx=\"%.1f\" cy=\"%.1f\" r=\"%.1f\" stroke-width=\"%.1f\"/>", cx, cy, r * k, k == 1 ? 2.5 : 1.2));
        int harps = 10;
        for (int h = 0; h < harps; h++) {
            double a = 2 * Math.PI * h / harps, step = 2 * Math.PI / harps;
            double dx = Math.cos(a), dy = Math.sin(a), nx = -dy, ny = dx;
            for (int f = 0; f < 6; f++) {
                double off = r * (.10 + f * .085);
                double out = Math.sqrt(Math.max(0, r * r * .945 - off * off));
                double limit = off / Math.tan(step + .16), in = Math.max(f == 0 ? Math.sqrt(Math.max(0, r * r * .09 - off * off)) : 0, limit);
                if (out - in < r * .05) continue;
                s.append(fmt("<path d=\"M%.1f %.1fL%.1f %.1f\" stroke-width=\"%.1f\"/>", cx + dx * in + nx * off, cy + dy * in + ny * off, cx + dx * out + nx * off, cy + dy * out + ny * off, f == 0 ? 3.2 : 1.6));
            }
        }
        s.append("</g>");
    }

    private void header() {
        s.append(fmt("<g transform=\"translate(%d 44)\"><circle cx=\"15\" cy=\"15\" r=\"14\" fill=\"none\" stroke=\"#2b2a27\" stroke-width=\"1.8\"/><circle cx=\"15\" cy=\"15\" r=\"3.4\" fill=\"#c08a2c\"/>", M));
        for (int i = 0; i < 8; i++) {
            double a = i * Math.PI / 4;
            s.append(fmt("<path d=\"M%.1f %.1fL%.1f %.1f\" stroke=\"#2b2a27\" stroke-width=\"1.3\"/>", 15 + 6 * Math.cos(a), 15 + 6 * Math.sin(a), 15 + 12.4 * Math.cos(a + .5), 15 + 12.4 * Math.sin(a + .5)));
        }
        s.append("</g>");
        text(M + 42, 68, 27, SERIF, 500, "#2b2a27", "Quernstone");
        text(M + 198, 67, 15, SANS, 400, "#6d675c", "plan, as measured");
        double y = 104;
        for (String line : sqlLines(6, 128)) { text(M, y, 13, MONO, 400, "#4a463f", line); y += 19; }
    }
    private List<String> sqlLines(int max, int width) {
        var out = new java.util.ArrayList<String>();
        for (String raw : sql.split("\n")) {
            String line = raw.stripTrailing();
            while (line.length() > width) {
                int cut = line.lastIndexOf(' ', width);
                if (cut < width / 2) cut = width;
                out.add(line.substring(0, cut));
                line = "    " + line.substring(cut).stripLeading();
            }
            if (!line.isBlank()) out.add(line);
        }
        if (out.size() <= max) return out;
        var cut = new java.util.ArrayList<>(out.subList(0, max));
        cut.set(max - 1, PlanText.clip(cut.get(max - 1), width - 2) + " …");
        return cut;
    }

    private static int depth(PlanFacts.Op o) { int d = 0; for (PlanFacts.Op c : o.children()) d = Math.max(d, depth(c)); return d + 1; }
    private double top() { return 104 + Math.min(6, sqlLines(6, 128).size()) * 19 + 18; }

    private void icicle() {
        double top = top(), rowH = Math.min(112, (H - 62 - top) / depth(root));
        block(root, M, top, W - 2 * M - RAIL - GAP, rowH);
        double y = H - 30;
        text(M, y, 12.5, SANS, 400, "#6d675c", "A wider block holds more of the time, with a floor so quick operators stay readable. Deeper wheat and a longer bar mean more time of its own.");
    }

    /** Subtrees get width by time, with a floor so that quick operators stay readable. */
    private void block(PlanFacts.Op o, double x, double y, double w, double h) {
        double share = (double) o.self() / total;
        s.append("<g class=\"b\"><title>").append(esc(o.p().name + "  " + o.p().detail + "\n" + time(o.self()) + " own, " + time(o.total()) + " with inputs\n" + count(o.rows()) + " rows, " + PlanFacts.error(o) + (notes(o).isEmpty() ? "" : "\n" + notes(o)))).append("</title>");
        s.append(fmt("<rect class=\"face\" x=\"%.1f\" y=\"%.1f\" width=\"%.1f\" height=\"%.1f\" rx=\"2\" fill=\"%s\" stroke=\"#bcb4a4\" stroke-width=\"1\"/>", x + 1.5, y + 1.5, Math.max(2, w - 3), h - 3, grain(share)));
        double own = o.total() == 0 ? 0 : (double) o.self() / o.total();
        s.append(fmt("<rect x=\"%.1f\" y=\"%.1f\" width=\"%.1f\" height=\"4\" fill=\"#2b2a27\" fill-opacity=\".8\"/>", x + 1.5, y + h - 5.5, Math.max(0, (w - 3) * own)));
        double pad = 12, room = w - 2 * pad - 3;
        if (room > 22) {
            String t = time(o.self());
            boolean side = room > 150;
            text(x + pad, y + 24, 15, SANS, 600, "#2b2a27", fit(o.p().name, side ? room - t.length() * 8.2 - 10 : room, 8));
            if (side) end(x + w - pad, y + 24, 13.5, MONO, "#2b2a27", t);
            else if (h > 76) text(x + pad, y + h - 18, 12, MONO, 400, "#2b2a27", fit(t, room, 7.3));
            String line = count(o.rows()) + " rows";
            String err = PlanFacts.error(o), n = notes(o);
            if (!err.isEmpty()) line += ", " + err;
            if (!n.isEmpty()) line += ", " + n;
            double e = o.error();
            boolean bad = !Double.isNaN(e) && (e > 10 || e < .1), tall = h > 74, beside = !tall && room > 400;
            String ink = bad ? "#8a3b1c" : "#5c574d", aside = fit(line, room * .6, 7.25);
            if (h > 46 && room > 60) text(x + pad, y + 43, 12, MONO, 400, "#4a463f", fit(o.p().detail, beside ? room - aside.length() * 7.25 - 24 : room, 7.25));
            if (tall && room > 110) text(x + pad, y + 61, 12, SANS, bad ? 600 : 400, ink, fit(line, room, 6.1));
            if (h > 46 && beside) end(x + w - pad, y + 43, 12, MONO, ink, aside);
        }
        s.append("</g>");
        if (o.children().isEmpty()) return;
        double avail = w * (o.total() == 0 ? 1 : Math.max(.72, 1 - own * .35)), floor = Math.min(avail / o.children().size(), 136), weight = 0;
        for (PlanFacts.Op c : o.children()) weight += c.total();
        double spare = avail - floor * o.children().size(), cx = x;
        for (PlanFacts.Op c : o.children()) {
            double cw = floor + spare * (weight == 0 ? 1.0 / o.children().size() : c.total() / weight);
            block(c, cx, y + h, cw, h);
            cx += cw;
        }
    }
    /** Flour to toasted wheat. */
    private static String grain(double share) {
        double t = Math.min(1, Math.sqrt(share) * 1.25);
        int[][] stops = {{247, 244, 237}, {240, 222, 178}, {217, 164, 65}};
        double k = t * 2;
        int i = Math.min(1, (int) k);
        k -= i;
        int[] c = new int[3];
        for (int j = 0; j < 3; j++) c[j] = (int) Math.round(stops[i][j] + (stops[i + 1][j] - stops[i][j]) * k);
        return fmt("#%02x%02x%02x", c[0], c[1], c[2]);
    }

    private void rail() {
        double x = W - M - RAIL, y = 76;
        s.append(fmt("<rect x=\"%.1f\" y=\"36\" width=\"%d\" height=\"%d\" rx=\"3\" fill=\"#2b2a27\"/>", x, RAIL, H - 72));
        double ix = x + 24, iw = RAIL - 48;
        text(ix, y, 14, SANS, 400, "#b9b1a2", "Elapsed");
        text(ix, y + 48, 46, SERIF, 400, "#f3f0e9", time(wallNanos));
        long spill = ops.stream().mapToLong(o -> o.p().spilledBytes.sum()).sum();
        y += 84;
        String[][] facts = {{"Result", count(root.rows()) + (root.rows() == 1 ? " row" : " rows")}, {"Operator time", time(root.total())}, {"Workers", String.valueOf(threads)}, {"Spilled", spill == 0 ? "nothing" : bytes(spill)}, {"Worst estimate", worst()}};
        for (String[] f : facts) {
            text(ix, y, 13.5, SANS, 400, "#b9b1a2", f[0]);
            end(ix + iw, y, 13, MONO, "#f3f0e9", f[1]);
            s.append(fmt("<path d=\"M%.1f %.1fh%.1f\" stroke=\"#4a463f\"/>", ix, y + 11, iw));
            y += 32;
        }
        y += 24;
        text(ix, y, 19, SERIF, 400, "#f3f0e9", "Where the time goes");
        y += 34;
        var heavy = ops.stream().sorted(Comparator.comparingLong(PlanFacts.Op::self).reversed()).limit(8).toList();
        for (PlanFacts.Op o : heavy) {
            if (y > H - 76) break;
            double sh = (double) o.self() / total;
            text(ix, y, 13.5, SANS, 500, "#f3f0e9", fit(o.p().name, iw - 62, 7.6));
            text(ix, y + 30, 11, MONO, 400, "#9d9586", fit(o.p().detail, iw, 6.7));
            end(ix + iw, y, 13, MONO, "#e2b458", fmt("%.1f%%", sh * 100));
            s.append(fmt("<rect x=\"%.1f\" y=\"%.1f\" width=\"%.1f\" height=\"5\" fill=\"#45413a\"/><rect x=\"%.1f\" y=\"%.1f\" width=\"%.1f\" height=\"5\" fill=\"#d9a441\"/>", ix, y + 10, iw, ix, y + 10, Math.max(1, iw * sh)));
            y += 58;
        }
    }
    private String worst() {
        double w = 1;
        for (PlanFacts.Op o : ops) { double e = o.error(); if (!Double.isNaN(e)) w = Math.max(w, Math.max(e, 1 / e)); }
        return fmt(w >= 100 ? "%.0fx off" : "%.1fx off", w);
    }

    private void text(double x, double y, double size, String font, int weight, String fill, String t) {
        s.append(fmt("<text xml:space=\"preserve\" x=\"%.1f\" y=\"%.1f\" font-family=\"%s\" font-size=\"%.1f\" font-weight=\"%d\" fill=\"%s\">%s</text>", x, y, font, size, weight, fill, esc(t)));
    }
    private void end(double x, double y, double size, String font, String fill, String t) {
        s.append(fmt("<text x=\"%.1f\" y=\"%.1f\" text-anchor=\"end\" font-family=\"%s\" font-size=\"%.1f\" fill=\"%s\">%s</text>", x, y, font, size, fill, esc(t)));
    }
    private static String fit(String t, double room, double perChar) { return PlanText.clip(t, (int) Math.max(1, room / perChar)); }
    private static String esc(String t) {
        var b = new StringBuilder();
        t.codePoints().forEach(c -> {
            switch (c) {
                case '&' -> b.append("&amp;");
                case '<' -> b.append("&lt;");
                case '>' -> b.append("&gt;");
                case '"' -> b.append("&quot;");
                default -> b.appendCodePoint(c >= 32 && c != 127 && c != 0xFFFE && c != 0xFFFF && !(c >= 0xD800 && c < 0xE000) || c == '\n' || c == '\t' ? c : ' ');
            }
        });
        return b.toString();
    }
}
