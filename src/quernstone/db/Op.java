package quernstone.db;

import java.util.ArrayList;
import java.util.List;
import quernstone.codec.In;
import quernstone.codec.Out;
import quernstone.type.Type;

/** One change inside a commit. A manifest record is a version number followed by these. */
sealed interface Op {
    record CreateTable(long table, String name, List<String> names, List<Type> types) implements Op { }
    record DropTable(long table) implements Op { }
    record AddSegment(long table, long segment, int rows) implements Op { }
    /** Ascending row positions inside one segment. */
    record Delete(long table, long segment, int[] positions) implements Op { }
    record CreateView(String name, String sql) implements Op { }
    record DropView(String name) implements Op { }

    static byte[] encode(long version, List<Op> ops) {
        Out o = new Out();
        o.uvar(version).uvar(ops.size());
        for (Op op : ops) switch (op) {
            case CreateTable c -> {
                o.u8(1).uvar(c.table).str(c.name).uvar(c.names.size());
                for (int i = 0; i < c.names.size(); i++) { o.str(c.names.get(i)); type(o, c.types.get(i)); }
            }
            case DropTable d -> o.u8(2).uvar(d.table);
            case AddSegment a -> o.u8(3).uvar(a.table).uvar(a.segment).uvar(a.rows);
            case Delete d -> {
                o.u8(4).uvar(d.table).uvar(d.segment).uvar(d.positions.length);
                int last = 0;
                for (int p : d.positions) { o.uvar(p - last); last = p; }
            }
            case CreateView v -> o.u8(5).str(v.name).str(v.sql);
            case DropView v -> o.u8(6).str(v.name);
        }
        return o.done();
    }
    record Decoded(long version, List<Op> ops) { }
    static Decoded decode(byte[] bytes) {
        In in = new In(bytes);
        long version = in.uvar();
        int n = in.size();
        var ops = new ArrayList<Op>();
        for (int k = 0; k < n; k++) ops.add(switch (in.u8()) {
            case 1 -> {
                long id = in.uvar();
                String name = in.str();
                int c = in.size();
                var names = new ArrayList<String>();
                var types = new ArrayList<Type>();
                for (int i = 0; i < c; i++) { names.add(in.str()); types.add(type(in)); }
                yield new CreateTable(id, name, names, types);
            }
            case 2 -> new DropTable(in.uvar());
            case 3 -> new AddSegment(in.uvar(), in.uvar(), in.len(Integer.MAX_VALUE));
            case 4 -> {
                long t = in.uvar(), s = in.uvar();
                int[] p = new int[in.size()];
                int last = 0;
                for (int i = 0; i < p.length; i++) p[i] = last += in.len(Integer.MAX_VALUE);
                yield new Delete(t, s, p);
            }
            case 5 -> new CreateView(in.str(), in.str());
            case 6 -> new DropView(in.str());
            default -> throw In.bad("unknown manifest operation");
        });
        if (in.left() != 0) throw In.bad("trailing bytes in manifest record");
        return new Decoded(version, ops);
    }
    private static void type(Out o, Type t) {
        o.u8(t.kind().ordinal()).u8(t.p()).u8(t.s()).uvar(t.fields().size());
        for (Type.Field f : t.fields()) { o.str(f.name()); type(o, f.type()); }
    }
    private static Type type(In in) {
        int k = in.u8(), p = in.u8(), s = in.u8(), n = in.size();
        if (k >= Type.Kind.values().length) throw In.bad("unknown type in manifest");
        var f = new ArrayList<Type.Field>();
        for (int i = 0; i < n; i++) f.add(new Type.Field(in.str(), type(in)));
        return new Type(Type.Kind.values()[k], p, s, List.copyOf(f));
    }
}
