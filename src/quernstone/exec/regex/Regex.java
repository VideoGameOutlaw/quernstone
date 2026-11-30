package quernstone.exec.regex;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import quernstone.type.SqlException;

/**
 * Linear-time regular expressions: a Thompson program run by a Pike VM when captures are needed and by a lazily built DFA
 * for plain matching. Syntax: literals, ., classes, \d \w \s \b, groups, alternation, greedy and lazy quantifiers, ^ $. No backreferences.
 */
public final class Regex {
    private static final int CHAR = 0, SPLIT = 1, JMP = 2, SAVE = 3, BOL = 4, EOL = 5, WORDB = 6, NWORDB = 7, MATCH = 8;
    private static final int MAX_PROGRAM = 10_000, MAX_STATES = 2_000;
    private static final Map<String, Regex> CACHE = java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Regex> e) { return size() > 128; }
    });

    private sealed interface Node { }
    private record Set(int[] ranges) implements Node { }
    private record Cat(List<Node> parts) implements Node { }
    private record Alt(List<Node> parts) implements Node { }
    private record Rep(Node n, int min, int max, boolean lazy) implements Node { }
    private record Group(Node n, int index) implements Node { }
    private record Assert(int op) implements Node { }

    private final String src;
    private final boolean fold, dotAll;
    private int pos, groups;
    private int[] op = new int[64], x = new int[64], y = new int[64];
    private int[][] sets = new int[64][];
    private int size;
    private boolean assertions;

    private Regex(String src, String flags) {
        this.src = src;
        for (char c : flags.toCharArray()) if ("ingsc".indexOf(c) < 0) throw new SqlException("unknown regular expression flag '" + c + "'");
        fold = flags.indexOf('i') >= 0;
        dotAll = flags.indexOf('s') >= 0;
        Node n = alt(0);
        if (pos < src.length()) throw bad("unmatched )");
        emit(new Group(n, 0));
        add(MATCH, 0, 0, null);
    }
    public static Regex compile(String pattern, String flags) {
        return CACHE.computeIfAbsent(flags + "/" + pattern, k -> new Regex(pattern, flags));
    }
    private SqlException bad(String why) { return new SqlException("invalid regular expression '" + src + "': " + why); }

    private Node alt(int depth) {
        if (depth > 200) throw bad("nested too deeply");
        var parts = new ArrayList<Node>();
        parts.add(cat(depth));
        while (pos < src.length() && src.charAt(pos) == '|') { pos++; parts.add(cat(depth)); }
        return parts.size() == 1 ? parts.get(0) : new Alt(parts);
    }
    private Node cat(int depth) {
        var parts = new ArrayList<Node>();
        while (pos < src.length() && src.charAt(pos) != '|' && src.charAt(pos) != ')') parts.add(quantified(depth));
        return new Cat(parts);
    }
    private Node quantified(int depth) {
        Node a = atom(depth);
        while (pos < src.length()) {
            int min, max;
            char c = src.charAt(pos);
            if (c == '*') { min = 0; max = -1; pos++; }
            else if (c == '+') { min = 1; max = -1; pos++; }
            else if (c == '?') { min = 0; max = 1; pos++; }
            else if (c == '{' && src.substring(pos).matches("(?s)\\{\\d{1,4}(,\\d{0,4})?\\}.*")) {
                int end = src.indexOf('}', pos);
                String[] p = src.substring(pos + 1, end).split(",", -1);
                min = Integer.parseInt(p[0]);
                max = p.length == 1 ? min : p[1].isEmpty() ? -1 : Integer.parseInt(p[1]);
                if (max >= 0 && max < min) throw bad("bad repetition range");
                pos = end + 1;
            } else break;
            boolean lazy = pos < src.length() && src.charAt(pos) == '?';
            if (lazy) pos++;
            a = new Rep(a, min, max, lazy);
        }
        return a;
    }
    private Node atom(int depth) {
        char c = src.charAt(pos);
        switch (c) {
            case '(': {
                pos++;
                int g = -1;
                if (src.startsWith("?:", pos)) pos += 2;
                else if (src.startsWith("?", pos)) throw bad("unsupported group");
                else g = ++groups;
                Node n = alt(depth + 1);
                if (pos >= src.length()) throw bad("missing )");
                pos++;
                return g < 0 ? n : new Group(n, g);
            }
            case '[': return charClass();
            case '.': pos++; return new Set(dotAll ? new int[]{0, 0x10FFFF} : new int[]{0, 9, 11, 0x10FFFF});
            case '^': pos++; return new Assert(BOL);
            case '$': pos++; return new Assert(EOL);
            case '*', '+', '?': throw bad("nothing to repeat");
            case '\\': {
                if (pos + 1 < src.length()) {
                    char e = src.charAt(pos + 1);
                    if (e == 'b' || e == 'B') { pos += 2; return new Assert(e == 'b' ? WORDB : NWORDB); }
                }
                return new Set(escape());
            }
            default: {
                int cp = src.codePointAt(pos);
                pos += Character.charCount(cp);
                return new Set(foldSet(new int[]{cp, cp}));
            }
        }
    }
    private static final int[] DIGIT = {'0', '9'}, WORD = {'0', '9', 'A', 'Z', '_', '_', 'a', 'z'}, SPACE = {9, 13, 32, 32};
    private int[] escape() {
        pos++;
        if (pos >= src.length()) throw bad("trailing backslash");
        int cp = src.codePointAt(pos);
        pos += Character.charCount(cp);
        return switch (cp) {
            case 'd' -> DIGIT;
            case 'D' -> negate(DIGIT);
            case 'w' -> WORD;
            case 'W' -> negate(WORD);
            case 's' -> SPACE;
            case 'S' -> negate(SPACE);
            case 'n' -> new int[]{10, 10};
            case 't' -> new int[]{9, 9};
            case 'r' -> new int[]{13, 13};
            case 'f' -> new int[]{12, 12};
            default -> {
                if (Character.isLetterOrDigit(cp)) throw bad("unsupported escape \\" + Character.toString(cp));
                yield new int[]{cp, cp};
            }
        };
    }
    private Node charClass() {
        pos++;
        boolean neg = pos < src.length() && src.charAt(pos) == '^';
        if (neg) pos++;
        var r = new ArrayList<int[]>();
        boolean first = true;
        while (true) {
            if (pos >= src.length()) throw bad("missing ]");
            if (src.charAt(pos) == ']' && !first) { pos++; break; }
            first = false;
            int[] a = classAtom();
            boolean single = a.length == 2 && a[0] == a[1];
            if (single && pos + 1 < src.length() && src.charAt(pos) == '-' && src.charAt(pos + 1) != ']') {
                pos++;
                int[] b = classAtom();
                if (b.length != 2 || b[0] != b[1] || b[0] < a[0]) throw bad("bad class range");
                a = new int[]{a[0], b[0]};
            }
            r.add(a);
        }
        int[] all = foldSet(r.stream().flatMapToInt(Arrays::stream).toArray());
        return new Set(neg ? negate(all) : normal(all));
    }
    private int[] classAtom() {
        if (src.charAt(pos) == '\\') {
            if (src.startsWith("\\b", pos)) { pos += 2; return new int[]{8, 8}; }
            return escape();
        }
        int cp = src.codePointAt(pos);
        pos += Character.charCount(cp);
        return new int[]{cp, cp};
    }
    private int[] foldSet(int[] r) {
        if (!fold) return r;
        var out = new ArrayList<int[]>();
        for (int i = 0; i < r.length; i += 2) {
            out.add(new int[]{r[i], r[i + 1]});
            for (int[] az : new int[][]{{'a', 'z', -32}, {'A', 'Z', 32}}) {
                int lo = Math.max(r[i], az[0]), hi = Math.min(r[i + 1], az[1]);
                if (lo <= hi) out.add(new int[]{lo + az[2], hi + az[2]});
            }
            if (r[i] == r[i + 1] && r[i] > 127) {
                int u = Character.toUpperCase(r[i]), l = Character.toLowerCase(r[i]);
                out.add(new int[]{u, u});
                out.add(new int[]{l, l});
            }
        }
        return normal(out.stream().flatMapToInt(Arrays::stream).toArray());
    }
    private static int[] normal(int[] r) {
        int[][] p = new int[r.length / 2][];
        for (int i = 0; i < p.length; i++) p[i] = new int[]{r[2 * i], r[2 * i + 1]};
        Arrays.sort(p, (a, b) -> Integer.compare(a[0], b[0]));
        var out = new ArrayList<int[]>();
        for (int[] q : p) {
            if (!out.isEmpty() && q[0] <= out.get(out.size() - 1)[1] + 1) out.get(out.size() - 1)[1] = Math.max(out.get(out.size() - 1)[1], q[1]);
            else out.add(q);
        }
        return out.stream().flatMapToInt(Arrays::stream).toArray();
    }
    private static int[] negate(int[] r) {
        int[] s = normal(r);
        var out = new ArrayList<int[]>();
        int at = 0;
        for (int i = 0; i < s.length; i += 2) {
            if (s[i] > at) out.add(new int[]{at, s[i] - 1});
            at = s[i + 1] + 1;
        }
        if (at <= 0x10FFFF) out.add(new int[]{at, 0x10FFFF});
        return out.stream().flatMapToInt(Arrays::stream).toArray();
    }

    private int add(int o, int a, int b, int[] set) {
        if (size >= MAX_PROGRAM) throw bad("too large");
        if (size == op.length) {
            op = Arrays.copyOf(op, size * 2);
            x = Arrays.copyOf(x, size * 2);
            y = Arrays.copyOf(y, size * 2);
            sets = Arrays.copyOf(sets, size * 2);
        }
        op[size] = o;
        x[size] = a;
        y[size] = b;
        sets[size] = set;
        return size++;
    }
    private void emit(Node n) {
        switch (n) {
            case Set s -> add(CHAR, 0, 0, s.ranges());
            case Cat c -> c.parts().forEach(this::emit);
            case Alt a -> {
                var ends = new ArrayList<Integer>();
                for (int i = 0; i < a.parts().size() - 1; i++) {
                    int sp = add(SPLIT, size + 1, 0, null);
                    emit(a.parts().get(i));
                    ends.add(add(JMP, 0, 0, null));
                    y[sp] = size;
                }
                emit(a.parts().get(a.parts().size() - 1));
                for (int e : ends) x[e] = size;
            }
            case Group g -> {
                add(SAVE, 2 * g.index(), 0, null);
                emit(g.n());
                add(SAVE, 2 * g.index() + 1, 0, null);
            }
            case Assert a -> { assertions = true; add(a.op(), 0, 0, null); }
            case Rep r -> {
                for (int i = 0; i < r.min(); i++) emit(r.n());
                if (r.max() < 0) {
                    int sp = add(SPLIT, 0, 0, null);
                    emit(r.n());
                    add(JMP, sp, 0, null);
                    branch(sp, r.lazy(), size);
                } else {
                    var sps = new ArrayList<Integer>();
                    for (int i = r.min(); i < r.max(); i++) { sps.add(add(SPLIT, 0, 0, null)); emit(r.n()); }
                    for (int sp : sps) branch(sp, r.lazy(), size);
                }
            }
        }
    }
    private void branch(int sp, boolean lazy, int out) {
        x[sp] = lazy ? out : sp + 1;
        y[sp] = lazy ? sp + 1 : out;
    }
    private static boolean in(int[] r, int c) {
        for (int i = 0; i < r.length; i += 2) {
            if (c < r[i]) return false;
            if (c <= r[i + 1]) return true;
        }
        return false;
    }
    private static boolean word(int c) { return c >= '0' && c <= '9' || c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c == '_'; }

    // Pike VM

    private final class Threads {
        final int[] pc = new int[size];
        final int[][] caps = new int[size][];
        final int[] mark = new int[size];
        int n, gen;
        void clear() { n = 0; gen++; }
        void add(int start, int at, String s, int[] cap0) {
            // Recursion replaced by an explicit stack; capture changes copy the array.
            var work = new java.util.ArrayDeque<Object[]>();
            work.push(new Object[]{start, cap0});
            while (!work.isEmpty()) {
                Object[] w = work.pop();
                int p = (Integer) w[0];
                int[] cap = (int[]) w[1];
                if (mark[p] == gen) continue;
                mark[p] = gen;
                switch (op[p]) {
                    case JMP -> work.push(new Object[]{x[p], cap});
                    case SPLIT -> { work.push(new Object[]{y[p], cap}); work.push(new Object[]{x[p], cap}); }
                    case SAVE -> {
                        int[] c = cap.clone();
                        c[x[p]] = at;
                        work.push(new Object[]{p + 1, c});
                    }
                    case BOL -> { if (at == 0) work.push(new Object[]{p + 1, cap}); }
                    case EOL -> { if (at == s.length()) work.push(new Object[]{p + 1, cap}); }
                    case WORDB, NWORDB -> {
                        boolean a = at > 0 && word(s.charAt(at - 1)), b = at < s.length() && word(s.charAt(at));
                        if ((a != b) == (op[p] == WORDB)) work.push(new Object[]{p + 1, cap});
                    }
                    default -> { pc[n] = p; caps[n++] = cap; }
                }
            }
        }
    }
    /** Leftmost match from a start offset: group bounds {s0,e0,s1,e1,...} with -1 for unset, or null. */
    public int[] find(String s, int from) {
        Threads cur = new Threads(), next = new Threads();
        int[] blank = new int[2 * groups + 2], best = null;
        Arrays.fill(blank, -1);
        cur.clear();
        int at = from;
        while (true) {
            if (best == null) cur.add(0, at, s, blank);
            if (cur.n == 0 && best != null) break;
            next.clear();
            int c = at < s.length() ? s.codePointAt(at) : -1;
            int nat = c < 0 ? at : at + Character.charCount(c);
            for (int i = 0; i < cur.n; i++) {
                int p = cur.pc[i];
                if (op[p] == MATCH) { best = cur.caps[i]; break; }
                if (c >= 0 && in(sets[p], c)) next.add(p + 1, nat, s, cur.caps[i]);
            }
            if (c < 0) break;
            Threads t = cur;
            cur = next;
            next = t;
            at = nat;
        }
        return best;
    }

    // Lazy DFA for matching only. ASCII transitions are cached per state; programs with assertions use the VM.

    private static final class State { final int[] pcs; final boolean accept; final State[] ascii = new State[128]; State(int[] p, boolean a) { pcs = p; accept = a; } }
    private Map<String, State> states;
    private State start;
    private State closure(int[] seeds, int n) {
        boolean[] seen = new boolean[size];
        int[] stack = new int[size * 2 + n + 2];
        int sp = 0;
        for (int i = n - 1; i >= 0; i--) stack[sp++] = seeds[i];
        boolean acc = false;
        while (sp > 0) {
            int p = stack[--sp];
            if (seen[p]) continue;
            seen[p] = true;
            switch (op[p]) {
                case JMP -> stack[sp++] = x[p];
                case SPLIT -> { stack[sp++] = y[p]; stack[sp++] = x[p]; }
                case SAVE -> stack[sp++] = p + 1;
                case MATCH -> acc = true;
                default -> { }
            }
        }
        int k = 0;
        int[] r = new int[size];
        for (int p = 0; p < size; p++) if (seen[p] && op[p] == CHAR) r[k++] = p;
        int[] pcs = Arrays.copyOf(r, k);
        boolean a = acc;
        if (states.size() > MAX_STATES) states.clear();
        return states.computeIfAbsent(Arrays.toString(pcs) + a, key -> new State(pcs, a));
    }
    private State step(State s, int c) {
        int[] seeds = new int[s.pcs.length + 1];
        int n = 0;
        for (int p : s.pcs) if (in(sets[p], c)) seeds[n++] = p + 1;
        seeds[n++] = 0;
        return closure(seeds, n);
    }
    /** True when the pattern occurs anywhere in s. */
    public boolean matches(String s) {
        if (assertions) return find(s, 0) != null;
        synchronized (this) {
            if (start == null) {
                states = new HashMap<>();
                start = closure(new int[]{0}, 1);
            }
            State st = start;
            for (int i = 0; !st.accept && i < s.length(); ) {
                int c = s.codePointAt(i);
                i += Character.charCount(c);
                State nx = c < 128 ? st.ascii[c] : null;
                if (nx == null) {
                    nx = step(st, c);
                    if (c < 128) st.ascii[c] = nx;
                }
                st = nx;
            }
            return st.accept;
        }
    }
    public String extract(String s, int group) {
        if (group < 0 || group > groups) throw new SqlException("regular expression has no group " + group);
        int[] m = find(s, 0);
        return m == null || m[2 * group] < 0 ? "" : s.substring(m[2 * group], m[2 * group + 1]);
    }
    /** Replacement text may use \0 to \9. */
    public String replace(String s, String with, boolean all) {
        var sb = new StringBuilder();
        int at = 0, from = 0;
        while (from <= s.length()) {
            int[] m = find(s, from);
            if (m == null) break;
            sb.append(s, at, m[0]);
            for (int i = 0; i < with.length(); i++) {
                char c = with.charAt(i);
                if (c == '\\' && i + 1 < with.length()) {
                    char d = with.charAt(++i);
                    if (d < '0' || d > '9') { sb.append(d); continue; }
                    int g = d - '0';
                    if (g <= groups && m[2 * g] >= 0) sb.append(s, m[2 * g], m[2 * g + 1]);
                } else sb.append(c);
            }
            at = m[1];
            from = m[1] > m[0] ? m[1] : m[1] + (m[1] < s.length() ? Character.charCount(s.codePointAt(m[1])) : 1);
            if (!all) break;
        }
        return sb.append(s, Math.min(at, s.length()), s.length()).toString();
    }
}
