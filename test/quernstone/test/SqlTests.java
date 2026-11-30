package quernstone.test;

import java.util.List;
import quernstone.plan.Expr;
import quernstone.sql.Ast;
import quernstone.sql.Parser;
import quernstone.type.Interval;
import quernstone.type.SqlException;

/** Syntax only: shapes of trees and positions of errors. */
final class SqlTests {
    static Ast.Query q(String s) { return ((Ast.QueryStmt) Parser.parse(s).get(0)).q(); }
    static Ast.Select sel(String s) { return (Ast.Select) q(s).body(); }
    static Ast.Expr e(String s) { return sel("SELECT " + s).items().get(0).e(); }

    static void all() {
        T.test("sql: operator precedence", () -> {
            T.eq(e("1 + (2 * 3)"), e("1 + 2 * 3"));
            T.eq(e("(not (a = 1)) and (b or c)"), e("not a = 1 and (b or c)"));
            T.eq(e("a or (b and c)"), e("a or b and c"));
            T.eq(e("(a < b) = (c < d)"), e("a < b = c < d"));
            T.eq(e("(-a) || b"), e("-a || b"));
            T.eq(e("a >= 1 and a <= 2"), e("a between 1 and 2"));
            T.eq(e("not (x = any (select 1))"), e("x not in (select 1)"));
            T.eq(e("not (x <= any (select 1))"), e("x > all (select 1)"));
        });
        T.test("sql: literals", () -> {
            T.eq("DECIMAL(3,2)", ((Ast.Lit) e("1.25")).type().toString());
            T.eq("DECIMAL(2,2)", ((Ast.Lit) e("0.05")).type().toString());
            T.eq("DOUBLE", ((Ast.Lit) e("1e3")).type().toString());
            T.eq("INTEGER", ((Ast.Lit) e("2147483647")).type().toString());
            T.eq("BIGINT", ((Ast.Lit) e("2147483648")).type().toString());
            T.eq("DECIMAL(19,0)", ((Ast.Lit) e("9223372036854775808")).type().toString());
            T.eq("it's", ((Ast.Lit) e("'it''s'")).value());
            T.eq(new Interval(14, 3, 5_400_000_000L), ((Ast.Lit) e("interval '1 year 2 months 3 days 01:30:00'")).value());
            T.eq(new Interval(0, 0, -1_500_000L), ((Ast.Lit) e("interval '-1.5' second")).value());
        });
        T.test("sql: grouping sets expand", () -> {
            T.eq(4, sel("select 1 from t group by cube(a, b)").groupSets().size());
            T.eq(List.of(2, 1, 0), sel("select 1 from t group by rollup(a, b)").groupSets().stream().map(List::size).toList());
            T.eq(List.of(3, 2, 1), sel("select 1 from t group by c, grouping sets((a, b), (a), ())").groupSets().stream().map(List::size).toList());
            T.eq(6, sel("select 1 from t group by rollup(a, b), grouping sets((c), ())").groupSets().size());
        });
        T.test("sql: windows and set operations", () -> {
            Ast.Fn f = (Ast.Fn) e("sum(x) filter (where y) over (partition by a order by b desc rows between 2 preceding and unbounded following exclude ties)");
            T.eq(Expr.Exclude.TIES, f.over().frame().exclude());
            T.eq(Expr.BoundKind.PRECEDING, f.over().frame().start().kind());
            Ast.SetBody s = (Ast.SetBody) q("select 1 union select 2 intersect select 3").body();
            T.eq("union", s.op());
            T.eq("intersect", ((Ast.SetBody) s.r().body()).op());
            T.eq(2L, ((Ast.Lit) q("(select 1) union (select 2 limit 1) limit 2").limit()).value());
        });
        T.test("sql: statements", () -> {
            T.eq(7, Parser.parse("begin; commit; create table t(a int, b decimal(10,2)[]); insert into t(a) values (1); delete from t where a=1; update t set a=2; drop table if exists t;").size());
            T.check(Parser.parse("explain analyze select 1").get(0) instanceof Ast.Explain x && x.analyze(), "explain");
            T.check(Parser.parse("copy (select 1) to 'x.parquet' (format parquet)").get(0) instanceof Ast.Copy c && c.options().get("format").equals("parquet"), "copy");
        });
        T.test("sql: errors carry a position", () -> {
            T.fails("line 2, column 8", () -> Parser.parse("select 1\nfrom t where"
                .replace("where", "+")));
            T.fails("unterminated quote", () -> Parser.parse("select 'abc"));
            T.fails("nested too deeply", () -> Parser.parse("select " + "(".repeat(3000) + "1" + ")".repeat(3000)));
            T.fails("frame starts after", () -> Parser.parse("select sum(x) over (order by y rows between current row and 1 preceding) from t"));
        });
        T.test("sql: random token soup never escapes SqlException", () -> {
            String[] w = "select from where ( ) , a b 1 2.5 'x' + - * / = < > and or not in between case when then end join on left group by order over partition rows union with as null [ ] :: int . limit exists is".split(" ");
            var r = new java.util.Random(7);
            for (int i = 0; i < 20000; i++) {
                var sb = new StringBuilder("select ");
                for (int k = r.nextInt(14); k >= 0; k--) sb.append(w[r.nextInt(w.length)]).append(' ');
                try { Parser.parse(sb.toString()); } catch (SqlException ok) { }
            }
        });
    }
}
