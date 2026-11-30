package quernstone.exec.gen;

import static quernstone.exec.gen.ClassFile.*;

import java.lang.invoke.MethodHandles;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import quernstone.exec.expr.Kernels;
import quernstone.exec.expr.LikePattern;
import quernstone.plan.Expr;
import quernstone.type.Type;
import quernstone.type.Type.Kind;
import quernstone.type.Type.Phys;

/**
 * Compiles one filter and a list of projections into a single row loop. Each value lives in a local variable with a separate
 * int local for its NULL flag. Functions without a direct translation call their boxed definition in place, so evaluation
 * order and short-circuiting are exactly those of the interpreter.
 */
public final class Compiler {
    /** HotSpot does not JIT methods longer than 8000 bytes. */
    private static final int MAX_CODE = 7_900;
    private static final String RT = "quernstone/exec/gen/Runtime", BOXED = RT + "$Boxed";
    private static final int L = 1, D = 2, O = 3, N = 4, SEL = 5, COUNT = 6, OL = 7, OD = 8, OO = 9, ON = 10, K = 11, I = 12, P = 13, OUT = 14;
    private static final Map<String, Kernel> CACHE = Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Kernel> e) { return size() > 256; }
    });

    /** nullSlot is -1 when the value is never NULL. */
    private record Val(Phys phys, int slot, int nullSlot) { }
    /** usedInputs lists the input columns read; constants belong to one thread because they include argument buffers. */
    public record Compiled(Kernel kernel, Object[] constants, boolean[] nullable, boolean[] used) { }

    private final List<Expr.Col> input;
    private final ClassFile out = new ClassFile();
    private final List<Object> constants = new ArrayList<>();
    private final boolean[] used;
    private final int[] dataSlot, nullSlot;
    private int next = 15, translated, boxed;

    private Compiler(List<Expr.Col> input) {
        this.input = input;
        used = new boolean[input.size()];
        dataSlot = new int[input.size()];
        nullSlot = new int[input.size()];
    }
    /** Returns null when generated code would not pay off or would be too large. */
    public static Compiled compile(Expr filter, List<Expr> projections, List<Expr.Col> input) {
        try {
            return new Compiler(input).build(filter, projections);
        } catch (TooLarge e) {
            return null;
        }
    }
    private static final class TooLarge extends RuntimeException {
        TooLarge() { super(null, null, false, false); }
    }

    private int slot(Phys p) {
        int s = next;
        next += p == Phys.OBJECT ? 1 : 2;
        return s;
    }
    private int islot() { return next++; }

    private void markInputs(Expr e) {
        if (e instanceof Expr.Col c) used[inputIndex(c)] = true;
        for (Expr x : e.children()) markInputs(x);
    }
    private int inputIndex(Expr.Col c) {
        for (int i = 0; i < input.size(); i++) if (input.get(i).id() == c.id()) return i;
        throw new IllegalStateException("column " + c + " is not in the input");
    }
    private Compiled build(Expr filter, List<Expr> projections) {
        if (filter != null) markInputs(filter);
        projections.forEach(this::markInputs);
        for (int i = 0; i < used.length; i++) {
            if (!used[i]) continue;
            Phys p = input.get(i).type().phys();
            dataSlot[i] = islot();
            nullSlot[i] = islot();
            out.var(ALOAD, p == Phys.LONG ? L : p == Phys.DOUBLE ? D : O);
            out.iconst(i);
            out.op(AALOAD);
            out.var(ASTORE, dataSlot[i]);
            out.var(ALOAD, N);
            out.iconst(i);
            out.op(AALOAD);
            out.var(ASTORE, nullSlot[i]);
        }
        int[] dst = new int[projections.size()], dstNull = new int[dst.length];
        for (int k = 0; k < dst.length; k++) {
            Phys p = projections.get(k).type().phys();
            dst[k] = islot();
            dstNull[k] = islot();
            out.var(ALOAD, p == Phys.LONG ? OL : p == Phys.DOUBLE ? OD : OO);
            out.iconst(k);
            out.op(AALOAD);
            out.var(ASTORE, dst[k]);
            out.var(ALOAD, ON);
            out.iconst(k);
            out.op(AALOAD);
            out.var(ASTORE, dstNull[k]);
        }
        Label head = new Label(), end = new Label(), step = new Label(), direct = new Label(), body = new Label();
        out.iconst(0);
        out.var(ISTORE, I);
        out.iconst(0);
        out.var(ISTORE, OUT);
        out.place(head);
        out.var(ILOAD, I);
        out.var(ILOAD, COUNT);
        out.jump(IF_ICMPGE, end);
        out.var(ALOAD, SEL);
        out.jump(IFNULL, direct);
        out.var(ALOAD, SEL);
        out.var(ILOAD, I);
        out.op(IALOAD);
        out.var(ISTORE, P);
        out.jump(GOTO, body);
        out.place(direct);
        out.var(ILOAD, I);
        out.var(ISTORE, P);
        out.place(body);
        if (filter != null) {
            Val f = gen(filter);
            skipUnlessTrue(f, step);
        }
        boolean[] nullable = new boolean[dst.length];
        for (int k = 0; k < dst.length; k++) {
            Val v = gen(projections.get(k));
            out.var(ALOAD, dst[k]);
            out.var(ILOAD, OUT);
            load(v);
            out.op(v.phys == Phys.LONG ? LASTORE : v.phys == Phys.DOUBLE ? DASTORE : AASTORE);
            nullable[k] = v.nullSlot >= 0;
            if (nullable[k]) {
                out.var(ALOAD, dstNull[k]);
                out.var(ILOAD, OUT);
                out.var(ILOAD, v.nullSlot);
                out.op(BASTORE);
            }
        }
        out.inc(OUT);
        out.place(step);
        out.inc(I);
        out.jump(GOTO, head);
        out.place(end);
        out.var(ILOAD, OUT);
        out.op(IRETURN);
        if (out.length() > MAX_CODE || translated == 0 || boxed > translated) return null;
        String desc = "([[J[[D[[Ljava/lang/Object;[[Z[II[[J[[D[[Ljava/lang/Object;[[Z[Ljava/lang/Object;)I";
        byte[] bytes = out.finish("quernstone/exec/gen/Pipeline", "quernstone/exec/gen/Kernel", "run", desc, 16, next);
        Kernel kernel = CACHE.computeIfAbsent(new String(bytes, StandardCharsets.ISO_8859_1), k -> define(bytes));
        return new Compiled(kernel, constants.toArray(), nullable, used);
    }
    private static Kernel define(byte[] bytes) {
        try {
            MethodHandles.Lookup l = MethodHandles.lookup().defineHiddenClass(bytes, true);
            return (Kernel) l.lookupClass().getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("generated code was rejected", e);
        }
    }

    private void load(Val v) { out.var(v.phys == Phys.LONG ? LLOAD : v.phys == Phys.DOUBLE ? DLOAD : ALOAD, v.slot); }
    private void store(Phys p, int slot) { out.var(p == Phys.LONG ? LSTORE : p == Phys.DOUBLE ? DSTORE : ASTORE, slot); }
    private void zero(Phys p, int slot) {
        out.op(p == Phys.LONG ? LCONST_0 : p == Phys.DOUBLE ? DCONST_0 : ACONST_NULL);
        store(p, slot);
    }
    private void setInt(int slot, int v) { out.iconst(v); out.var(ISTORE, slot); }
    /** Jumps to target when v is NULL or FALSE. */
    private void skipUnlessTrue(Val v, Label target) {
        if (v.nullSlot >= 0) { out.var(ILOAD, v.nullSlot); out.jump(IFNE, target); }
        out.var(LLOAD, v.slot);
        out.op(LCONST_0, LCMP);
        out.jump(IFEQ, target);
    }
    private void guard(Val v, Label target) {
        if (v.nullSlot >= 0) { out.var(ILOAD, v.nullSlot); out.jump(IFNE, target); }
    }
    private int constantSlot(Object k) {
        constants.add(k);
        return constants.size() - 1;
    }
    private void loadConstant(Object k) {
        out.var(ALOAD, K);
        out.iconst(constantSlot(k));
        out.op(AALOAD);
    }

    private Val gen(Expr e) {
        if (out.length() > MAX_CODE) throw new TooLarge();
        return switch (e) {
            case Expr.Col c -> column(c);
            case Expr.Const c -> constant(c);
            case Expr.Cast c -> cast(c);
            case Expr.Case c -> caseOf(c);
            case Expr.Call c -> call(c);
            case Expr.Subquery s -> throw new IllegalStateException("subquery left in an executable plan");
        };
    }
    private Val column(Expr.Col c) {
        int i = inputIndex(c);
        Phys p = c.type().phys();
        Val v = new Val(p, slot(p), islot());
        out.var(ALOAD, dataSlot[i]);
        out.var(ILOAD, P);
        out.op(p == Phys.LONG ? LALOAD : p == Phys.DOUBLE ? DALOAD : AALOAD);
        store(p, v.slot);
        out.var(ALOAD, nullSlot[i]);
        out.var(ILOAD, P);
        out.op(BALOAD);
        out.var(ISTORE, v.nullSlot);
        return v;
    }
    private Val constant(Expr.Const c) {
        Phys p = c.type().phys();
        if (c.value() == null) {
            Val v = new Val(p, slot(p), islot());
            zero(p, v.slot);
            setInt(v.nullSlot, 1);
            return v;
        }
        Val v = new Val(p, slot(p), -1);
        switch (p) {
            case LONG -> out.lconst(switch (c.value()) {
                case Boolean b -> b ? 1L : 0L;
                case Long x -> x;
                case java.math.BigDecimal d -> d.setScale(c.type().s(), java.math.RoundingMode.HALF_UP).unscaledValue().longValueExact();
                default -> throw new IllegalStateException();
            });
            case DOUBLE -> out.dconst((Double) c.value());
            case OBJECT -> loadConstant(c.value() instanceof java.math.BigDecimal d ? d.setScale(c.type().s(), java.math.RoundingMode.HALF_UP).unscaledValue() : c.value());
        }
        store(p, v.slot);
        return v;
    }
    /** Allocates a result whose NULL flag is the OR of the operands' flags, sets it to zero, and jumps to end when it is NULL. */
    private Val strict(Phys p, Label end, boolean mayNull, Val... in) {
        int flags = 0;
        for (Val v : in) if (v.nullSlot >= 0) flags++;
        Val r = new Val(p, slot(p), flags > 0 || mayNull ? islot() : -1);
        zero(p, r.slot);
        if (r.nullSlot >= 0) {
            if (flags == 0) out.iconst(0);
            else {
                boolean first = true;
                for (Val v : in) {
                    if (v.nullSlot < 0) continue;
                    out.var(ILOAD, v.nullSlot);
                    if (!first) out.op(IOR);
                    first = false;
                }
            }
            out.var(ISTORE, r.nullSlot);
            if (flags > 0) { out.var(ILOAD, r.nullSlot); out.jump(IFNE, end); }
        }
        return r;
    }
    private Val caseOf(Expr.Case c) {
        translated++;
        Phys p = c.type().phys();
        Val r = new Val(p, slot(p), islot());
        zero(p, r.slot);
        setInt(r.nullSlot, 0);
        Label end = new Label();
        for (int i = 0; i < c.whens().size(); i++) {
            Label no = new Label();
            skipUnlessTrue(gen(c.whens().get(i)), no);
            assign(r, gen(c.thens().get(i)));
            out.jump(GOTO, end);
            out.place(no);
        }
        assign(r, gen(c.orElse()));
        out.place(end);
        return r;
    }
    private void assign(Val r, Val v) {
        load(v);
        store(r.phys, r.slot);
        if (v.nullSlot >= 0) { out.var(ILOAD, v.nullSlot); out.var(ISTORE, r.nullSlot); } else setInt(r.nullSlot, 0);
    }
    private Val cast(Expr.Cast c) {
        Type f = c.arg().type(), t = c.type();
        if (f.equals(t)) return gen(c.arg());
        boolean intFrom = f.isInt() || f.kind() == Kind.BOOLEAN, smallDec = f.isDecimal() && f.p() <= 18;
        if (intFrom && t.kind() == Kind.BIGINT || f.kind() == Kind.BOOLEAN && t.kind() == Kind.INTEGER) return gen(c.arg());
        boolean toDouble = t.kind() == Kind.DOUBLE && (intFrom || smallDec), toInt = f.kind() == Kind.BIGINT && t.kind() == Kind.INTEGER,
            fromDouble = f.kind() == Kind.DOUBLE && t.kind() == Kind.BIGINT, scale = (intFrom || smallDec) && t.isDecimal() && t.p() <= 18 && t.s() >= f.s();
        if (c.lenient() && (toInt || fromDouble || scale) || !(toDouble || toInt || fromDouble || scale)) return boxed(null, List.of(c.arg()), t, c.lenient());
        translated++;
        Val a = gen(c.arg());
        Label end = new Label();
        Val r = strict(t.phys(), end, false, a);
        load(a);
        if (toDouble && intFrom) out.op(L2D);
        else if (toDouble) { out.lconst(f.s()); out.invokeStatic(RT, "decimalToDouble", "(JJ)D"); }
        else if (toInt) out.invokeStatic(RT, "toInteger", "(J)J");
        else if (fromDouble) out.invokeStatic(RT, "doubleToLong", "(D)J");
        else {
            long k = Kernels.POW10[t.s() - f.s()];
            out.lconst(k);
            out.lconst(Kernels.POW10[t.p()] / k);
            out.invokeStatic(RT, "rescale", "(JJJ)J");
        }
        store(r.phys, r.slot);
        out.place(end);
        return r;
    }
    private Val call(Expr.Call c) {
        List<Expr> a = c.args();
        Type t0 = a.isEmpty() ? Type.NULL : a.get(0).type();
        boolean plain = t0.phys() != Phys.OBJECT || t0.kind() == Kind.VARCHAR;
        switch (c.fn()) {
            case "and", "or": return logic(c);
            case "coalesce", "ifnull": return coalesce(c);
            case "not": {
                translated++;
                Val v = gen(a.get(0));
                Val r = new Val(Phys.LONG, slot(Phys.LONG), v.nullSlot);
                out.op(LCONST_1);
                load(v);
                out.op(LSUB);
                store(Phys.LONG, r.slot);
                return r;
            }
            case "is_null", "is_not_null": {
                translated++;
                Val v = gen(a.get(0));
                Val r = new Val(Phys.LONG, slot(Phys.LONG), -1);
                Label end = new Label();
                boolean isNull = c.fn().equals("is_null");
                if (v.nullSlot < 0) { out.lconst(isNull ? 0 : 1); store(Phys.LONG, r.slot); return r; }
                out.lconst(isNull ? 1 : 0);
                store(Phys.LONG, r.slot);
                out.var(ILOAD, v.nullSlot);
                out.jump(IFNE, end);
                out.lconst(isNull ? 0 : 1);
                store(Phys.LONG, r.slot);
                out.place(end);
                return r;
            }
            case "is_true", "is_false": {
                translated++;
                Val v = gen(a.get(0));
                Val r = new Val(Phys.LONG, slot(Phys.LONG), -1);
                Label end = new Label();
                zero(Phys.LONG, r.slot);
                guard(v, end);
                load(v);
                if (c.fn().equals("is_false")) { out.op(LNEG, LCONST_1, LADD); }
                store(Phys.LONG, r.slot);
                out.place(end);
                return r;
            }
            case "=", "<>", "<", "<=", ">", ">=": return plain ? compare(c) : boxed(c.fn(), a, c.type(), false);
            case "is_not_distinct", "is_distinct": return plain ? distinct(c) : boxed(c.fn(), a, c.type(), false);
            case "+", "-", "*", "/", "%": return arithmetic(c);
            case "neg": {
                if (!(t0.isInt() || t0.kind() == Kind.DOUBLE)) return boxed(c.fn(), a, c.type(), false);
                translated++;
                Val v = gen(a.get(0));
                Label end = new Label();
                Val r = strict(v.phys, end, false, v);
                load(v);
                if (v.phys == Phys.LONG) out.invokeStatic("java/lang/Math", "negateExact", "(J)J"); else out.op(DNEG);
                store(v.phys, r.slot);
                out.place(end);
                return r;
            }
            case "in": return plain && a.size() > 1 && a.size() <= 40 && a.subList(1, a.size()).stream().allMatch(x -> x instanceof Expr.Const) ? in(c) : boxed(c.fn(), a, c.type(), false);
            case "like": {
                if (a.size() != 2 || !(a.get(1) instanceof Expr.Const k) || k.value() == null) return boxed(c.fn(), a, c.type(), false);
                translated++;
                Val v = gen(a.get(0));
                Label end = new Label();
                Val r = strict(Phys.LONG, end, false, v);
                load(v);
                loadConstant(new LikePattern((String) k.value()));
                out.invokeStatic(RT, "like", "(Ljava/lang/Object;Ljava/lang/Object;)I");
                out.op(I2L);
                store(Phys.LONG, r.slot);
                out.place(end);
                return r;
            }
            default: return boxed(c.fn(), a, c.type(), false);
        }
    }
    private Val logic(Expr.Call c) {
        translated++;
        boolean or = c.fn().equals("or");
        Val r = new Val(Phys.LONG, slot(Phys.LONG), islot());
        out.lconst(or ? 0 : 1);
        store(Phys.LONG, r.slot);
        setInt(r.nullSlot, 0);
        Label end = new Label(), stop = new Label();
        for (Expr x : c.args()) {
            Val v = gen(x);
            Label known = new Label(), nextArg = new Label();
            if (v.nullSlot >= 0) {
                out.var(ILOAD, v.nullSlot);
                out.jump(IFEQ, known);
                setInt(r.nullSlot, 1);
                out.jump(GOTO, nextArg);
                out.place(known);
            }
            load(v);
            out.op(LCONST_0, LCMP);
            out.jump(or ? IFNE : IFEQ, stop);
            out.place(nextArg);
        }
        out.jump(GOTO, end);
        out.place(stop);
        out.lconst(or ? 1 : 0);
        store(Phys.LONG, r.slot);
        setInt(r.nullSlot, 0);
        out.place(end);
        return r;
    }
    private Val coalesce(Expr.Call c) {
        translated++;
        Phys p = c.type().phys();
        Val r = new Val(p, slot(p), islot());
        zero(p, r.slot);
        setInt(r.nullSlot, 1);
        Label end = new Label();
        for (Expr x : c.args()) {
            Label no = new Label();
            Val v = gen(x);
            guard(v, no);
            assign(r, v);
            out.jump(GOTO, end);
            out.place(no);
        }
        out.place(end);
        return r;
    }
    /** Leaves an int on the stack that compares with 0 as a compares with b. */
    private void compareInts(Val a, Val b, boolean equalityOnly) {
        load(a);
        load(b);
        if (a.phys == Phys.LONG) out.op(LCMP);
        else if (a.phys == Phys.DOUBLE) out.invokeStatic(RT, "compare", "(DD)I");
        else out.invokeStatic(RT, equalityOnly ? "differ" : "compare", "(Ljava/lang/Object;Ljava/lang/Object;)I");
    }
    private Val compare(Expr.Call c) {
        translated++;
        Val a = gen(c.args().get(0)), b = gen(c.args().get(1));
        Label end = new Label();
        Val r = strict(Phys.LONG, end, false, a, b);
        compareInts(a, b, c.fn().equals("=") || c.fn().equals("<>"));
        out.jump(switch (c.fn()) { case "=" -> IFNE; case "<>" -> IFEQ; case "<" -> IFGE; case "<=" -> IFGT; case ">" -> IFLE; default -> IFLT; }, end);
        out.op(LCONST_1);
        store(Phys.LONG, r.slot);
        out.place(end);
        return r;
    }
    private Val distinct(Expr.Call c) {
        translated++;
        Val a = gen(c.args().get(0)), b = gen(c.args().get(1));
        Val r = new Val(Phys.LONG, slot(Phys.LONG), -1);
        long same = c.fn().equals("is_not_distinct") ? 1 : 0;
        Label end = new Label(), equal = new Label(), aNull = new Label();
        out.lconst(1 - same);
        store(Phys.LONG, r.slot);
        if (a.nullSlot >= 0) { out.var(ILOAD, a.nullSlot); out.jump(IFNE, aNull); }
        guard(b, end);
        compareInts(a, b, true);
        out.jump(IFEQ, equal);
        out.jump(GOTO, end);
        if (a.nullSlot >= 0) {
            out.place(aNull);
            if (b.nullSlot >= 0) { out.var(ILOAD, b.nullSlot); out.jump(IFNE, equal); }
            out.jump(GOTO, end);
        }
        out.place(equal);
        out.lconst(same);
        store(Phys.LONG, r.slot);
        out.place(end);
        return r;
    }
    private Val arithmetic(Expr.Call c) {
        Type x = c.args().get(0).type(), y = c.args().get(1).type(), t = c.type();
        char op = c.fn().charAt(0);
        boolean ints = x.isInt() && y.isInt() && t.isInt(), doubles = x.kind() == Kind.DOUBLE && y.kind() == Kind.DOUBLE,
            decimals = x.isDecimal() && y.isDecimal() && t.isDecimal() && x.p() <= 18 && y.p() <= 18 && t.p() <= 18 && op != '/' && op != '%';
        if (!ints && !doubles && !decimals) return boxed(c.fn(), c.args(), t, false);
        translated++;
        Val a = gen(c.args().get(0)), b = gen(c.args().get(1));
        Label end = new Label();
        boolean divides = op == '/' || op == '%';
        Val r = strict(t.phys(), end, divides, a, b);
        if (divides) {
            Label ok = new Label();
            load(b);
            out.op(ints ? LCONST_0 : DCONST_0, ints ? LCMP : DCMPL);
            out.jump(IFNE, ok);
            setInt(r.nullSlot, 1);
            out.jump(GOTO, end);
            out.place(ok);
        }
        load(a);
        if (decimals && op != '*' && t.s() > x.s()) { out.lconst(Kernels.POW10[t.s() - x.s()]); out.op(LMUL); }
        load(b);
        if (decimals && op != '*' && t.s() > y.s()) { out.lconst(Kernels.POW10[t.s() - y.s()]); out.op(LMUL); }
        if (ints) {
            switch (op) {
                case '+' -> out.invokeStatic("java/lang/Math", "addExact", "(JJ)J");
                case '-' -> out.invokeStatic("java/lang/Math", "subtractExact", "(JJ)J");
                case '*' -> out.invokeStatic("java/lang/Math", "multiplyExact", "(JJ)J");
                case '/' -> out.invokeStatic(RT, "divide", "(JJ)J");
                default -> out.invokeStatic(RT, "remainder", "(JJ)J");
            }
        } else if (doubles) out.op(switch (op) { case '+' -> DADD; case '-' -> DSUB; case '*' -> DMUL; case '/' -> DDIV; default -> DREM; });
        else out.op(switch (op) { case '+' -> LADD; case '-' -> LSUB; default -> LMUL; });
        store(r.phys, r.slot);
        out.place(end);
        return r;
    }
    private Val in(Expr.Call c) {
        translated++;
        Val a = gen(c.args().get(0));
        Label end = new Label(), hit = new Label();
        boolean hasNull = c.args().stream().skip(1).anyMatch(x -> ((Expr.Const) x).value() == null);
        Val r = strict(Phys.LONG, end, hasNull, a);
        for (Expr x : c.args().subList(1, c.args().size())) {
            if (((Expr.Const) x).value() == null) continue;
            compareInts(a, constant((Expr.Const) x), true);
            out.jump(IFEQ, hit);
        }
        if (hasNull) setInt(r.nullSlot, 1);
        out.jump(GOTO, end);
        out.place(hit);
        out.op(LCONST_1);
        store(Phys.LONG, r.slot);
        out.place(end);
        return r;
    }
    private Val boxed(String fn, List<Expr> args, Type t, boolean lenient) {
        boxed++;
        Val[] v = new Val[args.size()];
        Type[] types = new Type[v.length];
        for (int i = 0; i < v.length; i++) { v[i] = gen(args.get(i)); types[i] = args.get(i).type(); }
        int box = islot(), res = islot();
        Val r = new Val(t.phys(), slot(t.phys()), islot());
        loadConstant(new Runtime.Boxed(fn, types, t, lenient));
        out.checkcast(BOXED);
        out.var(ASTORE, box);
        for (int i = 0; i < v.length; i++) {
            out.var(ALOAD, box);
            out.iconst(i);
            if (v[i].nullSlot >= 0) out.var(ILOAD, v[i].nullSlot); else out.iconst(0);
            load(v[i]);
            out.invokeVirtual(BOXED, "put", v[i].phys == Phys.LONG ? "(IIJ)V" : v[i].phys == Phys.DOUBLE ? "(IID)V" : "(IILjava/lang/Object;)V");
        }
        Label end = new Label();
        out.var(ALOAD, box);
        out.invokeVirtual(BOXED, "call", "()Ljava/lang/Object;");
        out.var(ASTORE, res);
        zero(t.phys(), r.slot);
        setInt(r.nullSlot, 1);
        out.var(ALOAD, res);
        out.jump(IFNULL, end);
        setInt(r.nullSlot, 0);
        out.var(ALOAD, box);
        out.var(ALOAD, res);
        switch (t.phys()) {
            case LONG -> out.invokeVirtual(BOXED, "toLong", "(Ljava/lang/Object;)J");
            case DOUBLE -> out.invokeVirtual(BOXED, "toDouble", "(Ljava/lang/Object;)D");
            case OBJECT -> out.invokeVirtual(BOXED, "toObject", "(Ljava/lang/Object;)Ljava/lang/Object;");
        }
        store(t.phys(), r.slot);
        out.place(end);
        return r;
    }
}
