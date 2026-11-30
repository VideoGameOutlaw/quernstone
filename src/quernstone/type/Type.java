package quernstone.type;

import java.util.ArrayList;
import java.util.List;

/** A SQL type. DECIMAL uses p and s, nested kinds use fields (LIST: element; MAP: key, value). */
public record Type(Kind kind, int p, int s, List<Field> fields) {
    public enum Kind { NULL, BOOLEAN, INTEGER, BIGINT, DOUBLE, DECIMAL, VARCHAR, DATE, TIMESTAMP, TIMESTAMPTZ, INTERVAL, LIST, STRUCT, MAP }
    /** How values are laid out in a vector. */
    public enum Phys { LONG, DOUBLE, OBJECT }
    public record Field(String name, Type type) { }

    public static final Type NULL = of(Kind.NULL), BOOLEAN = of(Kind.BOOLEAN), INTEGER = of(Kind.INTEGER), BIGINT = of(Kind.BIGINT),
        DOUBLE = of(Kind.DOUBLE), VARCHAR = of(Kind.VARCHAR), DATE = of(Kind.DATE), TIMESTAMP = of(Kind.TIMESTAMP),
        TIMESTAMPTZ = of(Kind.TIMESTAMPTZ), INTERVAL = of(Kind.INTERVAL);

    private static Type of(Kind k) { return new Type(k, 0, 0, List.of()); }
    public static Type decimal(int p, int s) {
        if (p < 1 || p > 38 || s < 0 || s > p) throw new SqlException("invalid DECIMAL(" + p + "," + s + ")");
        return new Type(Kind.DECIMAL, p, s, List.of());
    }
    public static Type list(Type e) { return new Type(Kind.LIST, 0, 0, List.of(new Field("item", e))); }
    public static Type map(Type k, Type v) { return new Type(Kind.MAP, 0, 0, List.of(new Field("key", k), new Field("value", v))); }
    public static Type struct(List<Field> f) { return new Type(Kind.STRUCT, 0, 0, List.copyOf(f)); }

    public Phys phys() {
        return switch (kind) {
            case BOOLEAN, INTEGER, BIGINT, DATE, TIMESTAMP, TIMESTAMPTZ -> Phys.LONG;
            case DECIMAL -> p <= 18 ? Phys.LONG : Phys.OBJECT;
            case DOUBLE -> Phys.DOUBLE;
            default -> Phys.OBJECT;
        };
    }
    public Type elem() { return fields.get(0).type(); }
    public boolean isInt() { return kind == Kind.INTEGER || kind == Kind.BIGINT; }
    public boolean isDecimal() { return kind == Kind.DECIMAL; }
    public boolean isNumeric() { return isInt() || isDecimal() || kind == Kind.DOUBLE; }
    public boolean isTime() { return kind == Kind.DATE || kind == Kind.TIMESTAMP || kind == Kind.TIMESTAMPTZ; }
    public boolean isNested() { return kind == Kind.LIST || kind == Kind.STRUCT || kind == Kind.MAP; }

    @Override public String toString() {
        return switch (kind) {
            case DECIMAL -> "DECIMAL(" + p + "," + s + ")";
            case LIST -> elem() + "[]";
            case MAP -> "MAP(" + fields.get(0).type() + "," + fields.get(1).type() + ")";
            case STRUCT -> {
                var parts = new ArrayList<String>();
                for (Field f : fields) parts.add(f.name() + " " + f.type());
                yield "STRUCT(" + String.join(", ", parts) + ")";
            }
            default -> kind.name();
        };
    }

    /** Smallest type both inputs convert to without surprise; throws when there is none. */
    public static Type common(Type a, Type b) {
        if (a.equals(b)) return a;
        if (a.kind == Kind.NULL) return b;
        if (b.kind == Kind.NULL) return a;
        if (a.isNumeric() && b.isNumeric()) {
            if (a.kind == Kind.DOUBLE || b.kind == Kind.DOUBLE) return DOUBLE;
            if (a.isInt() && b.isInt()) return BIGINT;
            Type x = a.asDecimal(), y = b.asDecimal();
            int s = Math.max(x.s, y.s), i = Math.max(x.p - x.s, y.p - y.s);
            return decimal(Math.min(38, i + s), Math.min(s, 38));
        }
        if (a.isTime() && b.isTime()) return a.kind == Kind.TIMESTAMPTZ || b.kind == Kind.TIMESTAMPTZ ? TIMESTAMPTZ : TIMESTAMP;
        if (a.kind == Kind.VARCHAR && (b.isTime() || b.kind == Kind.INTERVAL)) return b;
        if (b.kind == Kind.VARCHAR && (a.isTime() || a.kind == Kind.INTERVAL)) return a;
        if (a.kind == Kind.LIST && b.kind == Kind.LIST) return list(common(a.elem(), b.elem()));
        if (a.kind == Kind.MAP && b.kind == Kind.MAP) return map(common(a.elem(), b.elem()), common(a.fields.get(1).type(), b.fields.get(1).type()));
        if (a.kind == Kind.STRUCT && b.kind == Kind.STRUCT && a.fields.size() == b.fields.size()) {
            var f = new ArrayList<Field>();
            for (int i = 0; i < a.fields.size(); i++) f.add(new Field(a.fields.get(i).name(), common(a.fields.get(i).type(), b.fields.get(i).type())));
            return struct(f);
        }
        throw new SqlException("no common type for " + a + " and " + b);
    }
    /** The exact decimal type that holds every value of this numeric type. */
    public Type asDecimal() {
        return switch (kind) {
            case DECIMAL -> this;
            case INTEGER -> decimal(10, 0);
            case BIGINT -> decimal(19, 0);
            default -> throw new SqlException(this + " has no exact decimal form");
        };
    }
}
