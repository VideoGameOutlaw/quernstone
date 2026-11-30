package quernstone.exec.expr;

/** A constant LIKE pattern with shortcuts for 'x%' and '%x%'. */
public final class LikePattern {
    private final String pattern, head, middle;
    public LikePattern(String p) {
        pattern = p;
        int n = p.length();
        boolean simple = p.indexOf('_') < 0;
        head = simple && n > 0 && p.indexOf('%') == n - 1 ? p.substring(0, n - 1) : null;
        middle = simple && n > 1 && p.charAt(0) == '%' && p.indexOf('%', 1) == n - 1 ? p.substring(1, n - 1) : null;
    }
    public boolean test(String s) {
        return head != null ? s.startsWith(head) : middle != null ? s.contains(middle) : Text.like(s, pattern, null, false);
    }
}
