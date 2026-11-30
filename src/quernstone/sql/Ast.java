package quernstone.sql;

import java.util.List;
import java.util.Map;
import quernstone.type.Type;

/** The syntax tree, exactly as written apart from a few desugarings noted on the node. */
public final class Ast {
    private Ast() { }

    public sealed interface Expr { }
    public record Lit(Object value, Type type) implements Expr { }
    public record Name(List<String> parts) implements Expr { }
    public record Star(String qualifier, List<String> exclude, Map<String, Expr> replace) implements Expr { }
    /** args of count(*) are empty. within: the WITHIN GROUP ordering. */
    public record Fn(String name, List<Expr> args, boolean distinct, List<Order> order, List<Order> within, Expr filter, boolean ignoreNulls, WinSpec over) implements Expr { }
    public record Un(String op, Expr e) implements Expr { }
    public record Bin(String op, Expr l, Expr r) implements Expr { }
    public record In(Expr e, List<Expr> list) implements Expr { }
    /** e op ANY (query); ALL is desugared to NOT ANY of the negated operator. */
    public record Quant(Expr e, String op, Query q) implements Expr { }
    public record AnyList(Expr e, String op, Expr list) implements Expr { }
    public record Exists(Query q) implements Expr { }
    public record Sub(Query q) implements Expr { }
    public record Case(Expr operand, List<Expr> whens, List<Expr> thens, Expr orElse) implements Expr { }
    public record Cast(Expr e, Type type, boolean lenient) implements Expr { }
    public record ListLit(List<Expr> items) implements Expr { }
    public record StructLit(List<String> names, List<Expr> values) implements Expr { }
    public record MapLit(List<Expr> keys, List<Expr> values) implements Expr { }
    public record RowLit(List<Expr> items) implements Expr { }
    public record Index(Expr e, Expr i) implements Expr { }
    public record Slice(Expr e, Expr from, Expr to) implements Expr { }
    public record Field(Expr e, String name) implements Expr { }

    /** nullsFirst is null when not written. */
    public record Order(Expr e, boolean desc, Boolean nullsFirst) { }
    /** name: an existing window this one extends, or null. frame may be null. */
    public record WinSpec(String name, List<Expr> partition, List<Order> order, Frame frame) { }
    public record Frame(quernstone.plan.Expr.FrameMode mode, FBound start, FBound end, quernstone.plan.Expr.Exclude exclude) { }
    public record FBound(quernstone.plan.Expr.BoundKind kind, Expr offset) { }

    public record Item(Expr e, String alias) { }

    public sealed interface From { }
    public record TableRef(String name, Expr version, String alias, List<String> cols) implements From { }
    public record SubFrom(Query q, String alias, List<String> cols, boolean lateral) implements From { }
    public record FnFrom(String fn, List<Expr> args, boolean ordinality, String alias, List<String> cols) implements From { }
    /** kind: INNER LEFT RIGHT FULL CROSS SEMI ANTI ASOF ASOF_LEFT. */
    public record JoinFrom(String kind, From l, From r, Expr on, List<String> using, boolean natural) implements From { }
    public record PivotFrom(From in, List<Item> aggs, Expr on, List<Item> values, List<Expr> groupBy, String alias) implements From { }
    public record UnpivotFrom(From in, String value, String name, List<String> cols, String alias) implements From { }

    public sealed interface Body { }
    public record Select(boolean distinct, List<Expr> distinctOn, List<Item> items, From from, Expr where, List<List<Expr>> groupSets,
                         boolean groupAll, Expr having, Map<String, WinSpec> windows, Expr qualify) implements Body { }
    public record SetBody(String op, boolean all, Query l, Query r) implements Body { }
    public record ValuesBody(List<List<Expr>> rows) implements Body { }
    public record Cte(String name, List<String> cols, Query q) { }
    public record Query(boolean recursive, List<Cte> with, Body body, List<Order> order, Expr limit, Expr offset) { }

    public sealed interface Stmt { }
    public record ColumnDef(String name, Type type) { }
    public record QueryStmt(Query q) implements Stmt { }
    public record CreateTable(String name, boolean ifNotExists, List<ColumnDef> cols, Query as) implements Stmt { }
    public record CreateView(String name, boolean orReplace, Query q) implements Stmt { }
    public record Drop(String name, boolean view, boolean ifExists) implements Stmt { }
    /** cols is empty when not written. */
    public record Insert(String table, List<String> cols, Query q) implements Stmt { }
    public record Delete(String table, String alias, Expr where) implements Stmt { }
    public record Update(String table, String alias, Map<String, Expr> sets, Expr where) implements Stmt { }
    public record Txn(String kind) implements Stmt { }
    public record Explain(boolean analyze, Stmt stmt) implements Stmt { }
    /** Either table or q is set. */
    public record Copy(String table, Query q, boolean to, String path, Map<String, String> options) implements Stmt { }
    public record Set(String name, String value) implements Stmt { }
    public record ShowTables() implements Stmt { }
}
