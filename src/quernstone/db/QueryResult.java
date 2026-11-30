package quernstone.db;

import java.util.ArrayList;
import java.util.List;
import quernstone.exec.Profile;
import quernstone.type.Type;
import quernstone.vec.Batch;

/** What a statement produced. updated is -1 for queries; profile is null unless the vectorised engine ran; text is set by EXPLAIN. */
public record QueryResult(List<String> names, List<Type> types, List<Batch> batches, long updated, Profile profile, long nanos, String text) {
    public List<List<Object>> rows() {
        var out = new ArrayList<List<Object>>();
        for (Batch b : batches) for (int i = 0; i < b.n; i++) {
            var row = new ArrayList<Object>(b.cols.length);
            for (var v : b.cols) row.add(v.get(b.row(i)));
            out.add(row);
        }
        return out;
    }
    static QueryResult count(long n) { return new QueryResult(List.of(), List.of(), List.of(), n, null, 0, null); }
    static QueryResult message(String text) { return new QueryResult(List.of(), List.of(), List.of(), 0, null, 0, text); }
}
