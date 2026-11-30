package quernstone.sql;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import quernstone.plan.Expr.BoundKind;
import quernstone.plan.Expr.Exclude;
import quernstone.plan.Expr.FrameMode;
import quernstone.sql.Ast.*;
import quernstone.sql.Lexer.K;
import quernstone.type.Interval;
import quernstone.type.SqlException;
import quernstone.type.Type;

/** Expressions, by recursive descent with one method per precedence level (loosest first). */
abstract class ExprParser extends Tokens {
    private static final Set<String> COMPARE = Set.of("=", "<>", "<", "<=", ">", ">=");
    private int depth;

    ExprParser(String sql) { super(sql); }
    abstract Query query();

    Ast.Expr expr() {
        if (++depth > 400) throw error("expression is nested too deeply");
        Ast.Expr e = and();
        while (eat("or")) e = new Bin("or", e, and());
        depth--;
        return e;
    }
    private Ast.Expr and() {
        Ast.Expr e = not();
        while (eat("and")) e = new Bin("and", e, not());
        return e;
    }
    private Ast.Expr not() {
        int n = 0;
        while (at("not") && !at("not", "exists")) { p++; n++; }
        Ast.Expr e = equality();
        if (n % 2 == 1) return new Un("not", e);
        return n > 0 ? new Un("not", new Un("not", e)) : e;
    }
    private Ast.Expr negate(boolean neg, Ast.Expr e) { return neg ? new Un("not", e) : e; }

    private Ast.Expr equality() {
        Ast.Expr e = relational();
        while (true) {
            if (at("=") || at("<>")) {
                String op = toks.get(p++).text();
                e = quantified(e, op, this::relational);
            } else if (eat("is")) {
                boolean neg = eat("not");
                if (eat("null")) e = negate(neg, new Un("is_null", e));
                else if (eat("true")) e = negate(neg, new Un("is_true", e));
                else if (eat("false")) e = negate(neg, new Un("is_false", e));
                else if (eat("unknown")) e = negate(neg, new Un("is_null", e));
                else if (eat("distinct")) { need("from"); e = negate(!neg, new Bin("is_not_distinct", e, relational())); }
                else e = negate(neg, new Bin("is_not_distinct", e, relational()));
            } else if (eat("isnull")) e = new Un("is_null", e);
            else if (eat("notnull")) e = new Un("not", new Un("is_null", e));
            else {
                boolean neg = at("not") && (peek(1).is("in") || peek(1).is("like") || peek(1).is("ilike") || peek(1).is("between") || peek(1).is("regexp"));
                if (neg) p++;
                if (eat("between")) {
                    boolean symmetric = eat("symmetric");
                    Ast.Expr lo = relational();
                    need("and");
                    Ast.Expr hi = relational();
                    Ast.Expr b = new Bin("and", new Bin(">=", e, lo), new Bin("<=", e, hi));
                    if (symmetric) b = new Bin("or", b, new Bin("and", new Bin(">=", e, hi), new Bin("<=", e, lo)));
                    e = negate(neg, b);
                } else if (at("like") || at("ilike")) {
                    String fn = toks.get(p++).text();
                    Ast.Expr pat = relational();
                    e = negate(neg, eat("escape") ? fn(fn, e, pat, relational()) : fn(fn, e, pat));
                } else if (eat("regexp")) e = negate(neg, fn("regexp_matches", e, relational()));
                else if (eat("in")) e = negate(neg, in(e));
                else if (at("~") || at("!~") || at("~*") || at("!~*")) {
                    String op = toks.get(p++).text();
                    Ast.Expr pat = relational();
                    if (op.endsWith("*")) pat = new Bin("||", new Lit("(?i)", Type.VARCHAR), pat);
                    e = negate(op.startsWith("!"), fn("regexp_matches", e, pat));
                } else return e;
            }
        }
    }
    private Ast.Expr in(Ast.Expr e) {
        if (eat("unnest")) {
            need("(");
            Ast.Expr l = expr();
            need(")");
            return new AnyList(e, "=", l);
        }
        need("(");
        if (startsQuery()) {
            Query q = query();
            need(")");
            return new Quant(e, "=", q);
        }
        var items = new ArrayList<Ast.Expr>();
        if (!at(")")) do items.add(expr()); while (eat(","));
        need(")");
        return new In(e, items);
    }
    boolean startsQuery() {
        int k = 0;
        while (peek(k).is("(")) k++;
        return peek(k).is("select") || peek(k).is("with") || peek(k).is("values") || k == 0 && peek().is("from");
    }
    private Ast.Expr quantified(Ast.Expr l, String op, java.util.function.Supplier<Ast.Expr> right) {
        boolean all = at("all", "(");
        if (!all && !at("any", "(") && !at("some", "(")) return new Bin(op, l, right.get());
        p += 2;
        String use = all ? negated(op) : op;
        Ast.Expr r;
        if (startsQuery()) r = new Quant(l, use, query());
        else r = new AnyList(l, use, expr());
        need(")");
        return negate(all, r);
    }
    private static String negated(String op) {
        return switch (op) { case "=" -> "<>"; case "<>" -> "="; case "<" -> ">="; case "<=" -> ">"; case ">" -> "<="; default -> "<"; };
    }
    private Ast.Expr relational() {
        Ast.Expr e = additive();
        while (COMPARE.contains(peek().text()) && peek().kind() == K.OP && !at("=") && !at("<>")) {
            String op = toks.get(p++).text();
            e = quantified(e, op, this::additive);
        }
        return e;
    }
    private Ast.Expr additive() {
        Ast.Expr e = multiplicative();
        while (at("+") || at("-")) { String op = toks.get(p++).text(); e = new Bin(op, e, multiplicative()); }
        return e;
    }
    private Ast.Expr multiplicative() {
        Ast.Expr e = concat();
        while (at("*") || at("/") || at("%")) { String op = toks.get(p++).text(); e = new Bin(op, e, concat()); }
        return e;
    }
    private Ast.Expr concat() {
        Ast.Expr e = unary();
        while (eat("||")) e = new Bin("||", e, unary());
        return e;
    }
    private Ast.Expr unary() {
        if (eat("-")) return new Un("neg", unary());
        if (eat("+")) return unary();
        return postfix(primary());
    }
    private Ast.Expr postfix(Ast.Expr e) {
        while (true) {
            if (eat("::")) e = new Cast(e, type(), false);
            else if (at("at", "time", "zone")) { p += 3; e = fn("at_time_zone", e, postfix(primary())); }
            else if (eat("collate")) ident();
            else if (eat("[")) {
                Ast.Expr a = at(":") ? null : expr();
                if (eat(":")) {
                    Ast.Expr b = at("]") ? null : expr();
                    e = new Slice(e, a, b);
                } else e = new Index(e, a);
                need("]");
            } else if (at(".") && !(e instanceof Name)) { p++; e = new Field(e, ident()); }
            else return e;
        }
    }
    static Ast.Expr fn(String name, Ast.Expr... a) { return new Fn(name, List.of(a), false, List.of(), List.of(), null, false, null); }
    static Lit str(String s) { return new Lit(s, Type.VARCHAR); }

    static Lit number(String t) {
        if (t.indexOf('e') >= 0 || t.indexOf('E') >= 0) return new Lit(Double.parseDouble(t), Type.DOUBLE);
        BigDecimal d = new BigDecimal(t);
        if (t.indexOf('.') < 0) {
            if (d.precision() < 19 || d.compareTo(BigDecimal.valueOf(Long.MAX_VALUE)) <= 0) {
                long v = d.longValueExact();
                return new Lit(v, v <= Integer.MAX_VALUE ? Type.INTEGER : Type.BIGINT);
            }
            if (d.precision() > 38) return new Lit(d.doubleValue(), Type.DOUBLE);
            return new Lit(d, Type.decimal(d.precision(), 0));
        }
        int pr = Math.max(d.precision(), d.scale());
        if (pr > 38) return new Lit(d.doubleValue(), Type.DOUBLE);
        return new Lit(d, Type.decimal(pr, Math.max(0, d.scale())));
    }

    private Ast.Expr primary() {
        var t = peek();
        switch (t.kind()) {
            case NUMBER -> { p++; return number(t.text()); }
            case STRING -> { p++; return str(t.text()); }
            case OP -> {
                if (eat("(")) {
                    if (startsQuery()) {
                        int save = p;
                        try {
                            Query q = query();
                            if (at(")")) { p++; return new Sub(q); }
                        } catch (SqlException e) { if (!at0(save, "(")) throw e; }
                        p = save;
                    }
                    Ast.Expr e = expr();
                    if (at(",")) {
                        var items = new ArrayList<>(List.of(e));
                        while (eat(",")) items.add(expr());
                        e = new RowLit(List.copyOf(items));
                    }
                    need(")");
                    return e;
                }
                if (at("[")) return list();
                if (eat("{")) {
                    var names = new ArrayList<String>();
                    var vals = new ArrayList<Ast.Expr>();
                    if (!at("}")) do {
                        names.add(peek().kind() == K.STRING ? string() : word());
                        need(":");
                        vals.add(expr());
                    } while (eat(","));
                    need("}");
                    return new StructLit(names, vals);
                }
                throw error("expected an expression");
            }
            case END -> throw error("expected an expression");
            default -> { }
        }
        if (t.kind() == K.ID) {
            switch (t.text()) {
                case "null" -> { p++; return new Lit(null, Type.NULL); }
                case "true" -> { p++; return new Lit(true, Type.BOOLEAN); }
                case "false" -> { p++; return new Lit(false, Type.BOOLEAN); }
                case "case" -> { return caseExpr(); }
                case "exists" -> { p++; return exists(); }
                case "not" -> { p++; need("exists"); return new Un("not", exists()); }
                case "cast", "try_cast" -> {
                    p++;
                    need("(");
                    Ast.Expr e = expr();
                    need("as");
                    Type ty = type();
                    need(")");
                    return new Cast(e, ty, t.text().startsWith("try"));
                }
                case "current_date", "current_timestamp", "localtimestamp" -> {
                    p++;
                    if (eat("(")) need(")");
                    return fn(t.text());
                }
                case "date", "timestamp", "timestamptz" -> {
                    int k = 1;
                    Type ty = t.text().equals("date") ? Type.DATE : t.text().equals("timestamp") ? Type.TIMESTAMP : Type.TIMESTAMPTZ;
                    if (peek(1).is("with") && peek(2).is("time") && peek(3).is("zone")) { k = 4; ty = Type.TIMESTAMPTZ; }
                    if (peek(k).kind() == K.STRING) { p += k; return new Cast(str(string()), ty, false); }
                }
                case "interval" -> { if (peek(1).kind() == K.STRING || peek(1).kind() == K.NUMBER || peek(1).is("-")) return interval(); }
                case "array" -> { if (peek(1).is("[")) { p++; return list(); } }
                case "map" -> { if (peek(1).is("{")) return mapLit(); }
                case "row" -> {
                    if (peek(1).is("(")) {
                        p += 2;
                        var items = new ArrayList<Ast.Expr>();
                        if (!at(")")) do items.add(expr()); while (eat(","));
                        need(")");
                        return new RowLit(items);
                    }
                }
                default -> { }
            }
            if (RESERVED.contains(t.text()) && !((t.text().equals("left") || t.text().equals("right")) && peek(1).is("("))) throw error("expected an expression");
        }
        if (peek(1).is("(")) return function();
        var parts = new ArrayList<String>();
        parts.add(ident());
        while (at(".")) {
            if (peek(1).is("*")) break;
            p++;
            parts.add(peek().kind() == K.QUOTED ? ident() : word());
        }
        return new Name(List.copyOf(parts));
    }
    private boolean at0(int pos, String s) { return toks.get(pos).is(s); }
    private Ast.Expr exists() {
        need("(");
        Query q = query();
        need(")");
        return new Exists(q);
    }
    private Ast.Expr list() {
        need("[");
        var r = new ArrayList<Ast.Expr>();
        if (!at("]")) do r.add(expr()); while (eat(","));
        need("]");
        return new ListLit(r);
    }
    private Ast.Expr mapLit() {
        p += 2;
        var k = new ArrayList<Ast.Expr>();
        var v = new ArrayList<Ast.Expr>();
        if (!at("}")) do { k.add(expr()); need(":"); v.add(expr()); } while (eat(","));
        need("}");
        return new MapLit(k, v);
    }
    private Ast.Expr caseExpr() {
        need("case");
        Ast.Expr operand = at("when") ? null : expr(), orElse = null;
        var w = new ArrayList<Ast.Expr>();
        var t = new ArrayList<Ast.Expr>();
        while (eat("when")) { w.add(expr()); need("then"); t.add(expr()); }
        if (w.isEmpty()) throw error("expected WHEN");
        if (eat("else")) orElse = expr();
        need("end");
        return new Case(operand, w, t, orElse);
    }
    private Ast.Expr interval() {
        need("interval");
        boolean neg = eat("-");
        if (peek().kind() == K.NUMBER) {
            String n = toks.get(p++).text();
            return new Lit(sign(parseInterval(n + " " + word()), neg), Type.INTERVAL);
        }
        String s = string();
        if (s.trim().matches("-?[0-9.]+") && peek().kind() == K.ID && unit(peek().text()) != 0) s = s + " " + word();
        return new Lit(sign(parseInterval(s), neg), Type.INTERVAL);
    }
    private static Interval sign(Interval i, boolean neg) { return neg ? i.negate() : i; }
    /** Months are negative codes, days 1, anything else is a number of microseconds; 0 is unknown. */
    private static long unit(String u) {
        return switch (u.endsWith("s") && u.length() > 2 ? u.substring(0, u.length() - 1) : u) {
            case "year", "yr", "y" -> -12;
            case "quarter" -> -3;
            case "month", "mon" -> -1;
            case "decade" -> -120;
            case "century" -> -1200;
            case "week", "w" -> 7;
            case "day", "d" -> 1;
            case "hour", "hr", "h" -> 3_600_000_000L;
            case "minute", "min", "m" -> 60_000_000L;
            case "second", "sec", "s" -> 1_000_000L;
            case "millisecond", "ms" -> 1_000L;
            case "microsecond", "us" -> 2;
            default -> 0;
        };
    }
    public static Interval parseInterval(String text) {
        String s = text.trim().toLowerCase(java.util.Locale.ROOT);
        Interval r = new Interval(0, 0, 0);
        var m = java.util.regex.Pattern.compile("\\G\\s*(?:(-?)(\\d+):(\\d\\d)(?::(\\d\\d(?:\\.\\d+)?))?|([+-]?[0-9]+(?:\\.[0-9]+)?)\\s*([a-z]+))\\s*").matcher(s);
        int end = 0;
        try {
            while (m.find()) {
                end = m.end();
                if (m.group(2) != null) {
                    long us = Long.parseLong(m.group(2)) * 3_600_000_000L + Long.parseLong(m.group(3)) * 60_000_000L
                        + (m.group(4) == null ? 0 : new BigDecimal(m.group(4)).movePointRight(6).longValue());
                    r = r.plus(new Interval(0, 0, m.group(1).isEmpty() ? us : -us));
                    continue;
                }
                BigDecimal v = new BigDecimal(m.group(5));
                long u = unit(m.group(6));
                if (u == 0) throw new SqlException("unknown interval unit '" + m.group(6) + "'");
                if (u < 0) r = r.plus(new Interval(v.multiply(BigDecimal.valueOf(-u)).intValueExact(), 0, 0));
                else if (u == 1 || u == 7) {
                    BigDecimal days = v.multiply(BigDecimal.valueOf(u));
                    int whole = days.intValue();
                    r = r.plus(new Interval(0, whole, days.subtract(BigDecimal.valueOf(whole)).multiply(BigDecimal.valueOf(Interval.DAY)).longValue()));
                } else r = r.plus(new Interval(0, 0, v.multiply(BigDecimal.valueOf(u == 2 ? 1 : u)).longValue()));
            }
        } catch (ArithmeticException e) { throw new SqlException("interval out of range: '" + text + "'", e); }
        if (end != s.length() || s.isEmpty()) throw new SqlException("cannot read interval '" + text + "'");
        return r;
    }

    private Ast.Expr function() {
        String name = word();
        need("(");
        switch (name) {
            case "extract" -> {
                String part = peek().kind() == K.STRING ? string() : word();
                need("from");
                Ast.Expr e = expr();
                need(")");
                return fn("date_part", str(part), e);
            }
            case "position" -> {
                Ast.Expr a = additive();
                if (eat("in")) { Ast.Expr b = expr(); need(")"); return fn("strpos", b, a); }
                need(",");
                Ast.Expr b = expr();
                need(")");
                return fn("strpos", a, b);
            }
            case "trim" -> {
                String side = eat("leading") ? "ltrim" : eat("trailing") ? "rtrim" : "trim";
                eat("both");
                Ast.Expr a = at("from") ? null : expr();
                Ast.Expr r;
                if (eat("from")) { Ast.Expr e = expr(); r = a == null ? fn(side, e) : fn(side, e, a); }
                else r = eat(",") ? fn(side, a, expr()) : fn(side, a);
                need(")");
                return r;
            }
            default -> { }
        }
        boolean distinct = eat("distinct");
        if (!distinct) eat("all");
        var args = new ArrayList<Ast.Expr>();
        List<Order> order = List.of(), within = List.of();
        boolean ignore = false;
        if (eat("*")) { if (!name.equals("count")) throw error("only count accepts *"); }
        else if (!at(")") && !at("order")) {
            do {
                if (startsQuery() && !at("(")) args.add(new Sub(query())); else args.add(expr());
            } while (eat(","));
            if (name.startsWith("substr") && eat("from")) { args.add(expr()); if (eat("for")) args.add(expr()); }
        }
        if (eat("order", "by")) order = orderList();
        if (eat("ignore", "nulls")) ignore = true; else eat("respect", "nulls");
        need(")");
        if (eat("within")) {
            need("group");
            need("(");
            if (!eat("order", "by")) throw error("expected ORDER BY");
            within = orderList();
            need(")");
        }
        Ast.Expr filter = null;
        if (at("filter", "(")) {
            p += 2;
            eat("where");
            filter = expr();
            need(")");
        }
        if (eat("ignore", "nulls")) ignore = true; else eat("respect", "nulls");
        WinSpec over = null;
        if (eat("over")) over = eat("(") ? winSpec() : new WinSpec(ident(), List.of(), List.of(), null);
        return new Fn(name, List.copyOf(args), distinct, order, within, filter, ignore, over);
    }
    List<Order> orderList() {
        var r = new ArrayList<Order>();
        do {
            Ast.Expr e = expr();
            boolean desc = eat("desc");
            if (!desc) eat("asc");
            Boolean nf = null;
            if (eat("nulls")) { nf = eat("first"); if (!nf) need("last"); }
            r.add(new Order(e, desc, nf));
        } while (eat(","));
        return r;
    }
    /** After the opening parenthesis. */
    WinSpec winSpec() {
        String base = isIdent() && !at("partition") && !at("rows") && !at("range") && !at("groups") ? ident() : null;
        var part = new ArrayList<Ast.Expr>();
        List<Order> order = List.of();
        if (eat("partition", "by")) do part.add(expr()); while (eat(","));
        if (eat("order", "by")) order = orderList();
        Frame f = null;
        if (at("rows") || at("range") || at("groups")) {
            FrameMode mode = FrameMode.valueOf(word().toUpperCase());
            FBound a, b = new FBound(BoundKind.CURRENT, null);
            if (eat("between")) { a = bound(); need("and"); b = bound(); } else a = bound();
            Exclude ex = Exclude.NONE;
            if (eat("exclude")) {
                if (eat("current")) { need("row"); ex = Exclude.CURRENT_ROW; }
                else if (eat("group")) ex = Exclude.GROUP;
                else if (eat("ties")) ex = Exclude.TIES;
                else { need("no"); need("others"); }
            }
            if (a.kind() == BoundKind.UNBOUNDED_FOLLOWING || b.kind() == BoundKind.UNBOUNDED_PRECEDING || a.kind().ordinal() > b.kind().ordinal())
                throw error("frame starts after it ends");
            f = new Frame(mode, a, b, ex);
        }
        need(")");
        return new WinSpec(base, part, order, f);
    }
    private FBound bound() {
        if (eat("current")) { need("row"); return new FBound(BoundKind.CURRENT, null); }
        if (eat("unbounded")) {
            if (eat("preceding")) return new FBound(BoundKind.UNBOUNDED_PRECEDING, null);
            need("following");
            return new FBound(BoundKind.UNBOUNDED_FOLLOWING, null);
        }
        Ast.Expr e = additive();
        if (eat("preceding")) return new FBound(BoundKind.PRECEDING, e);
        need("following");
        return new FBound(BoundKind.FOLLOWING, e);
    }
    /** t.* and * with EXCLUDE / REPLACE. */
    Star starTail(String qualifier) {
        var ex = new ArrayList<String>();
        Map<String, Ast.Expr> rep = new LinkedHashMap<>();
        if (eat("exclude")) { if (at("(")) ex.addAll(nameList()); else ex.add(ident()); }
        if (eat("replace")) {
            need("(");
            do { Ast.Expr e = expr(); need("as"); rep.put(ident(), e); } while (eat(","));
            need(")");
        }
        return new Star(qualifier, ex, rep);
    }
}
