package quernstone.exec.op;

import quernstone.vec.Batch;

/** The receiving end of a pipeline. Locals belong to one worker; several waves of locals may come and go. */
public abstract class Sink {
    final Op owner;
    Sink(Op owner) { this.owner = owner; }
    abstract Object newLocal();
    abstract void consume(Object local, Batch b);
    abstract void finishLocal(Object local);
    /** True once no further rows are wanted. */
    boolean done() { return false; }
}
