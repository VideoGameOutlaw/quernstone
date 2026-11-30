package quernstone.exec.expr;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.time.temporal.IsoFields;
import quernstone.type.Interval;
import quernstone.type.SqlException;
import quernstone.type.Type;
import quernstone.type.Type.Kind;

/** Calendar functions. */
final class Dates {
    private Dates() { }

    /** Adds months (clamping to the month's end), then days, then time. */
    static long shift(long micros, Interval i) {
        LocalDateTime t = Casts.stamp(micros).plusMonths(i.months()).plusDays(i.days()).plus(i.micros(), ChronoUnit.MICROS);
        return Casts.micros(t);
    }
    static long trunc(String unit, long micros) {
        LocalDateTime t = Casts.stamp(micros);
        LocalDate d = t.toLocalDate();
        return Casts.micros(switch (unit.toLowerCase(java.util.Locale.ROOT)) {
            case "millennium" -> LocalDate.of(Math.floorDiv(d.getYear() - 1, 1000) * 1000 + 1, 1, 1).atStartOfDay();
            case "century" -> LocalDate.of(Math.floorDiv(d.getYear() - 1, 100) * 100 + 1, 1, 1).atStartOfDay();
            case "decade" -> LocalDate.of(Math.floorDiv(d.getYear(), 10) * 10, 1, 1).atStartOfDay();
            case "year" -> LocalDate.of(d.getYear(), 1, 1).atStartOfDay();
            case "quarter" -> LocalDate.of(d.getYear(), (d.getMonthValue() - 1) / 3 * 3 + 1, 1).atStartOfDay();
            case "month" -> d.withDayOfMonth(1).atStartOfDay();
            case "week" -> d.minusDays(d.getDayOfWeek().getValue() - 1).atStartOfDay();
            case "day" -> d.atStartOfDay();
            case "hour" -> t.truncatedTo(ChronoUnit.HOURS);
            case "minute" -> t.truncatedTo(ChronoUnit.MINUTES);
            case "second" -> t.truncatedTo(ChronoUnit.SECONDS);
            case "millisecond" -> t.truncatedTo(ChronoUnit.MILLIS);
            case "microsecond" -> t;
            default -> throw new SqlException("unknown date_trunc unit '" + unit + "'");
        });
    }
    static Object part(String unit, Object v, Type t) {
        String u = unit.toLowerCase(java.util.Locale.ROOT);
        if (v instanceof Interval i) {
            return switch (u) {
                case "year" -> (long) (i.months() / 12);
                case "month" -> (long) (i.months() % 12);
                case "day" -> (long) i.days();
                case "hour" -> i.micros() / 3_600_000_000L;
                case "minute" -> i.micros() / 60_000_000 % 60;
                case "second" -> i.micros() / 1_000_000 % 60;
                case "epoch" -> (i.months() * 30L + i.days()) * 86_400 + i.micros() / 1_000_000;
                default -> throw new SqlException("unknown interval part '" + unit + "'");
            };
        }
        long m = t.kind() == Kind.DATE ? Math.multiplyExact((Long) v, Interval.DAY) : (Long) v;
        LocalDateTime x = Casts.stamp(m);
        return switch (u) {
            case "year" -> (long) x.getYear();
            case "quarter" -> (x.getMonthValue() - 1) / 3 + 1L;
            case "month" -> (long) x.getMonthValue();
            case "day" -> (long) x.getDayOfMonth();
            case "hour" -> (long) x.getHour();
            case "minute" -> (long) x.getMinute();
            case "second" -> (long) x.getSecond();
            case "millisecond" -> x.getSecond() * 1000L + x.getNano() / 1_000_000;
            case "microsecond" -> x.getSecond() * 1_000_000L + x.getNano() / 1000;
            case "dow" -> (long) (x.getDayOfWeek().getValue() % 7);
            case "isodow" -> (long) x.getDayOfWeek().getValue();
            case "doy" -> (long) x.getDayOfYear();
            case "week" -> (long) x.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR);
            case "isoyear" -> (long) x.get(IsoFields.WEEK_BASED_YEAR);
            case "decade" -> (long) Math.floorDiv(x.getYear(), 10);
            case "century" -> (long) Math.floorDiv(x.getYear() - 1, 100) + 1;
            case "epoch" -> Math.floorDiv(m, 1_000_000L);
            default -> throw new SqlException("unknown date part '" + unit + "'");
        };
    }
    /** TIMESTAMPTZ to the wall clock of a zone, or a wall clock in that zone to TIMESTAMPTZ. */
    static long atZone(long micros, String zone, Type from) {
        ZoneId z = ZoneId.of(zone);
        LocalDateTime t = Casts.stamp(micros);
        return Casts.micros(from.kind() == Kind.TIMESTAMPTZ ? t.atZone(ZoneOffset.UTC).withZoneSameInstant(z).toLocalDateTime()
            : t.atZone(z).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime());
    }
}
