package quernstone.exec.expr;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import quernstone.exec.regex.Regex;
import quernstone.plan.Expr;
import quernstone.type.SqlException;
import quernstone.type.Type;

/** Every scalar function over boxed values. This is the definition the vectorised and generated code must agree with. */
public final class Scalars {
    private Scalars() { }

    /** Evaluates an expression without columns or subqueries. */
    public static Object eval(Expr e) {
        return switch (e) {
            case Expr.Const c -> c.value();
            case Expr.Cast c -> cast(eval(c.arg()), c.arg().type(), c.type(), c.lenient());
            case Expr.Case c -> {
                for (int i = 0; i < c.whens().size(); i++) if (Boolean.TRUE.equals(eval(c.whens().get(i)))) yield eval(c.thens().get(i));
                yield eval(c.orElse());
            }
            case Expr.Call c -> call(c, Scalars::eval);
            case Expr.Col c -> throw new SqlException("column " + c.name() + " is not allowed in a constant expression");
            case Expr.Subquery s -> throw new SqlException("a subquery is not allowed in a constant expression");
        };
    }
    /** Evaluates a call with its arguments taken lazily, so AND, OR, COALESCE and IN short-circuit. */
    static Object call(Expr.Call c, java.util.function.Function<Expr, Object> ev) {
        List<Expr> a = c.args();
        switch (c.fn()) {
            case "and", "or" -> {
                boolean stop = c.fn().equals("or"), unknown = false;
                for (Expr x : a) {
                    Object v = ev.apply(x);
                    if (v == null) unknown = true; else if ((Boolean) v == stop) return stop;
                }
                return unknown ? null : (Object) !stop;
            }
            case "coalesce", "ifnull" -> {
                for (Expr x : a) {
                    Object v = ev.apply(x);
                    if (v != null) return v;
                }
                return null;
            }
            default -> { }
        }
        Object[] v = new Object[a.size()];
        Type[] t = new Type[v.length];
        for (int i = 0; i < v.length; i++) { v[i] = ev.apply(a.get(i)); t[i] = a.get(i).type(); }
        return eval(c.fn(), v, t, c.type());
    }
    static Object cast(Object v, Type from, Type to, boolean lenient) {
        if (!lenient) return Casts.cast(v, from, to);
        try { return Casts.cast(v, from, to); } catch (SqlException e) { return null; }
    }

    public static Object eval(String fn, Object[] a, Type[] t, Type r) {
        switch (fn) {
            case "and", "or": {
                boolean stop = fn.equals("or"), unknown = false;
                for (Object v : a) if (v == null) unknown = true; else if ((Boolean) v == stop) return stop;
                return unknown ? null : (Object) !stop;
            }
            case "is_null": return a[0] == null;
            case "is_not_null": return a[0] != null;
            case "is_not_distinct": return Values.equal(a[0], a[1], t[0]);
            case "is_distinct": return !Values.equal(a[0], a[1], t[0]);
            case "is_true": return Boolean.TRUE.equals(a[0]);
            case "is_false": return Boolean.FALSE.equals(a[0]);
            case "in": {
                if (a.length == 1) return false;
                if (a[0] == null) return null;
                boolean unknown = false;
                for (int i = 1; i < a.length; i++) if (a[i] == null) unknown = true; else if (Values.compare(a[0], a[i], t[0]) == 0) return true;
                return unknown ? null : (Object) false;
            }
            case "coalesce", "ifnull": for (Object v : a) if (v != null) return v; return null;
            case "nullif": return a[0] == null || a[1] != null && Values.compare(a[0], a[1], t[0]) == 0 ? null : a[0];
            case "greatest", "least": {
                Object best = null;
                for (Object v : a) if (v != null && (best == null || Values.compare(v, best, r) * (fn.equals("greatest") ? 1 : -1) > 0)) best = v;
                return best;
            }
            case "typeof": return t[0].toString();
            case "hash": { long h = 0; for (Object v : a) h = h * 31 + Values.hash(v); return h; }
            case "concat": { var sb = new StringBuilder(); for (Object v : a) if (v != null) sb.append((String) v); return sb.toString(); }
            case "concat_ws": {
                if (a[0] == null) return null;
                var parts = new ArrayList<String>();
                for (int i = 1; i < a.length; i++) if (a[i] != null) parts.add((String) a[i]);
                return String.join((String) a[0], parts);
            }
            case "list_value", "row", "struct_pack": return new ArrayList<>(java.util.Arrays.asList(a));
            default: break;
        }
        for (Object v : a) if (v == null) return null;
        try {
            return strict(fn, a, t, r);
        } catch (ArithmeticException e) {
            throw new SqlException("integer overflow in " + fn, e);
        } catch (java.time.DateTimeException e) {
            throw new SqlException("date out of range or bad time zone in " + fn + ": " + e.getMessage(), e);
        }
    }
    private static String str(Object o) { return (String) o; }
    private static long lng(Object o) { return (Long) o; }
    private static double dbl(Object o) { return (Double) o; }
    private static int small(long v) { return (int) Math.max(-1_000_000_000L, Math.min(1_000_000_000L, v)); }

    private static Object strict(String fn, Object[] a, Type[] t, Type r) {
        switch (fn) {
            case "not": return !(Boolean) a[0];
            case "=": return Values.compare(a[0], a[1], t[0]) == 0;
            case "<>": return Values.compare(a[0], a[1], t[0]) != 0;
            case "<": return Values.compare(a[0], a[1], t[0]) < 0;
            case "<=": return Values.compare(a[0], a[1], t[0]) <= 0;
            case ">": return Values.compare(a[0], a[1], t[0]) > 0;
            case ">=": return Values.compare(a[0], a[1], t[0]) >= 0;
            case "+", "-", "*", "/", "%", "mod": return Arith.binary(fn.equals("mod") ? "%" : fn, a[0], a[1], t[0], t[1], r);
            case "neg": return Arith.negate(a[0]);
            case "abs": return a[0] instanceof Long l ? (Object) Math.absExact(l) : a[0] instanceof Double d ? (Object) Math.abs(d) : ((BigDecimal) a[0]).abs();
            case "sign": return (long) (a[0] instanceof Long l ? Long.signum(l) : a[0] instanceof Double d ? (int) Math.signum(d) : ((BigDecimal) a[0]).signum());
            case "round", "trunc", "floor", "ceil", "ceiling": return Arith.round(fn, a[0], a.length > 1 ? small(lng(a[1])) : 0, r);
            case "sqrt": return dbl(a[0]) < 0 ? null : (Object) Math.sqrt(dbl(a[0]));
            case "cbrt": return Math.cbrt(dbl(a[0]));
            case "exp": return Math.exp(dbl(a[0]));
            case "ln": return dbl(a[0]) <= 0 ? null : (Object) Math.log(dbl(a[0]));
            case "log": return dbl(a[0]) <= 0 || a.length > 1 && (dbl(a[1]) <= 0 || dbl(a[0]) == 1) ? null : (Object) (a.length == 1 ? Math.log10(dbl(a[0])) : Math.log(dbl(a[1])) / Math.log(dbl(a[0])));
            case "log10": return dbl(a[0]) <= 0 ? null : (Object) Math.log10(dbl(a[0]));
            case "log2": return dbl(a[0]) <= 0 ? null : (Object) (Math.log(dbl(a[0])) / Math.log(2));
            case "pow", "power": return Math.pow(dbl(a[0]), dbl(a[1]));
            case "sin": return Math.sin(dbl(a[0]));
            case "cos": return Math.cos(dbl(a[0]));
            case "tan": return Math.tan(dbl(a[0]));
            case "atan": return Math.atan(dbl(a[0]));
            case "atan2": return Math.atan2(dbl(a[0]), dbl(a[1]));
            case "gcd": { long x = Math.absExact(lng(a[0])), y = Math.absExact(lng(a[1])); while (y != 0) { long z = x % y; x = y; y = z; } return x; }
            case "||": return a[0] instanceof String s ? (Object) (s + a[1]) : Nested.concat(a);
            case "like", "ilike": return Text.like(str(a[0]), str(a[1]), a.length > 2 ? str(a[2]) : null, fn.equals("ilike"));
            case "upper": return str(a[0]).toUpperCase(java.util.Locale.ROOT);
            case "lower": return str(a[0]).toLowerCase(java.util.Locale.ROOT);
            case "length", "list_length", "len", "array_length", "cardinality":
                return a[0] instanceof String s ? (long) s.codePointCount(0, s.length()) : a[0] instanceof Map<?, ?> m ? (long) m.size() : (long) ((List<?>) a[0]).size();
            case "substr", "substring": return Text.substr(str(a[0]), lng(a[1]), a.length > 2 ? lng(a[2]) : null);
            case "trim": return Text.trim(str(a[0]), a.length > 1 ? str(a[1]) : " ", true, true);
            case "ltrim": return Text.trim(str(a[0]), a.length > 1 ? str(a[1]) : " ", true, false);
            case "rtrim": return Text.trim(str(a[0]), a.length > 1 ? str(a[1]) : " ", false, true);
            case "replace": return str(a[1]).isEmpty() ? a[0] : str(a[0]).replace(str(a[1]), str(a[2]));
            case "instr", "strpos": { int i = str(a[0]).indexOf(str(a[1])); return i < 0 ? 0L : str(a[0]).codePointCount(0, i) + 1L; }
            case "starts_with": return str(a[0]).startsWith(str(a[1]));
            case "ends_with": return str(a[0]).endsWith(str(a[1]));
            case "contains": return a[0] instanceof String s ? (Object) s.contains(str(a[1])) : Nested.contains((List<?>) a[0], a[1], t[1]);
            case "list_contains": return Nested.contains((List<?>) a[0], a[1], t[1]);
            case "lpad", "rpad": return Text.pad(str(a[0]), lng(a[1]), a.length > 2 ? str(a[2]) : " ", fn.equals("lpad"));
            case "repeat": return Text.repeat(str(a[0]), lng(a[1]));
            case "reverse": return new StringBuilder(str(a[0])).reverse().toString();
            case "left": { long n = lng(a[1]), len = str(a[0]).codePointCount(0, str(a[0]).length()); return Text.slice(str(a[0]), 0, n < 0 ? Math.max(0, len + n) : Math.min(n, len)); }
            case "right": { long n = lng(a[1]), len = str(a[0]).codePointCount(0, str(a[0]).length()); return Text.slice(str(a[0]), n < 0 ? Math.min(len, -n) : Math.max(0, len - n), len); }
            case "split_part": {
                List<String> p = Text.split(str(a[0]), str(a[1]));
                long i = lng(a[2]) < 0 ? p.size() + lng(a[2]) : lng(a[2]) - 1;
                return i < 0 || i >= p.size() ? "" : p.get((int) i);
            }
            case "string_split": return new ArrayList<Object>(Text.split(str(a[0]), str(a[1])));
            case "ascii": return str(a[0]).isEmpty() ? 0L : (long) str(a[0]).codePointAt(0);
            case "chr": { long c = lng(a[0]); if (c < 1 || c > 0x10FFFF || c >= 0xD800 && c < 0xE000) throw new SqlException("chr(" + c + ") is not a character"); return Character.toString((int) c); }
            case "regexp_matches": return Regex.compile(str(a[1]), a.length > 2 ? str(a[2]) : "").matches(str(a[0]));
            case "regexp_extract": return Regex.compile(str(a[1]), "").extract(str(a[0]), a.length > 2 ? small(lng(a[2])) : 0);
            case "regexp_replace": { String f = a.length > 3 ? str(a[3]) : ""; return Regex.compile(str(a[1]), f.replace("g", "")).replace(str(a[0]), str(a[2]), f.contains("g")); }
            case "list_concat": return Nested.concat(a);
            case "list_slice": return a[0] instanceof String s ? Text.substr(s, lng(a[1]), Math.max(0, lng(a[2]) - lng(a[1]) + 1)) : Nested.slice((List<?>) a[0], lng(a[1]), lng(a[2]));
            case "element_at": return a[0] instanceof Map<?, ?> m ? Nested.get(m, a[1], t[0].fields().get(0).type()) : Nested.at((List<?>) a[0], lng(a[1]));
            case "list_distinct": return Nested.distinct((List<?>) a[0], t[0].elem());
            case "list_sort": return Nested.sort((List<?>) a[0], t[0].elem());
            case "range": return Nested.range(a);
            case "struct_extract": return Nested.field((List<?>) a[0], a[1], t[0]);
            case "map_from_lists": return Nested.map((List<?>) a[0], (List<?>) a[1]);
            case "map_keys": return new ArrayList<Object>(((Map<?, ?>) a[0]).keySet());
            case "map_values": return new ArrayList<Object>(((Map<?, ?>) a[0]).values());
            case "date_trunc": return Dates.trunc(str(a[0]), lng(a[1]));
            case "date_part": return Dates.part(str(a[0]), a[1], t[1]);
            case "make_date": return java.time.LocalDate.of(Math.toIntExact(lng(a[0])), Math.toIntExact(lng(a[1])), Math.toIntExact(lng(a[2]))).toEpochDay();
            case "at_time_zone": return Dates.atZone(lng(a[0]), str(a[1]), t[0]);
            default: throw new SqlException("unknown function " + fn);
        }
    }
}
