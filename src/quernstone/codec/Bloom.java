package quernstone.codec;

/** A blocked Bloom filter: the high hash bits choose a 512-bit block, the low bits six positions in it. */
public final class Bloom {
    public final long[] words;

    /** The number of words must be a power of two of at least eight. */
    public Bloom(long[] words) {
        if (words.length < 8 || Integer.bitCount(words.length) != 1) throw In.bad("bloom size");
        this.words = words;
    }
    /** About 12 bits per expected key, which gives a false-positive rate near 1 %. */
    public static Bloom sized(int keys) {
        long w = Math.max(8, Math.min(1 << 22, keys * 12L / 64));
        return new Bloom(new long[Integer.highestOneBit((int) (w * 2 - 1))]);
    }
    private int block(long h) { return (int) (h >>> 40) & words.length / 8 - 1; }
    public void add(long h) {
        int b = block(h) * 8, x = (int) h, y = (int) (h >>> 20) | 1;
        for (int i = 0; i < 6; i++, x += y) words[b + (x >>> 29)] |= 1L << (x >>> 23);
    }
    public boolean mightContain(long h) {
        int b = block(h) * 8, x = (int) h, y = (int) (h >>> 20) | 1;
        for (int i = 0; i < 6; i++, x += y) if ((words[b + (x >>> 29)] & 1L << (x >>> 23)) == 0) return false;
        return true;
    }
}
