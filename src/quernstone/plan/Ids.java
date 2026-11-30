package quernstone.plan;

import java.util.concurrent.atomic.AtomicInteger;
import quernstone.type.Type;

/** Hands out plan-wide unique column and subplan ids. */
public final class Ids {
    private static final AtomicInteger NEXT = new AtomicInteger();
    private Ids() { }
    public static int next() { return NEXT.incrementAndGet(); }
    public static Expr.Col col(String name, Type t) { return new Expr.Col(next(), name, t); }
    public static Expr.Col copy(Expr.Col c) { return col(c.name(), c.type()); }
}
