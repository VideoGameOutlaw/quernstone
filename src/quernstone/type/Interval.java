package quernstone.type;

/** Months, days and microseconds kept apart, because a month has no fixed number of days. */
public record Interval(int months, int days, long micros) implements Comparable<Interval> {
    public static final long DAY = 86_400_000_000L;
    public Interval plus(Interval o) { return new Interval(Math.addExact(months, o.months), Math.addExact(days, o.days), Math.addExact(micros, o.micros)); }
    public Interval negate() { return new Interval(-months, -days, -micros); }
    public Interval times(long k) { return new Interval(Math.toIntExact(months * k), Math.toIntExact(days * k), Math.multiplyExact(micros, k)); }
    /** Ordering uses 30-day months, as PostgreSQL does. */
    @Override public int compareTo(Interval o) {
        return key().compareTo(o.key());
    }
    private java.math.BigInteger key() {
        return java.math.BigInteger.valueOf(months * 30L + days).multiply(java.math.BigInteger.valueOf(DAY)).add(java.math.BigInteger.valueOf(micros));
    }
    @Override public boolean equals(Object o) { return o instanceof Interval i && compareTo(i) == 0; }
    @Override public int hashCode() { return key().hashCode(); }
    @Override public String toString() {
        var sb = new StringBuilder();
        if (months / 12 != 0) sb.append(months / 12).append(Math.abs(months / 12) == 1 ? " year " : " years ");
        if (months % 12 != 0) sb.append(months % 12).append(Math.abs(months % 12) == 1 ? " month " : " months ");
        if (days != 0) sb.append(days).append(Math.abs(days) == 1 ? " day " : " days ");
        if (micros != 0 || sb.isEmpty()) {
            long m = Math.abs(micros);
            sb.append(micros < 0 ? "-" : "").append(String.format("%02d:%02d:%02d", m / 3_600_000_000L, m / 60_000_000 % 60, m / 1_000_000 % 60));
            if (m % 1_000_000 != 0) sb.append(String.format(".%06d", m % 1_000_000));
        }
        return sb.toString().trim();
    }
}
