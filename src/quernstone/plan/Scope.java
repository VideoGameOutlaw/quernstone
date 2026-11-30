package quernstone.plan;

import java.util.ArrayList;
import java.util.List;
import quernstone.type.SqlException;
import quernstone.type.Type;

/** The columns visible at one query level; parent is the enclosing query, or the left side of a LATERAL join. */
final class Scope {
    /** hidden entries answer only to a qualified name (the copies of a USING column). */
    record Entry(String alias, String name, Expr.Col col, boolean hidden) { }
    /** rest holds trailing struct field names. */
    record Found(Expr.Col col, List<String> rest) { }

    final Scope parent;
    final List<Entry> entries = new ArrayList<>();

    Scope(Scope parent) { this.parent = parent; }
    static Scope of(Scope parent, String alias, List<String> names, List<Expr.Col> cols) {
        Scope s = new Scope(parent);
        for (int i = 0; i < cols.size(); i++) s.entries.add(new Entry(alias, names.get(i), cols.get(i), false));
        return s;
    }
    Scope withParent(Scope p) {
        Scope s = new Scope(p);
        s.entries.addAll(entries);
        return s;
    }
    static Scope concat(Scope parent, Scope a, Scope b) {
        Scope s = a.withParent(parent);
        s.entries.addAll(b.entries);
        return s;
    }
    Found local(List<String> parts) {
        if (parts.size() >= 2) {
            Expr.Col c = pick(parts.get(0), parts.get(1));
            if (c != null) return new Found(c, parts.subList(2, parts.size()));
        }
        Expr.Col c = pick(null, parts.get(0));
        if (c == null || parts.size() > 1 && c.type().kind() != Type.Kind.STRUCT) return null;
        return new Found(c, parts.subList(1, parts.size()));
    }
    private Expr.Col pick(String alias, String name) {
        Expr.Col hit = null;
        for (Entry e : entries) {
            if (!e.name.equals(name) || (alias == null ? e.hidden : !alias.equals(e.alias))) continue;
            if (hit != null && hit.id() != e.col.id()) throw new SqlException("column " + name + " is ambiguous");
            hit = e.col;
        }
        return hit;
    }
    Found find(List<String> parts) {
        for (Scope s = this; s != null; s = s.parent) {
            Found f = s.local(parts);
            if (f != null) return f;
        }
        return null;
    }
}
