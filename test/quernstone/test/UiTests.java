package quernstone.test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import javax.xml.parsers.DocumentBuilderFactory;
import quernstone.exec.Profile;
import quernstone.ui.PlanFacts;
import quernstone.ui.PlanPage;
import quernstone.ui.PlanText;

/** Plan rendering: totals, escaping and well-formed output. */
final class UiTests {
    static Profile op(String name, String detail, long ms, long rows, double est, Profile... kids) {
        Profile p = new Profile(name, detail);
        p.cpuNanos.add(ms * 1_000_000);
        p.rowsOut.add(rows);
        p.estRows = est;
        p.children.addAll(java.util.List.of(kids));
        return p;
    }
    static Profile sample() {
        Profile scan = op("Scan", "delivery", 410, 1_000_000, 1_000_000);
        scan.note = "bloom rejected 812.4k rows";
        Profile agg = op("Aggregate", "family, river", 240, 25, 60,
            op("Hash join", "x.grain_id = g.grain_id", 180, 91_200, 140_000,
                op("Hash join", "x.grower_id = w.grower_id", 320, 187_600, 12_000, scan, op("Scan", "grower [region in <'Fen'>]", 6, 6_700, 6_600)),
                op("Scan", "grain & more", 1, 4, 4)));
        agg.spilledBytes.add(38 << 20);
        return op("Sort", "value desc", 2, 25, 60, agg);
    }
    static void all() {
        T.test("ui: plan text lists every operator with shares", () -> {
            String t = PlanText.render(sample(), true, false);
            T.check(t.contains("└─") && t.contains("bloom rejected") && t.contains("spilled 38.0 MB"), t);
            T.eq(7L, (long) PlanFacts.flat(PlanFacts.tree(sample())).size());
            T.check(!t.contains("\u001b"), "no escapes without colour");
            T.check(PlanText.render(sample(), true, true).contains("\u001b["), "escapes with colour");
        });
        T.test("ui: estimate error wording", () -> {
            T.eq("as estimated", PlanFacts.error(PlanFacts.tree(op("a", "", 1, 100, 100))));
            T.eq("4.0x more than est.", PlanFacts.error(PlanFacts.tree(op("a", "", 1, 400, 100))));
            T.eq("10.0x fewer than est.", PlanFacts.error(PlanFacts.tree(op("a", "", 1, 10, 100))));
            T.eq("", PlanFacts.error(PlanFacts.tree(op("a", "", 1, 10, -1))));
        });
        T.test("ui: SVG is well formed, hostile text stays text", () -> {
            Profile p = op("Scan <script>", "a & b \" ]]> \u0001 \ud800", 5, 1, 1);
            for (Profile x : new Profile[] {sample(), p}) {
                String svg = PlanPage.svg(x, "select '<script>' -- & \u0002", 12_000_000, 4);
                DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(new ByteArrayInputStream(svg.getBytes(StandardCharsets.UTF_8)));
                T.check(!PlanPage.html(x, "select '<script>'", 1, 1).contains("<script"), "escaped");
            }
        });
    }
}
