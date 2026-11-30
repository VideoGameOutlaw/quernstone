package quernstone.exec.gen;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Writes a class file with a constructor and one method. Version 49 (Java 5) is used because the verifier then infers types
 * itself and no stack map frames are needed.
 */
final class ClassFile {
    static final int ILOAD = 21, LLOAD = 22, DLOAD = 24, ALOAD = 25, ISTORE = 54, LSTORE = 55, DSTORE = 57, ASTORE = 58,
        LALOAD = 47, DALOAD = 49, AALOAD = 50, BALOAD = 51, IALOAD = 46, LASTORE = 80, DASTORE = 82, AASTORE = 83, BASTORE = 84,
        ACONST_NULL = 1, LCONST_0 = 9, LCONST_1 = 10, DCONST_0 = 14, LADD = 97, DADD = 99, DSUB = 103, LSUB = 101, LMUL = 105, DMUL = 107, DDIV = 111, LREM = 113, DREM = 115,
        LNEG = 117, DNEG = 119, IOR = 128, L2D = 138, LCMP = 148, IFEQ = 153, IFNE = 154, IFLT = 155, IFGE = 156, IFGT = 157, IFLE = 158,
        IF_ICMPGE = 162, GOTO = 167, IRETURN = 172, RETURN = 177, IFNULL = 198, I2L = 133, DCMPL = 151;

    /** A jump target; positions of jumps to it are patched when it is placed. */
    static final class Label { int at = -1, n; int[] refs = new int[4]; }

    private final ByteArrayOutputStream poolBytes = new ByteArrayOutputStream();
    private final DataOutputStream pool = new DataOutputStream(poolBytes);
    private final Map<String, Integer> index = new HashMap<>();
    private int poolSize = 1;
    private byte[] code = new byte[4096];
    private int len;

    int length() { return len; }
    private interface Put { void to(DataOutputStream o) throws IOException; }
    private int entry(String key, int slots, Put p) {
        Integer i = index.get(key);
        if (i != null) return i;
        try { p.to(pool); } catch (IOException e) { throw new UncheckedIOException(e); }
        int r = poolSize;
        poolSize += slots;
        index.put(key, r);
        return r;
    }
    private int utf(String s) { return entry("U" + s, 1, o -> { o.writeByte(1); o.writeUTF(s); }); }
    private int cls(String s) { int u = utf(s); return entry("C" + s, 1, o -> { o.writeByte(7); o.writeShort(u); }); }
    private int ref(int tag, String owner, String name, String desc) {
        int c = cls(owner), n = utf(name), d = utf(desc);
        int nt = entry("N" + name + " " + desc, 1, o -> { o.writeByte(12); o.writeShort(n); o.writeShort(d); });
        return entry("R" + tag + owner + "." + name + desc, 1, o -> { o.writeByte(tag); o.writeShort(c); o.writeShort(nt); });
    }
    private void u1(int b) {
        if (len == code.length) code = Arrays.copyOf(code, len * 2);
        code[len++] = (byte) b;
    }
    private void u2(int v) { u1(v >> 8); u1(v); }
    void op(int... ops) { for (int o : ops) u1(o); }
    void var(int op, int slot) {
        if (slot > 255) { u1(196); u1(op); u2(slot); } else { u1(op); u1(slot); }
    }
    void inc(int slot) { u1(196); u1(132); u2(slot); u2(1); }
    void iconst(int v) {
        if (v >= -1 && v <= 5) u1(3 + v); else { u1(17); u2(v); }
    }
    void lconst(long v) {
        if (v == 0) u1(LCONST_0); else if (v == 1) u1(LCONST_1);
        else { int i = entry("J" + v, 2, o -> { o.writeByte(5); o.writeLong(v); }); u1(20); u2(i); }
    }
    void dconst(double v) {
        long bits = Double.doubleToRawLongBits(v);
        if (bits == 0) u1(DCONST_0);
        else { int i = entry("D" + bits, 2, o -> { o.writeByte(6); o.writeLong(bits); }); u1(20); u2(i); }
    }
    void invokeStatic(String owner, String name, String desc) { int r = ref(10, owner, name, desc); u1(184); u2(r); }
    void invokeVirtual(String owner, String name, String desc) { int r = ref(10, owner, name, desc); u1(182); u2(r); }
    void checkcast(String c) { int r = cls(c); u1(192); u2(r); }
    void jump(int op, Label l) {
        int at = len;
        u1(op);
        if (l.at >= 0) u2(l.at - at);
        else {
            if (l.n == l.refs.length) l.refs = Arrays.copyOf(l.refs, l.n * 2);
            l.refs[l.n++] = at;
            u2(0);
        }
    }
    void place(Label l) {
        l.at = len;
        for (int i = 0; i < l.n; i++) {
            int off = len - l.refs[i];
            code[l.refs[i] + 1] = (byte) (off >> 8);
            code[l.refs[i] + 2] = (byte) off;
        }
    }
    /** A public final class implementing iface, with a no-argument constructor and the method whose code was emitted. */
    byte[] finish(String name, String iface, String method, String desc, int maxStack, int maxLocals) {
        int self = cls(name), sup = cls("java/lang/Object"), itf = cls(iface), init = utf("<init>"), v = utf("()V"), codeAttr = utf("Code"),
            m = utf(method), d = utf(desc), superInit = ref(10, "java/lang/Object", "<init>", "()V");
        var bytes = new ByteArrayOutputStream();
        try (var o = new DataOutputStream(bytes)) {
            o.writeInt(0xCAFEBABE);
            o.writeShort(0);
            o.writeShort(49);
            o.writeShort(poolSize);
            pool.flush();
            poolBytes.writeTo(o);
            o.writeShort(0x31);
            o.writeShort(self);
            o.writeShort(sup);
            o.writeShort(1);
            o.writeShort(itf);
            o.writeShort(0);
            o.writeShort(2);
            method(o, init, v, codeAttr, 1, 1, new byte[]{42, (byte) 183, (byte) (superInit >> 8), (byte) superInit, (byte) RETURN}, 5);
            method(o, m, d, codeAttr, maxStack, maxLocals, code, len);
            o.writeShort(0);
        } catch (IOException e) { throw new UncheckedIOException(e); }
        return bytes.toByteArray();
    }
    private static void method(DataOutputStream o, int name, int desc, int codeAttr, int stack, int locals, byte[] body, int n) throws IOException {
        o.writeShort(1);
        o.writeShort(name);
        o.writeShort(desc);
        o.writeShort(1);
        o.writeShort(codeAttr);
        o.writeInt(12 + n);
        o.writeShort(stack);
        o.writeShort(locals);
        o.writeInt(n);
        o.write(body, 0, n);
        o.writeShort(0);
        o.writeShort(0);
    }
}
