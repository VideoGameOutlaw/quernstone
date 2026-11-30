package quernstone.exec.expr;

import java.util.ArrayList;
import java.util.List;
import quernstone.type.SqlException;

/** String functions; positions count code points. */
final class Text {
    private Text() { }

    static String slice(String s, long from, long to) {
        if (from >= to) return "";
        int n = s.length();
        if (s.codePointCount(0, n) == n) return s.substring((int) from, (int) to);
        int i = s.offsetByCodePoints(0, (int) from);
        return s.substring(i, s.offsetByCodePoints(i, (int) (to - from)));
    }
    /** SQLite's substr: 1-based, negative starts count from the end, negative lengths take characters before the start. */
    static String substr(String s, long start, Long length) {
        long n = s.codePointCount(0, s.length());
        long p1 = Math.max(-2_000_000_000L, Math.min(2_000_000_000L, start));
        long p2 = length == null ? 2_000_000_000L : Math.max(-2_000_000_000L, Math.min(2_000_000_000L, length));
        boolean neg = p2 < 0;
        if (neg) p2 = -p2;
        if (p1 < 0) {
            p1 += n;
            if (p1 < 0) { p2 = Math.max(0, p2 + p1); p1 = 0; }
        } else if (p1 > 0) p1--;
        else if (p2 > 0) p2--;
        if (neg) {
            p1 -= p2;
            if (p1 < 0) { p2 += p1; p1 = 0; }
        }
        p1 = Math.min(p1, n);
        return slice(s, p1, Math.min(n, p1 + Math.max(0, p2)));
    }
    static String trim(String s, String chars, boolean left, boolean right) {
        int i = 0, j = s.length();
        while (left && i < j && chars.indexOf(s.codePointAt(i)) >= 0) i += Character.charCount(s.codePointAt(i));
        while (right && j > i && chars.indexOf(s.codePointBefore(j)) >= 0) j -= Character.charCount(s.codePointBefore(j));
        return s.substring(i, j);
    }
    static String repeat(String s, long n) {
        if (n <= 0) return "";
        if (s.length() * (double) n > 100_000_000) throw new SqlException("string too long");
        return s.repeat((int) n);
    }
    static String pad(String s, long width, String with, boolean left) {
        long n = s.codePointCount(0, s.length());
        if (width <= n) return slice(s, 0, Math.max(0, width));
        if (with.isEmpty()) return s;
        if (width > 100_000_000) throw new SqlException("string too long");
        long need = width - n;
        String p = slice(repeat(with, need / with.codePointCount(0, with.length()) + 1), 0, need);
        return left ? p + s : s + p;
    }
    static List<String> split(String s, String sep) {
        var r = new ArrayList<String>();
        if (sep.isEmpty()) {
            s.codePoints().forEach(c -> r.add(Character.toString(c)));
            return r;
        }
        int at = 0;
        for (int i; (i = s.indexOf(sep, at)) >= 0; at = i + sep.length()) r.add(s.substring(at, i));
        r.add(s.substring(at));
        return r;
    }
    /** Greedy LIKE matching with single backtrack point: O(n*m) worst case, no recursion. */
    static boolean like(String s, String p, String escape, boolean fold) {
        if (escape != null && escape.codePointCount(0, escape.length()) != 1) throw new SqlException("ESCAPE must be one character");
        int esc = escape == null ? -1 : escape.codePointAt(0);
        if (fold) { s = s.toLowerCase(java.util.Locale.ROOT); p = p.toLowerCase(java.util.Locale.ROOT); }
        int i = 0, j = 0, star = -1, mark = 0;
        while (true) {
            boolean ok = false;
            if (j < p.length()) {
                int c = p.codePointAt(j), w = Character.charCount(c);
                if (c == esc && esc >= 0) {
                    if (j + w >= p.length()) return false;
                    int lit = p.codePointAt(j + w);
                    if (i < s.length() && s.codePointAt(i) == lit) { i += Character.charCount(lit); j += w + Character.charCount(lit); ok = true; }
                } else if (c == '%') {
                    star = ++j;
                    mark = i;
                    ok = true;
                } else if (i < s.length() && (c == '_' || s.codePointAt(i) == c)) {
                    i += Character.charCount(s.codePointAt(i));
                    j += w;
                    ok = true;
                }
            } else if (i == s.length()) return true;
            if (!ok) {
                if (star < 0 || mark >= s.length()) return false;
                mark += Character.charCount(s.codePointAt(mark));
                i = mark;
                j = star;
            }
        }
    }
}
