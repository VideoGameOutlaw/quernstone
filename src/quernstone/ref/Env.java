package quernstone.ref;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import quernstone.plan.Expr;
import quernstone.type.SqlException;

/** The columns visible to an expression: the current row, then the rows of the queries around it. */
record Env(Env outer, Map<Integer, Integer> slots, Object[] row) {
    Object get(Expr.Col c) {
        for (Env e = this; e != null; e = e.outer) {
            Integer i = e.slots == null ? null : e.slots.get(c.id());
            if (i != null) return e.row[i];
        }
        throw new SqlException("column " + c + " is not in scope");
    }
    Env with(Object[] r) { return new Env(outer, slots, r); }
    static Map<Integer, Integer> slots(List<Expr.Col> cols) {
        var m = new HashMap<Integer, Integer>();
        for (int i = 0; i < cols.size(); i++) m.put(cols.get(i).id(), i);
        return m;
    }
    static Env of(Env outer, List<Expr.Col> cols) { return new Env(outer, slots(cols), null); }
}
