package quernstone.exec.op;

import java.util.ArrayList;
import java.util.List;
import quernstone.plan.Expr;
import quernstone.plan.Expr.Call;
import quernstone.plan.Expr.Col;

/** A join condition split into hashable equalities and the rest. strict[i] is true for "=", where NULL never matches. */
final class JoinSpec {
    final List<Expr> leftKeys = new ArrayList<>(), rightKeys = new ArrayList<>(), residual = new ArrayList<>();
    final boolean[] strict;

    /** nullSafeOnly keeps "=" conjuncts in the residual, as MARK joins need. */
    JoinSpec(Expr on, List<Col> left, List<Col> right, boolean nullSafeOnly) {
        var st = new ArrayList<Boolean>();
        for (Expr e : Expr.conjuncts(on)) {
            if (e instanceof Call c && (c.fn().equals("=") && !nullSafeOnly || c.fn().equals("is_not_distinct"))) {
                Expr a = c.args().get(0), b = c.args().get(1);
                var ca = a.cols();
                var cb = b.cols();
                if (!ca.isEmpty() && !cb.isEmpty() && a.type().equals(b.type())) {
                    boolean straight = left.containsAll(ca) && right.containsAll(cb);
                    if (straight || right.containsAll(ca) && left.containsAll(cb)) {
                        leftKeys.add(straight ? a : b);
                        rightKeys.add(straight ? b : a);
                        st.add(c.fn().equals("="));
                        continue;
                    }
                }
            }
            residual.add(e);
        }
        strict = new boolean[st.size()];
        for (int i = 0; i < strict.length; i++) strict[i] = st.get(i);
    }
}
