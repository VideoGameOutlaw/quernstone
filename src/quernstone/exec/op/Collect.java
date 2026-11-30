package quernstone.exec.op;

import java.util.ArrayList;
import java.util.List;
import quernstone.vec.Batch;

/** Gathers dense batches: the query result, shared subplans and recursion steps. Order is kept when the source has one worker. */
public final class Collect extends Sink {
    private final List<Batch> all = new ArrayList<>();
    public Collect(Op owner) { super(owner); }
    @Override Object newLocal() { return new ArrayList<Batch>(); }
    @SuppressWarnings("unchecked")
    @Override void consume(Object local, Batch b) { ((List<Batch>) local).add(b.dense()); }
    @SuppressWarnings("unchecked")
    @Override void finishLocal(Object local) { synchronized (all) { all.addAll((List<Batch>) local); } }
    public List<Batch> batches() { return all; }
}
