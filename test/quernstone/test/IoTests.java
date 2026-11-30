package quernstone.test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import quernstone.io.CsvReader;
import quernstone.io.CsvWriter;
import quernstone.io.JsonReader;
import quernstone.type.Type;

final class IoTests {
    static CsvReader.Table csv(String s) { return CsvReader.parse(s, CsvReader.Options.DEFAULT); }
    static List<List<Object>> rows(CsvReader.Table t) { return FileTests.rows(t.batches(), t.names().size()); }

    static void all() {
        T.test("csv: types, quotes, embedded newlines, NULL against empty", () -> {
            var t = csv("id,price,ok,day,at,note\r\n1,2.5,true,2024-02-29,2024-02-29 13:45:06.25,\"a \"\"b\"\"\nc,d\"\r\n2,,false,1970-01-01,1970-01-01T00:00,\"\"\r\n-3,4,TRUE,1969-12-31,1969-12-31 23:59:59,\r\n");
            T.eq(List.of("id", "price", "ok", "day", "at", "note"), t.names());
            T.eq(List.of(Type.BIGINT, Type.DOUBLE, Type.BOOLEAN, Type.DATE, Type.TIMESTAMP, Type.VARCHAR), t.types());
            var r = rows(t);
            T.eq(Arrays.asList(1L, 2.5, true, 19_782L, 19_782L * 86_400_000_000L + 49_506_250_000L, "a \"b\"\nc,d"), r.get(0));
            T.eq(Arrays.asList(2L, null, false, 0L, 0L, ""), r.get(1));
            T.eq(Arrays.asList(-3L, 4.0, true, -1L, -1_000_000L, null), r.get(2));
        });
        T.test("csv: the delimiter and the header are sniffed", () -> {
            T.eq(List.of("a", "b"), csv("a;b\n1,5;2\n").names());
            T.eq(3, csv("x\ty\tz\n1\t2\t3\n").names().size());
            var t = csv("1|2\n3|4\n");
            T.eq(List.of("column1", "column2"), t.names());
            T.eq(2, rows(t).size());
            T.eq(List.of("name", "city"), csv("name,city\nann,oslo\n").names());
            T.eq(List.of("a", "a_2"), csv("a,a\n1,2\n").names());
        });
        T.test("csv: look-alikes stay text; bad shapes are errors", () -> {
            T.eq(List.of(Type.VARCHAR, Type.VARCHAR, Type.DOUBLE, Type.VARCHAR), csv("zip,d,big,v\n01234,2023-02-29,99999999999999999999,1.2.3\n").types());
            T.fails("expected 2", () -> csv("a,b\n1,2\n3\n"));
            T.fails("unterminated", () -> csv("a,b\n1,\"x\n"));
            T.fails("empty", () -> csv(""));
        });
        T.test("csv: written files read back", () -> {
            var types = List.of(Type.BIGINT, Type.VARCHAR, Type.DOUBLE, Type.DATE, Type.TIMESTAMP, Type.BOOLEAN);
            var bs = FileTests.batches(new Random(31), types, 4000);
            Path p = Files.createTempFile("q", ".csv");
            CsvWriter.write(p, FileTests.names(6), types, bs);
            var t = CsvReader.read(p, CsvReader.Options.DEFAULT);
            T.eq(types, t.types());
            FileTests.same(FileTests.rows(bs, 6), rows(t));
            Files.delete(p);
        });
        T.test("json: NDJSON with nesting, missing fields and mixed kinds", () -> {
            var t = JsonReader.parse("{\"a\":1,\"b\":{\"x\":[1,2.5],\"y\":null},\"m\":7}\n{\"b\":{\"x\":[],\"y\":\"q\\u00e9\\n\"},\"a\":-9223372036854775808,\"m\":{\"k\":[true]}}\n");
            T.eq(List.of("a", "b", "m"), t.names());
            T.eq(Type.struct(List.of(new Type.Field("x", Type.list(Type.DOUBLE)), new Type.Field("y", Type.VARCHAR))), t.types().get(1));
            var r = rows(t);
            T.eq(Arrays.asList(1L, Arrays.asList(List.of(1.0, 2.5), null), "7"), r.get(0));
            T.eq(Arrays.asList(Long.MIN_VALUE, Arrays.asList(List.of(), "q\u00e9\n"), "{\"k\":[true]}"), r.get(1));
        });
        T.test("json: arrays, scalars and errors", () -> {
            T.eq(2, rows(JsonReader.parse(" [ {\"a\":true}, {\"a\":false} ] ")).size());
            T.eq(List.of("value"), JsonReader.parse("[1,2,3]").names());
            T.eq(Type.DOUBLE, JsonReader.parse("{\"a\":1}\n{\"a\":18446744073709551616}").types().get(0));
            for (String s : List.of("{", "[1,", "{\"a\":tru}", "{\"a\" 1}", "\"\\u00g0\"", "[1 2]", "{\"a\":--1}", "[".repeat(5000))) T.fails("JSON", () -> JsonReader.parse(s));
        });
    }
}
