package quernstone.exec.op;

/** A sink that passes rows on to another sink; each local carries its own state and the downstream local. */
abstract class StreamSink<S> extends Sink {
    final Sink down;
    StreamSink(Op owner, Sink down) { super(owner); this.down = down; }
    static final class Local<S> { S state; Object down; }
    abstract S newState();
    abstract void consume(S state, Object downLocal, quernstone.vec.Batch b);

    @Override final Object newLocal() {
        var l = new Local<S>();
        l.down = down.newLocal();
        l.state = newState();
        return l;
    }
    @SuppressWarnings("unchecked")
    @Override final void consume(Object local, quernstone.vec.Batch b) {
        var l = (Local<S>) local;
        consume(l.state, l.down, b);
    }
    @Override final void finishLocal(Object local) { down.finishLocal(((Local<?>) local).down); }
    @Override boolean done() { return down.done(); }
}
