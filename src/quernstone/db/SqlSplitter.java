package quernstone.db;

import java.util.ArrayList;
import java.util.List;

/** Cuts a script at top-level semicolons, aware of quotes and comments. */
public final class SqlSplitter {
    private SqlSplitter() { }
    /** The last piece is the unfinished remainder and may be blank. */
    public static List<String> split(String s) {
        var out = new ArrayList<String>();
        int start = 0, i = 0, n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (c == '\'' || c == '"') {
                int j = s.indexOf(c, i + 1);
                i = j < 0 ? n : j + 1;
            } else if (c == '-' && i + 1 < n && s.charAt(i + 1) == '-') {
                int j = s.indexOf('\n', i);
                i = j < 0 ? n : j + 1;
            } else if (c == '/' && i + 1 < n && s.charAt(i + 1) == '*') {
                int j = s.indexOf("*/", i + 2);
                i = j < 0 ? n : j + 2;
            } else if (c == ';') {
                out.add(s.substring(start, i));
                start = ++i;
            } else i++;
        }
        out.add(s.substring(start));
        return out;
    }
    /** True when a quote or block comment is still open, so a trailing semicolon does not end the statement. */
    public static boolean complete(String s) {
        List<String> p = split(s);
        return p.size() > 1 && stripComments(p.get(p.size() - 1)).isBlank();
    }
    static String stripComments(String s) { return s.replaceAll("--[^\n]*(\n|$)", " ").replaceAll("(?s)/\\*.*?\\*/", " "); }
}
