package quernstone.exec;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;

/** Measured facts about one operator, filled while the query runs. cpuNanos is this operator's own time summed over threads. */
public final class Profile {
    public final String name, detail;
    public final List<Profile> children = new ArrayList<>();
    public final LongAdder rowsOut = new LongAdder(), cpuNanos = new LongAdder(), spilledBytes = new LongAdder();
    public volatile double estRows = -1;
    /** Free-form notes such as "generated code" or "bloom rejected 812 rows". */
    public volatile String note = "";
    public Profile(String name, String detail) { this.name = name; this.detail = detail; }
}
