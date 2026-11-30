package quernstone.db;

import java.util.Map;

/** Name resolution as seen by one statement: a fixed snapshot plus the session's own uncommitted changes. */
public interface Catalog {
    /** The table, as of a committed version when version is non-null; null when there is no such table. */
    TableData table(String name, Long version);
    /** A table read straight from a file: read_csv, read_json, read_parquet or read_qst. */
    TableData tableFunction(String fn, String path);
    Map<String, quernstone.sql.Ast.Query> views();
}
