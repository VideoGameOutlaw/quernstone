package quernstone.type;

/** Any error caused by the query or its data rather than by a defect in the engine. */
public final class SqlException extends RuntimeException {
    public SqlException(String m) { super(m); }
    public SqlException(String m, Throwable cause) { super(m, cause); }
}
