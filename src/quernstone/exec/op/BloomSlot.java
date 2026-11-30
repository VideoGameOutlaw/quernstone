package quernstone.exec.op;

import java.util.concurrent.atomic.LongAdder;
import quernstone.codec.Bloom;

/** A run-time join filter: filled when the build side is complete, read by a scan on the probe side. */
final class BloomSlot {
    volatile Bloom bloom;
    final LongAdder tested = new LongAdder(), rejected = new LongAdder();
    /** A filter that rejects almost nothing is switched off. */
    boolean useful() { long t = tested.sum(); return t < 16_384 || rejected.sum() * 10 > t; }
}
