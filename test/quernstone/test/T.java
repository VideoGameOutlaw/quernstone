package quernstone.test;

import java.util.ArrayList;
import java.util.List;

/** The whole test framework: named cases, assertions and a failure list. */
public final class T {
    public interface Body { void run() throws Exception; }
    static final List<String> failures = new ArrayList<>();
    static int passed;
    static String[] filters = {};

    static void test(String name, Body b) {
        if (filters.length > 0 && java.util.Arrays.stream(filters).noneMatch(name::contains)) return;
        long t = System.nanoTime();
        try {
            b.run();
            passed++;
            System.out.printf("ok   %-58s %6d ms%n", name, (System.nanoTime() - t) / 1_000_000);
        } catch (Throwable e) {
            failures.add(name);
            System.out.printf("FAIL %s%n", name);
            e.printStackTrace(System.out);
        }
    }
    static void eq(Object want, Object got) {
        if (!java.util.Objects.deepEquals(want, got)) throw new AssertionError("want " + want + "\n got " + got);
    }
    static void check(boolean c, String msg) { if (!c) throw new AssertionError(msg); }
    static void fails(String part, Body b) throws Exception {
        try { b.run(); } catch (RuntimeException | java.io.IOException e) {
            if (String.valueOf(e.getMessage()).contains(part)) return;
            throw new AssertionError("expected an error containing '" + part + "', got: " + e, e);
        }
        throw new AssertionError("expected an error containing '" + part + "'");
    }
}
