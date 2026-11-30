package quernstone.sql;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import quernstone.sql.Ast.*;
import quernstone.sql.Lexer.K;

/** Statements, queries and FROM clauses. */
public final class Parser extends ExprParser {
    private Parser(String sql) { super(sql); }

    public static List<Stmt> parse(String sql) {
        Parser ps = new Parser(sql);
        var r = new ArrayList<Stmt>();
        while (true) {
            while (ps.eat(";")) { }
            if (ps.peek().kind() == K.END) return r;
            r.add(ps.stmt());
            if (ps.peek().kind() != K.END && !ps.at(";")) throw ps.error("unexpected input after the statement");
        }
    }

    private Stmt stmt() {
        if (startsQuery()) return new QueryStmt(query());
        switch (peek().text()) {
            case "explain" -> { p++; return new Explain(eat("analyze"), stmt()); }
            case "begin", "start" -> { p++; eat("transaction"); return new Txn("begin"); }
            case "commit" -> { p++; eat("transaction"); return new Txn("commit"); }
            case "rollback", "abort" -> { p++; eat("transaction"); return new Txn("rollback"); }
            case "show" -> { p++; need("tables"); return new ShowTables(); }
            case "create" -> { p++; return create(); }
            case "drop" -> {
                p++;
                boolean view = eat("view");
                if (!view) need("table");
                boolean ie = eat("if", "exists");
                return new Drop(ident(), view, ie);
            }
            case "insert" -> {
                p++;
                need("into");
                String t = ident();
                List<String> cols = at("(") && !peek(1).is("select") && !peek(1).is("with") ? nameList() : List.of();
                return new Insert(t, cols, query());
            }
            case "delete" -> {
                p++;
                need("from");
                String t = ident(), a = alias();
                return new Delete(t, a, eat("where") ? expr() : null);
            }
            case "update" -> {
                p++;
                String t = ident(), a = alias();
                need("set");
                Map<String, Ast.Expr> sets = new LinkedHashMap<>();
                do {
                    String c = ident();
                    need("=");
                    if (sets.put(c, expr()) != null) throw error("column " + c + " is set twice");
                } while (eat(","));
                return new Update(t, a, sets, eat("where") ? expr() : null);
            }
            case "set" -> {
                p++;
                String n = ident();
                if (!eat("=")) need("to");
                String v = eat("-") ? "-" : "";
                return new Ast.Set(n, v + toks.get(p++).text());
            }
            case "copy" -> { p++; return copy(); }
            default -> throw error("expected a statement");
        }
    }
    private Stmt create() {
        boolean rep = eat("or", "replace");
        if (eat("view")) {
            String n = ident();
            need("as");
            return new CreateView(n, rep, query());
        }
        need("table");
        boolean ine = eat("if", "not", "exists");
        String n = ident();
        if (eat("as")) return new CreateTable(n, ine, List.of(), query());
        need("(");
        var cols = new ArrayList<ColumnDef>();
        do {
            String c = ident();
            cols.add(new ColumnDef(c, type()));
        } while (eat(","));
        need(")");
        return new CreateTable(n, ine, cols, null);
    }
    private Stmt copy() {
        String t = null;
        Query q = null;
        if (eat("(")) { q = query(); need(")"); } else t = ident();
        boolean to = eat("to");
        if (!to) need("from");
        String path = string();
        Map<String, String> opts = new LinkedHashMap<>();
        if (eat("(")) {
            do {
                String k = word();
                String v = at(",") || at(")") ? "true" : toks.get(p++).text();
                opts.put(k, v.toLowerCase(java.util.Locale.ROOT));
            } while (eat(","));
            need(")");
        }
        return new Copy(t, q, to, path, opts);
    }
    private String alias() {
        if (eat("as")) return ident();
        return isIdent() ? ident() : null;
    }

    // Queries

    @Override Query query() {
        boolean rec = false;
        var with = new ArrayList<Cte>();
        if (eat("with")) {
            rec = eat("recursive");
            do {
                String n = ident();
                List<String> cols = at("(") ? nameList() : List.of();
                need("as");
                if (eat("not")) need("materialized"); else eat("materialized");
                need("(");
                Query q = query();
                need(")");
                with.add(new Cte(n, cols, q));
            } while (eat(","));
        }
        Body b = setOps(0);
        List<Order> order = eat("order", "by") ? orderList() : List.of();
        Ast.Expr limit = null, offset = null;
        while (true) {
            if (eat("limit")) {
                if (!eat("all")) limit = expr();
                if (eat(",")) { offset = limit; limit = expr(); }
            } else if (eat("offset")) { offset = expr(); if (!eat("rows")) eat("row"); }
            else if (eat("fetch")) {
                if (!eat("first")) need("next");
                limit = at("row") || at("rows") ? new Lit(1L, quernstone.type.Type.INTEGER) : expr();
                if (!eat("rows")) need("row");
                need("only");
            } else break;
        }
        if (order.isEmpty() && limit == null && offset == null && with.isEmpty() && b instanceof SetBody s && s.op().equals("paren")) return s.l();
        return new Query(rec, with, b, order, limit, offset);
    }
    private static Query wrap(Body b) {
        if (b instanceof SetBody s && s.op().equals("paren")) return s.l();
        return new Query(false, List.of(), b, List.of(), null, null);
    }
    /** INTERSECT binds tighter than UNION and EXCEPT. */
    private Body setOps(int level) {
        Body l = level == 0 ? setOps(1) : bodyTerm();
        while (level == 0 ? at("union") || at("except") : at("intersect")) {
            String op = word();
            boolean all = eat("all");
            if (!all) eat("distinct");
            l = new SetBody(op, all, wrap(l), wrap(level == 0 ? setOps(1) : bodyTerm()));
        }
        return l;
    }
    private Body bodyTerm() {
        if (eat("(")) {
            Query q = query();
            need(")");
            return new SetBody("paren", false, q, null);
        }
        if (eat("values")) {
            var rows = new ArrayList<List<Ast.Expr>>();
            do {
                need("(");
                var row = new ArrayList<Ast.Expr>();
                do row.add(expr()); while (eat(","));
                need(")");
                rows.add(row);
            } while (eat(","));
            return new ValuesBody(rows);
        }
        return select();
    }
    private Select select() {
        boolean distinct = false, fromFirst = eat("from");
        var on = new ArrayList<Ast.Expr>();
        var items = new ArrayList<Item>();
        From from = fromFirst ? fromList() : null;
        if (!fromFirst || at("select")) {
            need("select");
            if (eat("distinct")) {
                if (eat("on")) {
                    need("(");
                    do on.add(expr()); while (eat(","));
                    need(")");
                } else distinct = true;
            } else eat("all");
            do {
                if (at(")") || peek().kind() == K.END) break;
                items.add(item());
            } while (eat(","));
        } else items.add(new Item(new Star(null, List.of(), Map.of()), null));
        if (items.isEmpty()) throw error("expected a select list");
        if (!fromFirst && eat("from")) from = fromList();
        Ast.Expr where = eat("where") ? expr() : null;
        List<List<Ast.Expr>> sets = null;
        boolean all = false;
        if (eat("group", "by")) {
            if (at("all") && !peek(1).is("(")) { p++; all = true; }
            else sets = groupSets();
        }
        Ast.Expr having = eat("having") ? expr() : null;
        Map<String, WinSpec> win = new LinkedHashMap<>();
        if (eat("window")) do {
            String n = ident();
            need("as");
            need("(");
            win.put(n, winSpec());
        } while (eat(","));
        Ast.Expr qualify = eat("qualify") ? expr() : null;
        return new Select(distinct, on, items, from, where, sets, all, having, win, qualify);
    }
    private Item item() {
        if (eat("*")) return new Item(starTail(null), null);
        if ((peek().kind() == K.ID || peek().kind() == K.QUOTED) && peek(1).is(".") && peek(2).is("*")) {
            String q = ident();
            p += 2;
            return new Item(starTail(q), null);
        }
        Ast.Expr e = expr();
        if (eat("as")) return new Item(e, peek().kind() == K.STRING ? string() : word().toLowerCase(java.util.Locale.ROOT));
        return new Item(e, isIdent() ? ident() : null);
    }
    /** The comma list is the cross product of its elements' grouping sets. */
    private List<List<Ast.Expr>> groupSets() {
        List<List<Ast.Expr>> acc = List.of(List.of());
        do {
            var next = new ArrayList<List<Ast.Expr>>();
            var element = groupElement();
            for (var a : acc) for (var b : element) { var m = new ArrayList<>(a); m.addAll(b); next.add(m); }
            acc = next;
        } while (eat(","));
        return acc;
    }
    private List<List<Ast.Expr>> groupElement() {
        if (at("grouping", "sets")) {
            p += 2;
            need("(");
            var r = new ArrayList<List<Ast.Expr>>();
            do r.addAll(groupElement()); while (eat(","));
            need(")");
            return r;
        }
        if (at("rollup", "(") || at("cube", "(")) {
            boolean cube = word().equals("cube");
            need("(");
            var parts = new ArrayList<List<Ast.Expr>>();
            do parts.add(parenSet()); while (eat(","));
            need(")");
            var r = new ArrayList<List<Ast.Expr>>();
            if (cube) {
                if (parts.size() > 10) throw error("CUBE of more than 10 elements");
                for (int m = (1 << parts.size()) - 1; m >= 0; m--) {
                    var s = new LinkedHashSet<Ast.Expr>();
                    for (int i = 0; i < parts.size(); i++) if ((m >> (parts.size() - 1 - i) & 1) != 0) s.addAll(parts.get(i));
                    r.add(List.copyOf(s));
                }
            } else for (int k = parts.size(); k >= 0; k--) {
                var s = new LinkedHashSet<Ast.Expr>();
                for (int i = 0; i < k; i++) s.addAll(parts.get(i));
                r.add(List.copyOf(s));
            }
            return r;
        }
        return List.of(parenSet());
    }
    private List<Ast.Expr> parenSet() {
        if (at("(", ")")) { p += 2; return List.of(); }
        Ast.Expr e = expr();
        return e instanceof RowLit r ? r.items() : List.of(e);
    }

    // FROM

    private From fromList() {
        From f = joins();
        while (eat(",")) f = new JoinFrom("CROSS", f, joins(), null, List.of(), false);
        return f;
    }
    private From joins() {
        From l = factor();
        while (true) {
            int save = p;
            boolean natural = eat("natural");
            String kind = null;
            if (eat("asof")) {
                kind = eat("left") ? "ASOF_LEFT" : "ASOF";
                if (kind.equals("ASOF_LEFT")) eat("outer"); else eat("inner");
                need("join");
            } else if (eat("cross")) { kind = "CROSS"; need("join"); }
            else if (at("left") || at("right") || at("full")) {
                kind = word().toUpperCase();
                eat("outer");
                if (eat("semi")) kind = "SEMI"; else if (eat("anti")) kind = "ANTI";
                need("join");
            } else if (at("semi") || at("anti")) { kind = word().toUpperCase(); need("join"); }
            else if (at("inner") || at("join")) { eat("inner"); need("join"); kind = "INNER"; }
            if (kind == null) {
                p = save;
                return l;
            }
            From r = factor();
            Ast.Expr on = null;
            List<String> using = List.of();
            if (!kind.equals("CROSS") && !natural) {
                if (eat("on")) on = expr();
                else if (eat("using")) using = nameList();
                else if (!kind.equals("INNER")) throw error("expected ON or USING");
            }
            l = new JoinFrom(kind, l, r, on, using, natural);
        }
    }
    private From factor() {
        From f;
        boolean lateral = eat("lateral");
        if (at("(")) {
            if (startsQuery()) {
                int save = p;
                p++;
                Query q = null;
                try { q = query(); } catch (quernstone.type.SqlException e) { if (!toks.get(save + 1).is("(")) throw e; }
                if (q != null && eat(")")) {
                    String a = alias();
                    f = new SubFrom(q, a, a != null && at("(") ? nameList() : List.of(), lateral);
                    return pivots(f);
                }
                p = save;
            }
            need("(");
            f = fromList();
            need(")");
            return pivots(f);
        }
        if (eat("values")) {
            p--;
            f = new SubFrom(wrap(bodyTerm()), alias(), List.of(), false);
            return f;
        }
        if (peek().kind() == K.STRING) {
            String path = string();
            String fn = path.endsWith(".parquet") ? "read_parquet" : path.endsWith(".json") || path.endsWith(".ndjson") ? "read_json" : "read_csv";
            return pivots(new FnFrom(fn, List.of(str(path)), false, alias(), List.of()));
        }
        String n = ident();
        if (eat("(")) {
            var args = new ArrayList<Ast.Expr>();
            if (!at(")")) do args.add(expr()); while (eat(","));
            need(")");
            boolean ord = eat("with", "ordinality");
            String a = alias();
            f = new FnFrom(n, args, ord, a, a != null && at("(") ? nameList() : List.of());
            return pivots(f);
        }
        Ast.Expr version = null;
        if (at("at", "(")) {
            p += 2;
            need("version");
            need("=>");
            version = expr();
            need(")");
        } else if (at("for") && peek(1).is("version")) { p += 2; need("as"); need("of"); version = expr(); }
        String a = alias();
        f = new TableRef(n, version, a, a != null && at("(") ? nameList() : List.of());
        return pivots(f);
    }
    private From pivots(From f) {
        while (true) {
            if (at("pivot", "(")) {
                p += 2;
                var aggs = new ArrayList<Item>();
                do { Ast.Expr e = expr(); aggs.add(new Item(e, eat("as") ? ident() : !at("for") && isIdent() ? ident() : null)); } while (eat(","));
                need("for");
                Ast.Expr on = new Name(List.of(ident()));
                need("in");
                need("(");
                var vals = new ArrayList<Item>();
                do { Ast.Expr e = expr(); vals.add(new Item(e, eat("as") || isIdent() ? ident() : null)); } while (eat(","));
                need(")");
                var group = new ArrayList<Ast.Expr>();
                if (eat("group", "by")) do group.add(expr()); while (eat(","));
                need(")");
                f = new PivotFrom(f, aggs, on, vals, group, alias());
            } else if (at("unpivot", "(")) {
                p += 2;
                String value = ident();
                need("for");
                String name = ident();
                need("in");
                List<String> cols = nameList();
                need(")");
                f = new UnpivotFrom(f, value, name, cols, alias());
            } else return f;
        }
    }
}
