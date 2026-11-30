package quernstone.io;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.function.Function;
import quernstone.type.SqlException;
import quernstone.type.Type;
import quernstone.vec.Batch;

/** Reads delimited text. The delimiter, the header and the column types are inferred unless given. */
public final class CsvReader {
    public record Table(List<String> names, List<Type> types, List<Batch> batches) { }
    /** A null field means "infer". An unquoted field equal to nullText is NULL. */
    public record Options(Character delimiter, Boolean header, String nullText, boolean allText) {
        public static final Options DEFAULT = new Options(null, null, "", false);
    }
    private record Field(String text, boolean quoted) { }
    private record Parser(Type type, Function<String, Object> parse) { }
    private static final List<Parser> PARSERS = List.of(new Parser(Type.BOOLEAN, Text::bool), new Parser(Type.BIGINT, Text::integer),
        new Parser(Type.DOUBLE, Text::real), new Parser(Type.DATE, Text::date), new Parser(Type.TIMESTAMP, CsvReader::stamp));

    private CsvReader() { }
    /** A column mixing dates and timestamps is a timestamp column. */
    private static Object stamp(String s) {
        Long d = Text.date(s);
        return d != null ? (Object) (d * 86_400_000_000L) : Text.timestamp(s);
    }
    public static Table read(Path p, Options opt) {
        String s;
        try { s = Files.readString(p); } catch (IOException e) { throw new SqlException("cannot read " + p + ": " + e, e); }
        return parse(s, opt);
    }
    public static Table parse(String s, Options opt) {
        if (s.startsWith("﻿")) s = s.substring(1);
        List<List<Field>> rows = rows(s, opt.delimiter != null ? opt.delimiter : sniff(s), Integer.MAX_VALUE);
        if (rows.isEmpty()) throw new SqlException("empty CSV file");
        int width = rows.get(0).size();
        for (int i = 0; i < rows.size(); i++)
            if (rows.get(i).size() != width) throw new SqlException("CSV record " + (i + 1) + " has " + rows.get(i).size() + " fields, expected " + width);
        Parser[] kinds = new Parser[width];
        for (int c = 0; c < width; c++) kinds[c] = opt.allText ? null : infer(rows, c, 1, opt);
        boolean header = opt.header != null ? opt.header : looksLikeHeader(rows.get(0), kinds, opt);
        if (!header && !opt.allText) for (int c = 0; c < width; c++) kinds[c] = infer(rows, c, 0, opt);
        int from = header ? 1 : 0;
        List<String> names = new ArrayList<>();
        List<Type> types = new ArrayList<>();
        List<List<Object>> cols = new ArrayList<>();
        var used = new HashSet<String>();
        for (int c = 0; c < width; c++) {
            String n = header ? rows.get(0).get(c).text.strip() : "";
            if (n.isEmpty()) n = "column" + (c + 1);
            for (String base = n; !used.add(n.toLowerCase()); ) n = base + "_" + (used.size() + 1);
            names.add(n);
            types.add(kinds[c] == null ? Type.VARCHAR : kinds[c].type);
            List<Object> vals = new ArrayList<>();
            for (int r = from; r < rows.size(); r++) {
                Field f = rows.get(r).get(c);
                vals.add(isNull(f, opt) ? null : kinds[c] == null ? f.text : kinds[c].parse.apply(f.text.strip()));
            }
            cols.add(vals);
        }
        return new Table(names, types, Text.batches(types, cols, rows.size() - from));
    }
    private static boolean isNull(Field f, Options opt) { return !f.quoted && f.text.equals(opt.nullText); }
    /** The first parser that accepts every non-null value; null means text. */
    private static Parser infer(List<List<Field>> rows, int c, int from, Options opt) {
        for (Parser p : PARSERS) {
            boolean ok = true, any = false;
            for (int r = from; r < rows.size() && ok; r++) {
                Field f = rows.get(r).get(c);
                if (isNull(f, opt)) continue;
                any = true;
                ok = p.parse.apply(f.text.strip()) != null;
            }
            if (ok && any) return p;
            if (!any) return null;
        }
        return null;
    }
    /** A header does not fit the types below it; when all columns are text, it has distinct, non-empty names. */
    private static boolean looksLikeHeader(List<Field> first, Parser[] kinds, Options opt) {
        boolean typed = false;
        var seen = new HashSet<String>();
        boolean distinct = true;
        for (int c = 0; c < kinds.length; c++) {
            Field f = first.get(c);
            distinct &= !f.text.isBlank() && seen.add(f.text);
            if (kinds[c] == null || isNull(f, opt)) continue;
            typed = true;
            if (kinds[c].parse.apply(f.text.strip()) == null) return true;
        }
        return !typed && distinct;
    }
    /** The delimiter that splits the first lines into the same number (above one) of fields most often. */
    private static char sniff(String s) {
        char best = ',';
        double score = 0;
        for (char d : new char[] {',', ';', '\t', '|'}) {
            List<List<Field>> rows;
            try { rows = rows(s, d, 50); } catch (SqlException e) { continue; }
            if (rows.isEmpty() || rows.get(0).size() < 2) continue;
            int w = rows.get(0).size();
            double v = (double) rows.stream().filter(r -> r.size() == w).count() / rows.size() + Math.min(w, 100) / 1000.0;
            if (v > score) { score = v; best = d; }
        }
        return best;
    }
    private static List<List<Field>> rows(String s, char delim, int limit) {
        List<List<Field>> rows = new ArrayList<>();
        int n = s.length(), p = 0;
        while (p < n && rows.size() < limit) {
            List<Field> row = new ArrayList<>();
            if (s.charAt(p) == '\n' || s.charAt(p) == '\r') {
                // A blank line is a record only in a one-column file, where it is a NULL.
                if (!rows.isEmpty() && rows.get(0).size() == 1) rows.add(List.of(new Field("", false)));
                p = eol(s, p);
                continue;
            }
            while (true) {
                if (p < n && s.charAt(p) == '"') {
                    var sb = new StringBuilder();
                    p++;
                    while (true) {
                        if (p >= n) throw new SqlException("unterminated quoted field in CSV record " + (rows.size() + 1));
                        char c = s.charAt(p++);
                        if (c != '"') sb.append(c);
                        else if (p < n && s.charAt(p) == '"') { sb.append('"'); p++; }
                        else break;
                    }
                    // Text after the closing quote belongs to the field.
                    while (p < n && s.charAt(p) != delim && s.charAt(p) != '\n' && s.charAt(p) != '\r') sb.append(s.charAt(p++));
                    row.add(new Field(sb.toString(), true));
                } else {
                    int q = p;
                    while (p < n && s.charAt(p) != delim && s.charAt(p) != '\n' && s.charAt(p) != '\r') p++;
                    row.add(new Field(s.substring(q, p), false));
                }
                if (p < n && s.charAt(p) == delim) { p++; continue; }
                break;
            }
            rows.add(row);
            p = eol(s, p);
        }
        return rows;
    }
    private static int eol(String s, int p) {
        if (p < s.length() && s.charAt(p) == '\r') p++;
        if (p < s.length() && s.charAt(p) == '\n') p++;
        return p;
    }
}
