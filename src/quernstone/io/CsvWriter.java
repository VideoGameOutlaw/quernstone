package quernstone.io;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import quernstone.type.SqlException;
import quernstone.type.Type;
import quernstone.vec.Batch;

/** Writes comma-separated text with a header. NULL is an empty field and the empty string is a quoted one. */
public final class CsvWriter {
    private CsvWriter() { }
    public static void write(Path p, List<String> names, List<Type> types, List<Batch> batches) {
        try (BufferedWriter w = Files.newBufferedWriter(p)) {
            for (int c = 0; c < names.size(); c++) { if (c > 0) w.write(','); w.write(field(names.get(c))); }
            w.write('\n');
            for (Batch b : batches) for (int i = 0; i < b.n; i++) {
                int row = b.row(i);
                for (int c = 0; c < types.size(); c++) {
                    if (c > 0) w.write(',');
                    Object v = b.cols[c].get(row);
                    if (v != null) w.write(field(Text.format(types.get(c), v)));
                }
                w.write('\n');
            }
        } catch (IOException e) { throw new SqlException("cannot write " + p + ": " + e.getMessage(), e); }
    }
    private static String field(String s) {
        boolean q = s.isEmpty() || s.startsWith(" ") || s.endsWith(" ");
        for (int i = 0; i < s.length() && !q; i++) { char c = s.charAt(i); q = c == ',' || c == '"' || c == '\n' || c == '\r' || c == ';' || c == '\t' || c == '|'; }
        return q ? '"' + s.replace("\"", "\"\"") + '"' : s;
    }
}
