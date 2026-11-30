package quernstone.ui;

import java.util.List;
import quernstone.exec.Profile;

/** Plan trees for the terminal. */
public final class PlanText {
    private final boolean colour;
    private final boolean analysed;
    private final StringBuilder sb = new StringBuilder();

    private PlanText(boolean colour, boolean analysed) { this.colour = colour; this.analysed = analysed; }

    /** Colours are left out when NO_COLOR is set or the output is not a terminal. */
    public static boolean wantColour() {
        String no = System.getenv("NO_COLOR");
        return (no == null || no.isEmpty()) && System.console() != null && !"dumb".equals(System.getenv("TERM"));
    }

    public static String render(Profile root, boolean analysed, boolean colour) {
        PlanText t = new PlanText(colour, analysed);
        PlanFacts.Op op = PlanFacts.tree(root);
        long all = Math.max(1, op.total());
        t.node(op, "", "", all);
        if (analysed) {
            long spill = PlanFacts.flat(op).stream().mapToLong(o -> o.p().spilledBytes.sum()).sum();
            t.sb.append(t.c(STONE, "operator time " + PlanFacts.time(op.total()) + (spill > 0 ? "   spilled " + PlanFacts.bytes(spill) : ""))).append('\n');
        }
        return t.sb.toString();
    }

    private static final String WHEAT = "38;5;179", TOAST = "1;38;5;172", STONE = "38;5;245", INK = "1", BRAN = "38;5;130";
    private String c(String code, String s) { return colour ? "\u001b[" + code + "m" + s + "\u001b[0m" : s; }

    private void node(PlanFacts.Op o, String first, String rest, long all) {
        double share = (double) o.self() / all;
        sb.append(c(STONE, first));
        if (analysed) sb.append(bar(share)).append(' ').append(c(share > 0.25 ? TOAST : STONE, String.format("%4.1f%%", share * 100))).append("  ");
        sb.append(c(INK, o.p().name));
        if (!o.p().detail.isEmpty()) sb.append("  ").append(c(STONE, clip(o.p().detail, 88)));
        sb.append('\n');
        boolean kids = !o.children().isEmpty();
        String pad = rest + (kids ? "│ " : "  ");
        var facts = new StringBuilder();
        if (analysed) {
            facts.append(PlanFacts.time(o.self())).append(" · ").append(PlanFacts.count(o.rows())).append(" rows");
            if (o.p().estRows >= 0) facts.append(" (est. ").append(PlanFacts.count(o.p().estRows)).append(")");
            if (o.p().spilledBytes.sum() > 0) facts.append(" · spilled ").append(PlanFacts.bytes(o.p().spilledBytes.sum()));
        } else if (o.p().estRows >= 0) facts.append("est. ").append(PlanFacts.count(o.p().estRows)).append(" rows");
        if (!facts.isEmpty() || !o.p().note.isEmpty()) {
            double e = o.error();
            boolean bad = analysed && !Double.isNaN(e) && (e > 10 || e < 0.1);
            sb.append(c(STONE, pad)).append(c(bad ? BRAN : STONE, facts.toString()));
            if (!o.p().note.isEmpty()) sb.append(facts.isEmpty() ? "" : "  ").append(c(WHEAT, o.p().note));
            sb.append('\n');
        }
        List<PlanFacts.Op> ch = o.children();
        for (int i = 0; i < ch.size(); i++) {
            boolean last = i == ch.size() - 1;
            node(ch.get(i), rest + (last ? "└─ " : "├─ "), rest + (last ? "   " : "│  "), all);
        }
    }
    private String bar(double share) {
        String parts = " ▏▎▍▌▋▊▉█";
        int eighths = (int) Math.round(Math.min(1, share) * 64);
        var b = new StringBuilder();
        for (int i = 0; i < 8; i++) { int k = Math.max(0, Math.min(8, eighths - i * 8)); b.append(k == 0 ? "·" : parts.substring(k, k + 1)); }
        return c(share > 0.25 ? TOAST : WHEAT, b.toString());
    }
    static String clip(String s, int max) {
        s = s.replaceAll("\\s+", " ");
        return s.length() <= max ? s : s.substring(0, Math.max(1, max - 1)) + "…";
    }
}
