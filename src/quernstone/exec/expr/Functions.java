package quernstone.exec.expr;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import quernstone.type.SqlException;
import quernstone.type.Type;
import quernstone.type.Type.Kind;

/** Function signatures: which names exist, what they return and what their arguments are coerced to. */
public final class Functions {
    public record Sig(Type result, List<Type> args) { }
    private static final Set<String> AGG = Set.of("count", "count_star", "sum", "total", "avg", "min", "max", "any_value", "first", "last", "bool_and", "bool_or", "stddev", "stddev_samp", "stddev_pop", "variance", "var_samp", "var_pop",
        "corr", "covar_samp", "covar_pop", "string_agg", "group_concat", "list", "array_agg", "approx_count_distinct", "approx_quantile", "quantile_cont", "quantile_disc", "median", "mode", "arg_min", "arg_max",
        "bit_and", "bit_or", "bit_xor", "histogram");
    private static final Set<String> WIN = Set.of("row_number", "rank", "dense_rank", "percent_rank", "cume_dist", "ntile", "lag", "lead", "first_value", "last_value", "nth_value");
    private Functions() { }

    public static boolean isAggregate(String fn) { return AGG.contains(fn); }
    public static boolean isWindow(String fn) { return WIN.contains(fn); }

    private static SqlException none(String fn, List<Type> a) { return new SqlException("no function " + fn + a.toString().replace('[', '(').replace(']', ')')); }
    private static void arity(String fn, List<Type> a, int min, int max) { if (a.size() < min || a.size() > max) throw new SqlException(fn + " takes " + (min == max ? "" + min : min + " to " + max) + " arguments, got " + a.size()); }
    private static Sig sig(Type r, Type... a) { return new Sig(r, List.of(a)); }
    private static Sig same(Type r, int n, Type a) { return new Sig(r, Collections.nCopies(n, a)); }
    private static Type common(List<Type> a) {
        Type t = Type.NULL;
        for (Type x : a) t = Type.common(t, x);
        return t;
    }

    public static Sig scalar(String fn, List<Type> a) {
        int n = a.size();
        Type x = n > 0 ? a.get(0) : Type.NULL, y = n > 1 ? a.get(1) : Type.NULL;
        switch (fn) {
            case "and", "or": arity(fn, a, 1, 1 << 20); return same(Type.BOOLEAN, n, Type.BOOLEAN);
            case "not", "is_true", "is_false": arity(fn, a, 1, 1); return sig(Type.BOOLEAN, Type.BOOLEAN);
            case "=", "<>", "<", "<=", ">", ">=", "is_distinct", "is_not_distinct": arity(fn, a, 2, 2); return same(Type.BOOLEAN, 2, common(a));
            case "in": arity(fn, a, 1, 1 << 20); return same(Type.BOOLEAN, n, common(a));
            case "is_null", "is_not_null": arity(fn, a, 1, 1); return sig(Type.BOOLEAN, x);
            case "+", "-", "*", "/", "%", "mod": arity(fn, a, 2, 2); return arithmetic(fn.equals("mod") ? "%" : fn, x, y, a);
            case "neg": arity(fn, a, 1, 1);
                if (x.kind() == Kind.INTERVAL || x.kind() == Kind.DOUBLE || x.isDecimal()) return sig(x, x);
                if (x.isInt() || x.kind() == Kind.NULL || x.kind() == Kind.BOOLEAN) return sig(Type.BIGINT, Type.BIGINT);
                throw none(fn, a);
            case "||": arity(fn, a, 2, 2);
                if (x.kind() == Kind.LIST && y.kind() == Kind.LIST) { Type t = common(a); return same(t, 2, t); }
                return same(Type.VARCHAR, 2, Type.VARCHAR);
            case "like", "ilike": arity(fn, a, 2, 3); return same(Type.BOOLEAN, n, Type.VARCHAR);
            case "upper", "lower", "reverse": arity(fn, a, 1, 1); return sig(Type.VARCHAR, Type.VARCHAR);
            case "length": arity(fn, a, 1, 1); if (x.kind() == Kind.LIST || x.kind() == Kind.MAP) return sig(Type.BIGINT, x); return sig(Type.BIGINT, Type.VARCHAR);
            case "substr", "substring": arity(fn, a, 2, 3); return n == 2 ? sig(Type.VARCHAR, Type.VARCHAR, Type.BIGINT) : sig(Type.VARCHAR, Type.VARCHAR, Type.BIGINT, Type.BIGINT);
            case "trim", "ltrim", "rtrim": arity(fn, a, 1, 2); return same(Type.VARCHAR, n, Type.VARCHAR);
            case "replace": arity(fn, a, 3, 3); return same(Type.VARCHAR, 3, Type.VARCHAR);
            case "instr", "strpos": arity(fn, a, 2, 2); return same(Type.BIGINT, 2, Type.VARCHAR);
            case "starts_with", "ends_with": arity(fn, a, 2, 2); return same(Type.BOOLEAN, 2, Type.VARCHAR);
            case "contains": arity(fn, a, 2, 2); if (x.kind() == Kind.LIST) return listElem(x, y); return same(Type.BOOLEAN, 2, Type.VARCHAR);
            case "lpad", "rpad": arity(fn, a, 2, 3); return n == 2 ? sig(Type.VARCHAR, Type.VARCHAR, Type.BIGINT) : sig(Type.VARCHAR, Type.VARCHAR, Type.BIGINT, Type.VARCHAR);
            case "repeat", "left", "right": arity(fn, a, 2, 2); return sig(Type.VARCHAR, Type.VARCHAR, Type.BIGINT);
            case "split_part": arity(fn, a, 3, 3); return sig(Type.VARCHAR, Type.VARCHAR, Type.VARCHAR, Type.BIGINT);
            case "string_split": arity(fn, a, 2, 2); return same(Type.list(Type.VARCHAR), 2, Type.VARCHAR);
            case "concat", "concat_ws": arity(fn, a, 1, 1 << 20); return same(Type.VARCHAR, n, Type.VARCHAR);
            case "ascii": arity(fn, a, 1, 1); return sig(Type.BIGINT, Type.VARCHAR);
            case "chr": arity(fn, a, 1, 1); return sig(Type.VARCHAR, Type.BIGINT);
            case "regexp_matches": arity(fn, a, 2, 3); return same(Type.BOOLEAN, n, Type.VARCHAR);
            case "regexp_extract": arity(fn, a, 2, 3); return n == 2 ? same(Type.VARCHAR, 2, Type.VARCHAR) : sig(Type.VARCHAR, Type.VARCHAR, Type.VARCHAR, Type.BIGINT);
            case "regexp_replace": arity(fn, a, 3, 4); return same(Type.VARCHAR, n, Type.VARCHAR);
            case "abs", "sign": arity(fn, a, 1, 1);
                if (x.isDecimal()) return sig(fn.equals("abs") ? x : Type.BIGINT, x);
                if (x.kind() == Kind.DOUBLE) return sig(fn.equals("abs") ? x : Type.BIGINT, x);
                return sig(Type.BIGINT, Type.BIGINT);
            case "round", "trunc": arity(fn, a, 1, 2);
                if (x.kind() == Kind.DOUBLE) return n == 1 ? sig(x, x) : sig(x, x, Type.BIGINT);
                if (x.isDecimal()) return n == 1 ? sig(Type.decimal(Math.min(38, x.p() - x.s() + 1), 0), x) : sig(Type.decimal(Math.min(38, x.p() + 1), x.s()), x, Type.BIGINT);
                return n == 1 ? sig(Type.BIGINT, Type.BIGINT) : sig(Type.BIGINT, Type.BIGINT, Type.BIGINT);
            case "floor", "ceil", "ceiling": arity(fn, a, 1, 1);
                if (x.kind() == Kind.DOUBLE) return sig(x, x);
                if (x.isDecimal()) return sig(Type.decimal(Math.min(38, x.p() - x.s() + 1), 0), x);
                return sig(Type.BIGINT, Type.BIGINT);
            case "sqrt", "cbrt", "exp", "ln", "log10", "log2", "sin", "cos", "tan", "atan": arity(fn, a, 1, 1); return sig(Type.DOUBLE, Type.DOUBLE);
            case "log": arity(fn, a, 1, 2); return same(Type.DOUBLE, n, Type.DOUBLE);
            case "pow", "power", "atan2": arity(fn, a, 2, 2); return same(Type.DOUBLE, 2, Type.DOUBLE);
            case "gcd": arity(fn, a, 2, 2); return same(Type.BIGINT, 2, Type.BIGINT);
            case "greatest", "least", "coalesce": { arity(fn, a, 1, 1 << 20); Type t = common(a); return same(t, n, t); }
            case "ifnull": { arity(fn, a, 2, 2); Type t = common(a); return same(t, n, t); }
            case "nullif": { arity(fn, a, 2, 2); Type t = common(a); return same(t, 2, t); }
            case "hash": arity(fn, a, 1, 1 << 20); return new Sig(Type.BIGINT, a);
            case "typeof": arity(fn, a, 1, 1); return new Sig(Type.VARCHAR, a);
            case "list_value": { Type t = common(a); return same(Type.list(t), n, t); }
            case "list_length", "len", "array_length", "cardinality": arity(fn, a, 1, 1);
                if (x.kind() == Kind.VARCHAR || x.kind() == Kind.NULL) return sig(Type.BIGINT, Type.VARCHAR);
                if (x.kind() != Kind.LIST && x.kind() != Kind.MAP) throw none(fn, a);
                return sig(Type.BIGINT, x);
            case "list_contains": arity(fn, a, 2, 2); if (x.kind() != Kind.LIST) throw none(fn, a); return listElem(x, y);
            case "list_concat": { arity(fn, a, 1, 1 << 20); Type t = common(a); if (t.kind() != Kind.LIST) throw none(fn, a); return same(t, n, t); }
            case "list_slice": arity(fn, a, 3, 3); if (x.kind() != Kind.LIST && x.kind() != Kind.VARCHAR) throw none(fn, a); return sig(x, x, Type.BIGINT, Type.BIGINT);
            case "element_at": arity(fn, a, 2, 2);
                if (x.kind() == Kind.LIST) return sig(x.elem(), x, Type.BIGINT);
                if (x.kind() == Kind.MAP) return sig(x.fields().get(1).type(), x, x.fields().get(0).type());
                throw none(fn, a);
            case "list_distinct", "list_sort": arity(fn, a, 1, 1); if (x.kind() != Kind.LIST) throw none(fn, a); return sig(x, x);
            case "range": arity(fn, a, 1, 3); return same(Type.list(Type.BIGINT), n, Type.BIGINT);
            case "row", "struct_pack": {
                var f = new ArrayList<Type.Field>();
                for (int i = 0; i < n; i++) f.add(new Type.Field("f" + (i + 1), a.get(i)));
                return new Sig(Type.struct(f), a);
            }
            case "struct_extract": throw new SqlException("struct_extract needs a constant field name");
            case "map_from_lists": arity(fn, a, 2, 2);
                if (x.kind() != Kind.LIST || y.kind() != Kind.LIST) throw none(fn, a);
                return sig(Type.map(x.elem(), y.elem()), x, y);
            case "map_keys", "map_values": arity(fn, a, 1, 1);
                if (x.kind() != Kind.MAP) throw none(fn, a);
                return sig(Type.list(x.fields().get(fn.equals("map_keys") ? 0 : 1).type()), x);
            case "date_trunc": arity(fn, a, 2, 2); return sig(y.kind() == Kind.TIMESTAMPTZ ? y : Type.TIMESTAMP, Type.VARCHAR, y.kind() == Kind.TIMESTAMPTZ ? y : Type.TIMESTAMP);
            case "date_part": arity(fn, a, 2, 2); return sig(Type.BIGINT, Type.VARCHAR, y.isTime() || y.kind() == Kind.INTERVAL ? y : Type.TIMESTAMP);
            case "make_date": arity(fn, a, 3, 3); return same(Type.DATE, 3, Type.BIGINT);
            case "at_time_zone": arity(fn, a, 2, 2);
                return x.kind() == Kind.TIMESTAMPTZ ? sig(Type.TIMESTAMP, Type.TIMESTAMPTZ, Type.VARCHAR) : sig(Type.TIMESTAMPTZ, Type.TIMESTAMP, Type.VARCHAR);
            default: throw new SqlException("unknown function " + fn);
        }
    }
    private static Sig listElem(Type x, Type y) {
        Type t = Type.common(x.elem(), y);
        return sig(Type.BOOLEAN, Type.list(t), t);
    }

    private static Sig arithmetic(String fn, Type x, Type y, List<Type> a) {
        Kind i = x.kind(), j = y.kind();
        if (i == Kind.NULL && j == Kind.NULL) return same(Type.BIGINT, 2, Type.BIGINT);
        boolean plus = fn.equals("+"), minus = fn.equals("-");
        if (plus || minus) {
            if (x.isTime() && j == Kind.INTERVAL) return sig(i == Kind.DATE ? Type.TIMESTAMP : x, i == Kind.DATE ? Type.TIMESTAMP : x, y);
            if (plus && i == Kind.INTERVAL && y.isTime()) return sig(j == Kind.DATE ? Type.TIMESTAMP : y, x, j == Kind.DATE ? Type.TIMESTAMP : y);
            if (i == Kind.DATE && (y.isInt() || j == Kind.NULL)) return sig(Type.DATE, x, Type.BIGINT);
            if (plus && x.isInt() && j == Kind.DATE) return sig(Type.DATE, Type.BIGINT, y);
            if (minus && i == Kind.DATE && j == Kind.DATE) return sig(Type.BIGINT, x, y);
            if (minus && x.isTime() && y.isTime()) { Type t = Type.common(x, y); return sig(Type.INTERVAL, t, t); }
            if (i == Kind.INTERVAL && j == Kind.INTERVAL) return sig(x, x, y);
        }
        if (fn.equals("*")) {
            if (i == Kind.INTERVAL && y.isInt()) return sig(x, x, Type.BIGINT);
            if (x.isInt() && j == Kind.INTERVAL) return sig(y, Type.BIGINT, y);
        }
        if (i == Kind.BOOLEAN) { x = Type.INTEGER; i = Kind.INTEGER; }
        if (j == Kind.BOOLEAN) { y = Type.INTEGER; j = Kind.INTEGER; }
        if (i == Kind.NULL) { x = y; i = j; }
        if (j == Kind.NULL) { y = x; j = i; }
        if (!x.isNumeric() || !y.isNumeric()) throw none(fn, a);
        if (i == Kind.DOUBLE || j == Kind.DOUBLE) return same(Type.DOUBLE, 2, Type.DOUBLE);
        if (x.isInt() && y.isInt()) return same(Type.BIGINT, 2, Type.BIGINT);
        Type p = x.asDecimal(), q = y.asDecimal(), r;
        int pi = p.p() - p.s(), qi = q.p() - q.s();
        switch (fn) {
            case "+", "-" -> { int s = Math.max(p.s(), q.s()); r = Type.decimal(Math.min(38, Math.max(pi, qi) + s + 1), s); }
            case "*" -> {
                int s = p.s() + q.s();
                if (s > 38) throw new SqlException("decimal product would need scale " + s);
                r = Type.decimal(Math.min(38, p.p() + q.p()), s);
            }
            case "/" -> {
                int s = Math.max(6, p.s() + q.p() + 1), prec = pi + q.s() + s;
                if (prec > 38) { s = Math.max(6, s - (prec - 38)); prec = 38; }
                r = Type.decimal(prec, Math.min(s, prec));
            }
            default -> { int s = Math.max(p.s(), q.s()); r = Type.decimal(Math.min(38, Math.max(1, Math.min(pi, qi) + s)), s); }
        }
        return sig(r, p, q);
    }

    public static Sig aggregate(String fn, List<Type> a) {
        int n = a.size();
        Type x = n > 0 ? a.get(0) : Type.NULL;
        switch (fn) {
            case "count", "count_star": arity(fn, a, 0, 1); return new Sig(Type.BIGINT, a);
            case "sum": arity(fn, a, 1, 1);
                if (x.kind() == Kind.DOUBLE) return sig(Type.DOUBLE, x);
                if (x.isDecimal()) return sig(Type.decimal(38, x.s()), x);
                if (x.kind() == Kind.INTERVAL) return sig(x, x);
                return sig(Type.BIGINT, Type.BIGINT);
            case "total", "avg", "stddev", "stddev_samp", "stddev_pop", "variance", "var_samp", "var_pop", "median": arity(fn, a, 1, 1); return sig(Type.DOUBLE, Type.DOUBLE);
            case "corr", "covar_samp", "covar_pop": arity(fn, a, 2, 2); return same(Type.DOUBLE, 2, Type.DOUBLE);
            case "approx_quantile", "quantile_cont": arity(fn, a, 2, 2); return same(Type.DOUBLE, 2, Type.DOUBLE);
            case "quantile_disc": arity(fn, a, 2, 2); return sig(x, x, Type.DOUBLE);
            case "min", "max", "any_value", "first", "last", "mode": arity(fn, a, 1, 1); return sig(x, x);
            case "arg_min", "arg_max": arity(fn, a, 2, 2); return new Sig(x, a);
            case "bool_and", "bool_or": arity(fn, a, 1, 1); return sig(Type.BOOLEAN, Type.BOOLEAN);
            case "bit_and", "bit_or", "bit_xor": arity(fn, a, 1, 1); return sig(Type.BIGINT, Type.BIGINT);
            case "string_agg", "group_concat": arity(fn, a, 1, 2); return same(Type.VARCHAR, n, Type.VARCHAR);
            case "list", "array_agg": arity(fn, a, 1, 1); return sig(Type.list(x), x);
            case "approx_count_distinct": arity(fn, a, 1, 1); return new Sig(Type.BIGINT, a);
            case "histogram": arity(fn, a, 1, 1); return sig(Type.map(x, Type.BIGINT), x);
            default: throw new SqlException("unknown aggregate " + fn);
        }
    }

    public static Sig window(String fn, List<Type> a) {
        int n = a.size();
        Type x = n > 0 ? a.get(0) : Type.NULL;
        switch (fn) {
            case "row_number", "rank", "dense_rank": arity(fn, a, 0, 0); return new Sig(Type.BIGINT, List.of());
            case "percent_rank", "cume_dist": arity(fn, a, 0, 0); return new Sig(Type.DOUBLE, List.of());
            case "ntile": arity(fn, a, 1, 1); return sig(Type.BIGINT, Type.BIGINT);
            case "lag", "lead": {
                arity(fn, a, 1, 3);
                if (n == 1) return sig(x, x);
                if (n == 2) return sig(x, x, Type.BIGINT);
                Type t = Type.common(x, a.get(2));
                return sig(t, t, Type.BIGINT, t);
            }
            case "first_value", "last_value": arity(fn, a, 1, 1); return sig(x, x);
            case "nth_value": arity(fn, a, 2, 2); return sig(x, x, Type.BIGINT);
            default: throw new SqlException("unknown window function " + fn);
        }
    }
}
