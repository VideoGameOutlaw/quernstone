package quernstone.test;

/** Runs every suite; arguments filter cases by substring. */
public final class Main {
    public static void main(String[] args) {
        T.filters = args;
        CodecTests.all();
        FileTests.all();
        ParquetTests.all();
        IoTests.all();
        ExprTests.all();
        SqlTests.all();
        OptTests.all();
        EngineTests.all();
        DbTests.all();
        UiTests.all();
        QueryTests.all();
        FuzzTests.all();
        System.out.printf("%n%d passed, %d failed%n", T.passed, T.failures.size());
        for (String f : T.failures) System.out.println("  " + f);
        System.exit(T.failures.isEmpty() ? 0 : 1);
    }
}
