package quernstone.parquet;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import quernstone.codec.In;
import quernstone.type.Type;
import quernstone.vec.Vec;

/** Shreds nested values into leaf columns with repetition and definition levels, and puts them back together. */
final class Dremel {
    /** One leaf column: levels for every entry, values only for entries whose definition level is the maximum. */
    static final class Leaf {
        final Node node;
        int[] def = new int[64], rep = new int[64];
        int n;
        Vec vals;
        int count;
        /** Read cursors. */
        int at, valAt;

        Leaf(Node node) { this.node = node; vals = new Vec(node.type, 64); }
        void level(int r, int d) {
            if (n == def.length) { def = Arrays.copyOf(def, n * 2); rep = Arrays.copyOf(rep, n * 2); }
            rep[n] = r;
            def[n++] = d;
        }
        private void room() {
            if (count < vals.capacity()) return;
            Vec w = new Vec(vals.type, count * 2);
            if (w.l != null) System.arraycopy(vals.l, 0, w.l, 0, count);
            else if (w.d != null) System.arraycopy(vals.d, 0, w.d, 0, count);
            else System.arraycopy(vals.o, 0, w.o, 0, count);
            vals = w;
        }
        void value(Object v) { room(); vals.set(count++, v); }
        void value(Vec src, int i) { room(); vals.copyFrom(count++, src, i); }
    }

    private Dremel() { }

    static void shred(Node n, Object v, int r, int d, Leaf[] leaves) {
        if (v == null) {
            if (!n.optional) throw new quernstone.type.SqlException("NULL in required Parquet field " + n.name);
            nulls(n, r, d, leaves);
            return;
        }
        switch (n.shape) {
            case LEAF -> { leaves[n.leaf].level(r, n.def); leaves[n.leaf].value(v); }
            case STRUCT -> {
                List<?> row = (List<?>) v;
                for (int i = 0; i < n.kids.size(); i++) shred(n.kids.get(i), row.get(i), r, n.def, leaves);
            }
            case LIST -> {
                List<?> l = (List<?>) v;
                if (l.isEmpty()) nulls(n, r, n.def, leaves);
                for (int i = 0; i < l.size(); i++) shred(n.kids.get(0), l.get(i), i == 0 ? r : n.rep, n.repDef, leaves);
            }
            case MAP -> {
                Map<?, ?> m = (Map<?, ?>) v;
                if (m.isEmpty()) nulls(n, r, n.def, leaves);
                int i = 0;
                for (var e : m.entrySet()) {
                    int rr = i++ == 0 ? r : n.rep;
                    shred(n.kids.get(0), e.getKey(), rr, n.repDef, leaves);
                    shred(n.kids.get(1), e.getValue(), rr, n.repDef, leaves);
                }
            }
        }
    }
    private static void nulls(Node n, int r, int d, Leaf[] leaves) {
        if (n.shape == Node.Shape.LEAF) leaves[n.leaf].level(r, d);
        else for (Node k : n.kids) nulls(k, r, d, leaves);
    }

    /** Reads the next value of a node; leaves is indexed by leaf number. */
    static Object assemble(Node n, Leaf[] leaves) {
        Leaf first = leaves[n.leaf];
        if (first.at >= first.n) throw In.bad("column ends early");
        int d = first.def[first.at];
        if (n.optional && d < n.def) { skip(n, leaves); return null; }
        switch (n.shape) {
            case LEAF -> { first.at++; return first.vals.get(first.valAt++); }
            case STRUCT -> {
                List<Object> r = new ArrayList<>(n.kids.size());
                for (Node k : n.kids) r.add(assemble(k, leaves));
                return r;
            }
            case LIST -> {
                List<Object> r = new ArrayList<>();
                if (d < n.repDef) { skip(n, leaves); return r; }
                do r.add(assemble(n.kids.get(0), leaves)); while (first.at < first.n && first.rep[first.at] == n.rep);
                return r;
            }
            case MAP -> {
                var m = new LinkedHashMap<Object, Object>();
                if (d < n.repDef) { skip(n, leaves); return m; }
                do {
                    Object k = assemble(n.kids.get(0), leaves);
                    m.put(k, assemble(n.kids.get(1), leaves));
                } while (first.at < first.n && first.rep[first.at] == n.rep);
                return m;
            }
        }
        throw new IllegalStateException();
    }
    /** Steps every leaf below over one placeholder entry. */
    private static void skip(Node n, Leaf[] leaves) {
        if (n.shape == Node.Shape.LEAF) leaves[n.leaf].at++;
        else for (Node k : n.kids) skip(k, leaves);
    }
    /** A placeholder has no value, so a NULL leaf type has none either. */
    static boolean flat(Node n) { return n.shape == Node.Shape.LEAF && n.rep == 0 && n.def <= 1 && n.type.kind() != Type.Kind.NULL; }
}
