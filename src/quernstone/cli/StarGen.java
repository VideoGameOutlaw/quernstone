package quernstone.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import quernstone.io.CsvWriter;
import quernstone.type.Type;
import quernstone.vec.Batch;
import quernstone.vec.Vec;

/** A star schema about grain deliveries to mills. Scale 1 is one million deliveries. The same scale always gives the same data. */
public final class StarGen {
    public record Table(String name, List<String> names, List<Type> types, List<Batch> batches) {
        long rows() { long n = 0; for (Batch b : batches) n += b.n; return n; }
        String ddl(boolean key) {
            var c = new ArrayList<String>();
            for (int i = 0; i < names.size(); i++) c.add(names.get(i) + " " + types.get(i) + (key && i == 0 ? " PRIMARY KEY" : ""));
            return "CREATE TABLE " + name + " (" + String.join(", ", c) + ")";
        }
    }
    /** Analytical queries in the dialect Quernstone and SQLite share. */
    public static final Map<String, String> QUERIES = new LinkedHashMap<>();
    static {
        QUERIES.put("tonnage by year", """
            SELECT d.year, COUNT(*) AS loads, SUM(x.kilos) AS kilos, AVG(x.protein) AS protein
            FROM delivery x JOIN day d ON x.day_id = d.day_id
            WHERE x.rejected = 0 GROUP BY d.year ORDER BY d.year""");
        QUERIES.put("selective scan", """
            SELECT COUNT(*), SUM(kilos * price_cents) FROM delivery
            WHERE moisture < 12.5 AND protein > 13.0 AND kilos BETWEEN 4000 AND 9000""");
        QUERIES.put("four-way star", """
            SELECT g.family, m.river, SUM(x.kilos) AS kilos, SUM(x.kilos * x.price_cents) / 100 AS value
            FROM delivery x JOIN grain g ON x.grain_id = g.grain_id JOIN mill m ON x.mill_id = m.mill_id
            JOIN grower w ON x.grower_id = w.grower_id JOIN day d ON x.day_id = d.day_id
            WHERE w.region IN ('Fen', 'Wold') AND d.season = 'harvest' AND g.organic = 1
            GROUP BY g.family, m.river ORDER BY value DESC, g.family, m.river""");
        QUERIES.put("grower ranking", """
            SELECT grower_id, kilos, RANK() OVER (ORDER BY kilos DESC) AS place FROM
            (SELECT grower_id, SUM(kilos) AS kilos FROM delivery WHERE rejected = 0 GROUP BY grower_id) t
            ORDER BY place, grower_id LIMIT 25""");
        QUERIES.put("above own average", """
            SELECT COUNT(*), SUM(x.kilos) FROM delivery x JOIN
            (SELECT mill_id, grain_id, AVG(kilos) * 1.5 AS bar FROM delivery GROUP BY mill_id, grain_id) a
            ON x.mill_id = a.mill_id AND x.grain_id = a.grain_id WHERE x.kilos > a.bar""");
        QUERIES.put("never rejected", """
            SELECT w.region, COUNT(*) FROM grower w
            WHERE w.grower_id NOT IN (SELECT x.grower_id FROM delivery x WHERE x.rejected = 1 AND x.moisture > 17)
            GROUP BY w.region ORDER BY w.region""");
        QUERIES.put("monthly change", """
            SELECT year, month, kilos, kilos - LAG(kilos) OVER (ORDER BY year, month) AS change FROM
            (SELECT d.year, d.month, SUM(x.kilos) AS kilos FROM delivery x JOIN day d ON d.day_id = x.day_id GROUP BY d.year, d.month) t
            ORDER BY year, month""");
        QUERIES.put("distinct pairs", """
            SELECT COUNT(*) FROM (SELECT DISTINCT grower_id, mill_id FROM delivery WHERE kilos > 2000) t""");
        QUERIES.put("biggest loads", """
            SELECT x.delivery_id, w.name, x.kilos FROM delivery x JOIN grower w ON w.grower_id = x.grower_id
            ORDER BY x.kilos DESC, x.delivery_id LIMIT 20""");
        QUERIES.put("price bands", """
            SELECT CASE WHEN price_cents < 20 THEN 'low' WHEN price_cents < 30 THEN 'middle' ELSE 'high' END AS band,
            COUNT(*), AVG(moisture), MIN(kilos), MAX(kilos), COUNT(DISTINCT mill_id) FROM delivery GROUP BY 1 ORDER BY 1""");
        QUERIES.put("name search", """
            SELECT COUNT(*), SUM(x.kilos) FROM delivery x JOIN grower w ON w.grower_id = x.grower_id
            WHERE w.name LIKE '%field%' AND x.rejected = 0""");
    }

    private static final String[] GRAINS = {"Winter wheat", "Spring wheat", "Einkorn", "Emmer", "Spelt", "Rye", "Barley", "Naked barley", "Oats", "Buckwheat", "Durum", "Triticale"},
        FAMILIES = {"wheat", "wheat", "ancient", "ancient", "ancient", "rye", "barley", "barley", "oats", "other", "wheat", "other"},
        REGIONS = {"Fen", "Wold", "Moor", "Vale", "Coast", "Down"}, RIVERS = {"Lark", "Teme", "Windrush", "Ouse", "Rother"},
        FIRST = {"Ash", "Black", "Cold", "Dun", "East", "Fal", "Green", "Hazel", "Iron", "Long"}, LAST = {"acre", "bourne", "croft", "dale", "field", "ham", "ley", "marsh", "stead", "wick"};

    private final int deliveries, growers, mills;

    public StarGen(double scale) {
        deliveries = (int) Math.max(100, scale * 1_000_000);
        growers = (int) Math.max(50, scale * 20_000);
        mills = (int) Math.max(8, Math.min(400, 40 * Math.sqrt(scale)));
    }

    private interface Cell { Object at(int row); }
    private static Table table(String name, int rows, List<String> names, List<Type> types, Cell... cells) {
        var batches = new ArrayList<Batch>();
        for (int at = 0; at < rows; at += Vec.SIZE) {
            int n = Math.min(Vec.SIZE, rows - at);
            Vec[] v = new Vec[cells.length];
            for (int c = 0; c < v.length; c++) v[c] = new Vec(types.get(c), n);
            for (int i = 0; i < n; i++) for (int c = 0; c < v.length; c++) v[c].set(i, cells[c].at(at + i));
            batches.add(new Batch(v, n));
        }
        return new Table(name, names, types, batches);
    }

    public List<Table> tables() {
        var r = new SplittableRandom(20_260_401);
        Type I = Type.INTEGER, S = Type.VARCHAR, D = Type.DOUBLE;
        LocalDate start = LocalDate.of(2016, 1, 1);
        int days = 3653;
        Table grain = table("grain", GRAINS.length, List.of("grain_id", "name", "family", "organic"), List.of(I, S, S, I),
            i -> (long) i + 1, i -> GRAINS[i], i -> FAMILIES[i], i -> (long) (i % 3 == 1 ? 1 : 0));
        Table grower = table("grower", growers, List.of("grower_id", "name", "region", "acres"), List.of(I, S, S, I),
            i -> (long) i + 1, i -> FIRST[r.nextInt(10)] + LAST[r.nextInt(10)] + " " + (i + 1), i -> REGIONS[r.nextInt(6)], i -> 20L + r.nextInt(900));
        Table mill = table("mill", mills, List.of("mill_id", "name", "river", "stones"), List.of(I, S, S, I),
            i -> (long) i + 1, i -> FIRST[i % 10] + LAST[i / 10 % 10] + " Mill", i -> RIVERS[i % 5], i -> 1L + r.nextInt(6));
        Table day = table("day", days, List.of("day_id", "year", "month", "season"), List.of(I, I, I, S),
            i -> (long) i + 1, i -> (long) start.plusDays(i).getYear(), i -> (long) start.plusDays(i).getMonthValue(),
            i -> switch (start.plusDays(i).getMonthValue()) { case 12, 1, 2 -> "winter"; case 3, 4, 5 -> "sowing"; case 6, 7 -> "ripening"; default -> "harvest"; });
        int[] grainOf = new int[1];
        Table delivery = table("delivery", deliveries, List.of("delivery_id", "day_id", "grower_id", "mill_id", "grain_id", "kilos", "moisture", "protein", "price_cents", "rejected"),
            List.of(I, I, I, I, I, I, D, D, I, I),
            i -> (long) i + 1, i -> 1L + (long) i * days / deliveries, i -> 1L + skewed(r, growers), i -> 1L + skewed(r, mills),
            i -> (long) (grainOf[0] = 1 + skewed(r, GRAINS.length)), i -> r.nextInt(50) == 0 ? null : (Object) (200L + r.nextInt(12_000)),
            i -> Math.round((10 + r.nextDouble() * 9) * 100) / 100.0, i -> Math.round((8 + grainOf[0] % 4 + r.nextDouble() * 4) * 100) / 100.0,
            i -> 12L + grainOf[0] + r.nextInt(18), i -> (long) (r.nextInt(25) == 0 ? 1 : 0));
        return List.of(grain, grower, mill, day, delivery);
    }
    /** Low numbers are more common than high ones, roughly as the square of a uniform draw. */
    private static int skewed(SplittableRandom r, int n) { double u = r.nextDouble(); return (int) (u * u * n); }

    public void writeCsv(Path dir) throws IOException {
        Files.createDirectories(dir);
        for (Table t : tables()) CsvWriter.write(dir.resolve(t.name + ".csv"), t.names, t.types, t.batches);
    }
}
