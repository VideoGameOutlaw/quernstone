package quernstone.db;

import java.util.List;
import quernstone.type.Type;
import quernstone.vec.Batch;

/** One immutable snapshot of a table. Safe for concurrent reads. */
public interface TableData {
    /** A conjunct "column op constant" that may be used to skip whole morsels (op: = < <= > >=, value boxed, non-null). */
    record ZonePred(int col, String op, Object value) { }
    String name();
    List<String> names();
    List<Type> types();
    long rows();
    int morsels();
    /** Batches of at most Vec.SIZE rows with vectors in cols order; may carry selection vectors (deleted rows); empty if skipped. */
    Batch[] morsel(int m, int[] cols, List<ZonePred> preds);
    TableStats stats();
}
