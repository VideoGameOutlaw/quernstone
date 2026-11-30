package quernstone.test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import quernstone.exec.Settings;
import quernstone.exec.expr.Aggregates;
import quernstone.exec.expr.Casts;
import quernstone.exec.expr.Evaluator;
import quernstone.exec.expr.Functions;
import quernstone.exec.expr.FusedPipeline;
import quernstone.exec.expr.Scalars;
import quernstone.exec.expr.Values;
import quernstone.exec.regex.Regex;
import quernstone.plan.Expr;
import quernstone.plan.Ids;
import quernstone.type.Interval;
import quernstone.type.SqlException;
import quernstone.type.Type;
import quernstone.vec.Batch;
import quernstone.vec.Vec;

final class ExprTests {
    private ExprTests() { }

    /** Binds a call the way the binder does: arguments are cast to the signature. */
    static Expr fn(String f, Expr... a) {
        var types = Arrays.stream(a).map(Expr::type).toList();
        Functions.Sig s = Functions.scalar(f, types);
        var args = new ArrayList<Expr>();
        for (int i = 0; i < a.length; i++) args.add(a[i].type().equals(s.args().get(i)) ? a[i] : new Expr.Cast(a[i], s.args().get(i), false));
        return new Expr.Call(f, args, s.result());
    }
    static Expr lit(Object v) {
        if (v == null) return Expr.nullOf(Type.NULL);
        if (v instanceof Integer i) return new Expr.Const((long) i, Type.INTEGER);
        if (v instanceof Long) return new Expr.Const(v, Type.BIGINT);
        if (v instanceof Double) return new Expr.Const(v, Type.DOUBLE);
        if (v instanceof Boolean) return new Expr.Const(v, Type.BOOLEAN);
        if (v instanceof BigDecimal b) return new Expr.Const(b, Type.decimal(Math.max(b.precision(), b.scale()), b.scale()));
        if (v instanceof Interval) return new Expr.Const(v, Type.INTERVAL);
        return new Expr.Const(v, Type.VARCHAR);
    }
    static Expr cast(Object text, Type t) { return new Expr.Cast(lit(text), t, false); }
    static String run(String f, Object... a) {
        Expr[] e = new Expr[a.length];
        for (int i = 0; i < a.length; i++) e[i] = a[i] instanceof Expr x ? x : lit(a[i]);
        Expr c = fn(f, e);
        return Casts.text(Scalars.eval(c), c.type());
    }
    static Object agg(String f, Type t, Object... values) {
        Functions.Sig s = Functions.aggregate(f, List.of(t));
        var ag = Aggregates.create(new Expr.AggCall(f, false, List.of(Ids.col("x", s.args().get(0))), null, List.of(), s.result()));
        Object a = ag.init(), b = ag.init();
        for (int i = 0; i < values.length; i++) {
            Object v = Casts.cast(values[i], t, s.args().get(0));
            if (i < values.length / 2) a = ag.add(a, new Object[]{v}); else b = ag.add(b, new Object[]{v});
        }
        return ag.finish(ag.merge(a, b));
    }

    static void all() {
        T.test("expr: numeric rules", () -> {
            T.eq("-3", run("/", -7, 2));
            T.eq("-1", run("%", -7, 2));
            T.eq("NULL", run("/", 1, 0));
            T.eq("NULL", run("%", 1.5, 0.0));
            T.eq("DECIMAL(6,2)", fn("+", lit(new BigDecimal("123.45")), lit(new BigDecimal("9.1"))).type().toString());
            T.eq("132.55", run("+", new BigDecimal("123.45"), new BigDecimal("9.1")));
            T.eq("DECIMAL(7,3)", fn("*", lit(new BigDecimal("123.45")), lit(new BigDecimal("9.1"))).type().toString());
            T.eq("0.333333", run("/", new BigDecimal("1"), new BigDecimal("3")));
            T.eq("2.50", run("*", new BigDecimal("2.5"), new BigDecimal("1.0")));
            T.eq("3", run("round", new BigDecimal("2.5")));
            T.eq("-3", run("round", new BigDecimal("-2.5")));
            T.eq("2.35", run("round", 2.345, 2));
            T.eq("1200", run("round", 1234, -2));
            T.fails("overflow", () -> run("+", Long.MAX_VALUE, 1L));
            T.fails("out of range", () -> Scalars.eval(cast("3000000000", Type.INTEGER).map(e -> e instanceof Expr.Cast c ? new Expr.Cast(new Expr.Cast(c.arg(), Type.BIGINT, false), Type.INTEGER, false) : e)));
            T.fails("decimal overflow", () -> Casts.cast("123.45", Type.VARCHAR, Type.decimal(4, 2)));
            T.eq("6", run("gcd", 54, -24));
        });
        T.test("expr: dates and intervals", () -> {
            T.eq("2024-02-29 00:00:00", run("+", cast("2024-01-31", Type.DATE), cast("1 month", Type.INTERVAL)));
            T.eq("2023-02-28 12:30:00", run("-", cast("2023-03-31 12:30", Type.TIMESTAMP), cast("1 month", Type.INTERVAL)));
            T.eq("366", run("-", cast("2025-01-01", Type.DATE), cast("2024-01-01", Type.DATE)));
            T.eq("1 day 02:00:00", run("-", cast("2024-01-02 02:00", Type.TIMESTAMP), cast("2024-01-01", Type.DATE)));
            T.eq("2024-01-01 00:00:00", run("date_trunc", "week", cast("2024-01-07 23:59", Type.TIMESTAMP)));
            T.eq("2024-04-01 00:00:00", run("date_trunc", "quarter", cast("2024-06-30", Type.DATE)));
            T.eq("53", run("date_part", "week", cast("2021-01-03", Type.DATE)));
            T.eq("0", run("date_part", "dow", cast("2024-01-07", Type.DATE)));
            T.eq("-1", run("date_part", "epoch", cast("1969-12-31 23:59:59", Type.TIMESTAMP)));
            T.eq("2024-07-01 12:00:00+00", run("at_time_zone", cast("2024-07-01 08:00", Type.TIMESTAMP), "America/New_York"));
            T.eq("2024-01-01 07:00:00", run("at_time_zone", cast("2024-01-01 12:00:00+00", Type.TIMESTAMPTZ), "America/New_York"));
            T.eq("2024-01-01 10:00:00+00", Casts.text(Casts.cast("2024-01-01 12:00:00+02", Type.VARCHAR, Type.TIMESTAMPTZ), Type.TIMESTAMPTZ));
            T.eq("2024-02-29", run("make_date", 2024, 2, 29));
            T.fails("date", () -> run("make_date", 2023, 2, 29));
            T.eq(new Interval(14, 3, 3_723_000_000L), Casts.parseInterval("1 year 2 months 3 days 01:02:03"));
        });
        T.test("expr: strings", () -> {
            T.eq("ell", run("substr", "hello", 2, 3));
            T.eq("lo", run("substr", "hello", -2));
            T.eq("h", run("substr", "hello", 0, 2));
            T.eq("el", run("substr", "hello", 4, -2));
            T.eq("true", run("like", "50%", "50!%", "!"));
            T.eq("false", run("like", "500", "50!%", "!"));
            T.eq("true", run("like", "abcabd", "%ab_"));
            T.eq("true", run("ilike", "HeLLo", "h%O"));
            T.eq("xxabc", run("lpad", "abc", 5, "xx"));
            T.eq("b", run("split_part", "a,b,c", ",", 2));
            T.eq("3", run("instr", "hello", "ll"));
            T.eq("a-b", run("concat_ws", "-", "a", null, "b"));
            T.eq("12ab", run("||", 12, "ab"));
            T.check(Values.compareStrings("�", "😀") < 0, "code point order");
            T.eq("1", run("length", "😀"));
        });
        T.test("expr: regular expressions", () -> {
            T.eq("true", run("regexp_matches", "foo123", "\\d+$"));
            T.eq("123", run("regexp_extract", "foo123bar", "[a-z]+(\\d+)", 1));
            T.eq("b_n_n_", run("regexp_replace", "banana", "a", "_", "g"));
            T.eq("<b>", run("regexp_extract", "<b><i>", "<.+?>"));
            T.eq("<b><i>", run("regexp_extract", "<b><i>", "<.+>"));
            T.eq("Doe, Jane", run("regexp_replace", "Jane Doe", "(\\w+) (\\w+)", "\\2, \\1"));
            T.eq("true", run("regexp_matches", "HELLO", "hel{2}o", "i"));
            T.eq("-a-b-", Regex.compile("x*", "").replace("ab", "-", true));
            T.eq("[word]", Regex.compile("\\bword\\b", "").replace("word", "[\\0]", true));
            T.fails("invalid regular expression", () -> Regex.compile("(a", ""));
            long t = System.nanoTime();
            T.check(!Regex.compile("(a*)*b", "").matches("a".repeat(20_000)), "no match");
            T.check(Regex.compile("(a|a)*c", "").find("a".repeat(2_000), 0) == null, "no match");
            T.check(System.nanoTime() - t < 5_000_000_000L, "linear time");
        });
        T.test("expr: regex agrees with java.util.regex", () -> {
            Random r = new Random(5);
            String[] atoms = {"a", "b", "c", ".", "[ab]", "[^a]", "\\d", "(a|bc)", "(b)", "(?:ab)"};
            String[] quant = {"", "", "", "*", "+", "?", "*?", "+?", "{1,2}"};
            for (int i = 0; i < 4000; i++) {
                var p = new StringBuilder(r.nextInt(8) == 0 ? "^" : "");
                for (int k = 1 + r.nextInt(4); k > 0; k--) p.append(atoms[r.nextInt(atoms.length)]).append(quant[r.nextInt(quant.length)]).append(r.nextInt(8) == 0 ? "|" : "");
                if (r.nextInt(8) == 0) p.append("$");
                var s = new StringBuilder();
                for (int k = r.nextInt(8); k > 0; k--) s.append("abc1".charAt(r.nextInt(4)));
                var m = java.util.regex.Pattern.compile(p.toString()).matcher(s);
                boolean want = m.find();
                Regex x = Regex.compile(p.toString(), "");
                T.check(want == x.matches(s.toString()), "matches " + p + " on " + s);
                int[] f = x.find(s.toString(), 0);
                T.check(want == (f != null) && (!want || f[0] == m.start() && f[1] == m.end()), "find " + p + " on " + s);
            }
        });
        T.test("expr: ternary logic and nested values", () -> {
            T.eq("false", run("and", null, false));
            T.eq("NULL", run("and", null, true));
            T.eq("true", run("or", null, true));
            T.eq("NULL", run("in", 1, 2, null));
            T.eq("true", run("in", 2, 2, null));
            T.eq("true", run("is_not_distinct", null, null));
            T.eq("[3, 4]", run("list_slice", fn("range", lit(1), lit(5)), 3, -1));
            T.eq("2", run("element_at", fn("map_from_lists", fn("list_value", lit("a"), lit("b")), fn("list_value", lit(1), lit(2))), "b"));
            T.eq("[NULL, 1, 2]", run("list_sort", fn("list_value", lit(2), lit(null), lit(1))));
            T.eq("7", run("coalesce", null, 7, 8));
            T.eq("NULL", run("nullif", 3, 3));
        });
        T.test("expr: aggregates", () -> {
            T.eq(6L, agg("sum", Type.BIGINT, 1L, null, 2L, 3L));
            T.eq(null, agg("sum", Type.BIGINT, (Object) null));
            T.eq(Long.MAX_VALUE, agg("sum", Type.BIGINT, Long.MAX_VALUE, Long.MAX_VALUE, -Long.MAX_VALUE));
            T.fails("overflow", () -> agg("sum", Type.BIGINT, Long.MAX_VALUE, 1L));
            T.eq(2.0, agg("avg", Type.BIGINT, 1L, 3L, null));
            T.eq(2.0, agg("sum", Type.DOUBLE, 1e100, 1.0, -1e100, 1.0));
            T.check(Math.abs((Double) agg("stddev_samp", Type.DOUBLE, 2.0, 4.0, 4.0, 4.0, 5.0, 5.0, 7.0, 9.0) - Math.sqrt(32 / 7.0)) < 1e-12, "stddev");
            T.eq(2.5, agg("median", Type.BIGINT, 4L, 1L, 2L, 3L));
            T.eq("b,a,c", agg("string_agg", Type.VARCHAR, "b", null, "a", "c"));
            T.eq(2L, agg("mode", Type.BIGINT, 3L, 2L, 2L, 1L, 1L, 2L));
            T.eq(0L, agg("count", Type.BIGINT, (Object) null));
            Object[] many = new Object[100_000];
            for (int i = 0; i < many.length; i++) many[i] = (long) (i % 20_000);
            long hll = (Long) agg("approx_count_distinct", Type.BIGINT, many);
            T.check(Math.abs(hll - 20_000) < 1_000, "hll estimate " + hll);
            var q = Aggregates.create(new Expr.AggCall("approx_quantile", false, List.of(Ids.col("x", Type.DOUBLE), lit(0.9)), null, List.of(), Type.DOUBLE));
            Object a = q.init(), b = q.init();
            Random r = new Random(1);
            for (int i = 0; i < 50_000; i++) { a = q.add(a, new Object[]{r.nextDouble(), 0.9}); b = q.add(b, new Object[]{r.nextDouble(), 0.9}); }
            double est = (Double) q.finish(q.merge(a, b));
            T.check(Math.abs(est - 0.9) < 0.01, "quantile estimate " + est);
        });
        T.test("expr: guards stop errors in every mode", () -> {
            Expr.Col x = Ids.col("x", Type.BIGINT);
            Batch b = new Batch(new Vec[]{Vec.fromBoxed(Type.BIGINT, List.of(1L, Long.MAX_VALUE, 3L))}, 3);
            Expr guarded = fn("and", fn("<", x, lit(10)), fn(">", fn("*", x, lit(2)), lit(3)));
            Expr cased = new Expr.Case(List.of(fn("<", x, lit(10))), List.of(fn("*", x, lit(2))), lit(-1L), Type.BIGINT);
            for (Settings.Mode m : Settings.Mode.values()) {
                int[] n = new int[1];
                int[] sel = new Evaluator(List.of(guarded), List.of(x), m).filter(b, n);
                T.eq(1, n[0]);
                T.eq(2, sel[0]);
                T.eq(List.of(2L, -1L, 6L), boxed(new Evaluator(List.of(cased), List.of(x), m).eval(b)[0], 3));
                Batch f = new FusedPipeline(guarded, List.of(fn("*", x, lit(2))), List.of(x), m).apply(b);
                T.eq(List.of(6L), boxed(f.cols[0], f.n));
                T.fails("integer overflow", () -> new Evaluator(List.of(fn("*", x, lit(2))), List.of(x), m).eval(b));
            }
            T.check(new FusedPipeline(guarded, List.of(x), List.of(x), Settings.Mode.GENERATED).generated(), "must be generated");
        });
        T.test("expr: generated = vectorised = interpreted, 6000 random pipelines", ExprTests::fuzz);
    }
    static List<Object> boxed(Vec v, int n) {
        var r = new ArrayList<Object>();
        for (int i = 0; i < n; i++) r.add(v.get(i));
        return r;
    }

    private static final Type DEC = Type.decimal(6, 2);
    private static final List<Expr.Col> COLS = List.of(Ids.col("i", Type.BIGINT), Ids.col("k", Type.INTEGER), Ids.col("d", Type.DOUBLE),
        Ids.col("e", DEC), Ids.col("s", Type.VARCHAR), Ids.col("b", Type.BOOLEAN), Ids.col("t", Type.DATE), Ids.col("w", Type.decimal(30, 4)));

    private static Object value(Random r, Type t) {
        if (r.nextInt(4) == 0) return null;
        return switch (t.kind()) {
            case BIGINT, INTEGER -> (long) r.nextInt(11) - 5;
            case DOUBLE -> r.nextInt(20) == 0 ? Double.NaN : r.nextInt(20) == 0 ? -0.0 : (r.nextInt(17) - 8) / 4.0;
            case DECIMAL -> BigDecimal.valueOf(r.nextInt(2000) - 1000, 2).setScale(t.s());
            case VARCHAR -> List.of("", "a", "ab", "b%", "abc", "😀x").get(r.nextInt(6));
            case BOOLEAN -> r.nextBoolean();
            default -> (long) r.nextInt(400) + 19_700;
        };
    }
    private static Expr random(Random r, Type.Kind k, int depth) {
        if (depth == 0 || r.nextInt(6) == 0) {
            var c = COLS.stream().filter(x -> x.type().kind() == k).toList();
            if (!c.isEmpty() && r.nextInt(4) > 0) return c.get(r.nextInt(c.size()));
            Type t = c.isEmpty() ? Type.BIGINT : c.get(0).type();
            return new Expr.Const(value(r, t), t);
        }
        int d = depth - 1;
        Type.Kind[] kinds = {Type.Kind.BIGINT, Type.Kind.DOUBLE, Type.Kind.DECIMAL, Type.Kind.VARCHAR, Type.Kind.DATE, Type.Kind.BOOLEAN, Type.Kind.INTEGER};
        if (r.nextInt(7) == 0) {
            Expr a = random(r, k, d), b = random(r, k, d);
            Type t = Type.common(a.type(), b.type());
            return switch (r.nextInt(3)) {
                case 0 -> fn("coalesce", a, b);
                case 1 -> fn("nullif", a, b);
                default -> new Expr.Case(List.of(random(r, Type.Kind.BOOLEAN, d)), List.of(coerce(a, t)), coerce(b, t), t);
            };
        }
        return switch (k) {
            case BOOLEAN -> switch (r.nextInt(7)) {
                case 0 -> fn("and", random(r, k, d), random(r, k, d), random(r, k, d));
                case 1 -> fn("or", random(r, k, d), random(r, k, d));
                case 2 -> fn("not", random(r, k, d));
                case 3 -> fn(List.of("is_null", "is_not_null").get(r.nextInt(2)), random(r, kinds[r.nextInt(7)], d));
                case 4 -> {
                    Type.Kind q = kinds[r.nextInt(7)];
                    Expr a = random(r, q, d);
                    Expr[] args = {a, new Expr.Const(q == Type.Kind.DECIMAL ? null : value(r, a.type()), a.type()), random(r, q, 0)};
                    yield fn("in", args);
                }
                case 5 -> fn("like", random(r, Type.Kind.VARCHAR, d), lit(List.of("a%", "%b%", "_b", "%", "b!%", "").get(r.nextInt(6))));
                default -> {
                    Type.Kind q = kinds[r.nextInt(7)];
                    yield fn(List.of("=", "<>", "<", "<=", ">", ">=", "is_not_distinct", "is_distinct").get(r.nextInt(8)), random(r, q, d), random(r, q, d));
                }
            };
            case INTEGER, BIGINT -> r.nextInt(6) == 0 ? fn("length", random(r, Type.Kind.VARCHAR, d)) : r.nextInt(8) == 0 ? fn("neg", random(r, k, d))
                : r.nextInt(8) == 0 ? fn("date_part", lit("month"), random(r, Type.Kind.DATE, d)) : fn(List.of("+", "-", "*", "/", "%").get(r.nextInt(5)), random(r, k, d), random(r, k, d));
            case DOUBLE -> r.nextInt(4) == 0 ? new Expr.Cast(random(r, r.nextBoolean() ? Type.Kind.BIGINT : Type.Kind.DECIMAL, d), Type.DOUBLE, false)
                : fn(List.of("+", "-", "*", "/", "%").get(r.nextInt(5)), random(r, k, d), random(r, k, d));
            case DECIMAL -> r.nextInt(4) == 0 ? new Expr.Cast(random(r, Type.Kind.BIGINT, d), Type.decimal(18, 2), r.nextBoolean())
                : d > 1 ? random(r, k, 1) : fn(List.of("+", "-", "*", "/", "%").get(r.nextInt(5)), random(r, k, 0), random(r, k, 0));
            case VARCHAR -> r.nextBoolean() ? fn("substr", random(r, k, d), random(r, Type.Kind.BIGINT, 0)) : fn("||", random(r, k, 0), random(r, kinds[r.nextInt(7)], 0));
            default -> fn("+", random(r, k, 0), random(r, Type.Kind.BIGINT, 0));
        };
    }
    private static Expr coerce(Expr e, Type t) { return e.type().equals(t) ? e : new Expr.Cast(e, t, false); }

    private static String outcome(Settings.Mode m, Expr filter, List<Expr> proj, Batch b, int[] generated) {
        try {
            FusedPipeline p = new FusedPipeline(filter, proj, COLS, m);
            if (p.generated()) generated[0]++;
            Batch r = p.apply(b);
            var sb = new StringBuilder();
            for (int i = 0; i < r.n; i++) for (Vec v : r.cols) sb.append(v.get(i)).append('|');
            return sb.toString();
        } catch (SqlException e) {
            return "error";
        }
    }
    private static void fuzz() {
        Random r = new Random(42);
        Type.Kind[] kinds = {Type.Kind.BIGINT, Type.Kind.DOUBLE, Type.Kind.DECIMAL, Type.Kind.VARCHAR, Type.Kind.BOOLEAN, Type.Kind.DATE};
        int[] generated = new int[1];
        int errors = 0;
        for (int q = 0; q < 6000; q++) {
            int n = 1 + r.nextInt(40);
            Vec[] cols = new Vec[COLS.size()];
            for (int c = 0; c < cols.length; c++) {
                var vals = new ArrayList<Object>();
                for (int i = 0; i < n; i++) vals.add(value(r, COLS.get(c).type()));
                cols[c] = Vec.fromBoxed(COLS.get(c).type(), vals);
            }
            int[] sel = null;
            int live = n;
            if (r.nextBoolean()) {
                sel = new int[n];
                live = 0;
                for (int i = 0; i < n; i++) if (r.nextBoolean()) sel[live++] = i;
            }
            Batch b = new Batch(cols, live, sel);
            Expr filter = r.nextInt(3) == 0 ? null : random(r, Type.Kind.BOOLEAN, 3);
            var proj = new ArrayList<Expr>();
            for (int k = 1 + r.nextInt(3); k > 0; k--) proj.add(random(r, kinds[r.nextInt(kinds.length)], 3));
            String want = outcome(Settings.Mode.INTERPRETED, filter, proj, b, generated), vec = outcome(Settings.Mode.VECTORISED, filter, proj, b, generated), gen = outcome(Settings.Mode.GENERATED, filter, proj, b, generated);
            if (want.equals("error")) errors++;
            T.check(want.equals(vec), "vectorised differs\nfilter " + filter + "\nproj " + proj + "\nwant " + want + "\n got " + vec);
            T.check(want.equals(gen), "generated differs\nfilter " + filter + "\nproj " + proj + "\nwant " + want + "\n got " + gen);
        }
        T.check(generated[0] > 3000, "only " + generated[0] + " pipelines were generated");
        T.check(errors < 600, errors + " queries failed, too many to be meaningful");
    }
}
