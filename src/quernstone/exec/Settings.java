package quernstone.exec;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

/** Per-session knobs. disabledRules names optimiser rules to leave out. */
public final class Settings {
    public enum Mode { VECTORISED, GENERATED, INTERPRETED }
    public Mode mode = Mode.GENERATED;
    public int threads = Math.min(4, Runtime.getRuntime().availableProcessors());
    /** Bytes that hash tables, sorts and other pipeline breakers may hold before they spill. */
    public long memoryLimit = 512L << 20;
    public Path tempDir = Path.of(System.getProperty("java.io.tmpdir"));
    public boolean runtimeBloom = true;
    public final Set<String> disabledRules = new HashSet<>();
    public Settings copy() {
        Settings s = new Settings();
        s.mode = mode; s.threads = threads; s.memoryLimit = memoryLimit; s.tempDir = tempDir; s.runtimeBloom = runtimeBloom;
        s.disabledRules.addAll(disabledRules);
        return s;
    }
}
