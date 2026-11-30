package quernstone.exec.op;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import quernstone.exec.Profile;
import quernstone.exec.Settings;
import quernstone.type.SqlException;
import quernstone.vec.Batch;

/** State of one running query: workers, memory budget, temporary files, shared results and recursion tables. */
public final class Ctx implements AutoCloseable {
    interface Task { void run(int i, Object local); }
    public final Settings settings;
    final AtomicLong memory = new AtomicLong();
    final Map<Integer, List<Batch>> shared = new HashMap<>();
    final Map<Integer, List<Batch>> working = new HashMap<>();
    private final List<SpillFile> files = new ArrayList<>();

    public Ctx(Settings s) { settings = s; }

    boolean overLimit() { return memory.get() > settings.memoryLimit; }

    /** Runs tasks 0..n-1 as morsels pulled by the workers, each worker holding one sink local. */
    void parallel(int n, Sink sink, Task task) { parallel(n, settings.threads, sink, task); }
    void parallel(int n, int maxWorkers, Sink sink, Task task) {
        int workers = Math.max(1, Math.min(maxWorkers, n));
        var next = new AtomicInteger();
        var error = new AtomicReference<Throwable>();
        Profile owner = CURRENT.get().profile;
        Runnable worker = () -> {
            try {
                Object local = sink.newLocal();
                for (int i; (i = next.getAndIncrement()) < n && error.get() == null && !sink.done(); ) task.run(i, local);
                if (error.get() == null) sink.finishLocal(local);
            } catch (Throwable e) {
                error.compareAndSet(null, e);
            }
        };
        if (workers == 1) worker.run();
        else {
            Thread[] ts = new Thread[workers];
            for (int i = 0; i < workers; i++) {
                ts[i] = new Thread(() -> {
                    Profile prev = enter(owner);
                    try { worker.run(); } finally { exit(prev); }
                }, "quern-worker-" + i);
                ts[i].setDaemon(true);
                ts[i].start();
            }
            boolean interrupted = false;
            // Waiting for the workers is not this operator's work.
            Profile waiting = enter(null);
            for (Thread t : ts) {
                while (true) {
                    try { t.join(); break; } catch (InterruptedException e) {
                        interrupted = true;
                        error.compareAndSet(null, new SqlException("query cancelled"));
                    }
                }
            }
            exit(waiting);
            if (interrupted) Thread.currentThread().interrupt();
        }
        Throwable e = error.get();
        if (e instanceof RuntimeException r) throw r;
        if (e instanceof Error r) throw r;
    }
    /** Runs tasks that push into no sink. */
    void parallel(int n, java.util.function.IntConsumer task) {
        parallel(n, new Sink(null) {
            Object newLocal() { return null; }
            void consume(Object l, Batch b) { }
            void finishLocal(Object l) { }
        }, (i, l) -> task.accept(i));
    }

    synchronized SpillFile newFile(quernstone.type.Type[] types, Profile prof) {
        SpillFile f = new SpillFile(settings.tempDir, types, prof);
        files.add(f);
        return f;
    }
    @Override public synchronized void close() { for (SpillFile f : files) f.delete(); }

    private static final class Timer { Profile profile; long since; }
    private static final ThreadLocal<Timer> CURRENT = ThreadLocal.withInitial(Timer::new);
    /** Charges the time so far to the running operator and makes p the running one. */
    static Profile enter(Profile p) {
        Timer t = CURRENT.get();
        long now = System.nanoTime();
        if (t.profile != null) t.profile.cpuNanos.add(now - t.since);
        Profile prev = t.profile;
        t.profile = p;
        t.since = now;
        return prev;
    }
    static void exit(Profile prev) { enter(prev); }
    /** Runs an operator with its time charged to itself. */
    public static void run(Op op, Ctx cx, Sink sink) {
        Profile prev = enter(op.prof);
        try { op.run(cx, sink); } finally { exit(prev); }
    }
}
