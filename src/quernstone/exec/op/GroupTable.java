package quernstone.exec.op;

import java.util.Arrays;
import quernstone.type.Type;
import quernstone.vec.Vec;

/** Open-addressing hash table that numbers distinct keys 0, 1, 2 ... NULLs compare equal. */
final class GroupTable {
    final Rows keys;
    long[] hash = new long[64];
    private int[] slots = new int[128];
    private int mask = 127;

    GroupTable(Type[] types) { keys = new Rows(types); }
    int size() { return keys.n; }
    long bytes() { return keys.bytes() + 8L * hash.length + 4L * slots.length; }

    int find(Vec[] k, int i, long h) {
        for (int s = (int) h & mask; ; s = (s + 1) & mask) {
            int g = slots[s] - 1;
            if (g < 0) return -1;
            if (hash[g] == h && Keys.equal(keys.v, g, k, i)) return g;
        }
    }
    int findOrAdd(Vec[] k, int i, long h) {
        int s = (int) h & mask;
        for (; slots[s] != 0; s = (s + 1) & mask) {
            int g = slots[s] - 1;
            if (hash[g] == h && Keys.equal(keys.v, g, k, i)) return g;
        }
        int g = keys.n;
        keys.appendRow(k, i);
        if (g == hash.length) hash = Arrays.copyOf(hash, g * 2);
        hash[g] = h;
        slots[s] = g + 1;
        if (keys.n * 2 > mask) rehash();
        return g;
    }
    private void rehash() {
        slots = new int[slots.length * 2];
        mask = slots.length - 1;
        for (int g = 0; g < keys.n; g++) {
            int s = (int) hash[g] & mask;
            while (slots[s] != 0) s = (s + 1) & mask;
            slots[s] = g + 1;
        }
    }
}
