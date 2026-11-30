package com.parkit.domain.policy;

import com.parkit.exception.BookingRuleViolationException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;

/**
 * Facility-local inclusive date range for reports (BR-25, BR-28), converted to the half-open
 * UTC interval {@code [from 00:00, (to + 1) 00:00)} in the facility time zone.
 *
 * @param from  first facility-local day, inclusive
 * @param to    last facility-local day, inclusive
 * @param start {@code from} at local midnight, as an instant (inclusive)
 * @param end   the day after {@code to} at local midnight, as an instant (exclusive)
 */
public record ReportPeriod(LocalDate from, LocalDate to, Instant start, Instant end) {

    /** Longest allowed range, counting both ends. */
    public static final int MAX_DAYS = 366;

    /** @throws BookingRuleViolationException (422) if {@code to < from} or the range exceeds {@link #MAX_DAYS} */
    public static ReportPeriod of(LocalDate from, LocalDate to, ZoneId zone) {
        if (from == null || to == null) {
            throw new BookingRuleViolationException("Both 'from' and 'to' dates are required.");
        }
        if (to.isBefore(from)) {
            throw new BookingRuleViolationException("'to' must not be before 'from'.");
        }
        if (ChronoUnit.DAYS.between(from, to) + 1 > MAX_DAYS) {
            throw new BookingRuleViolationException("The date range may cover at most %d days.".formatted(MAX_DAYS));
        }
        return new ReportPeriod(from, to, from.atStartOfDay(zone).toInstant(),
                to.plusDays(1).atStartOfDay(zone).toInstant());
    }

    /** The single facility-local day containing {@code now}. */
    public static ReportPeriod day(Instant now, ZoneId zone) {
        LocalDate today = now.atZone(zone).toLocalDate();
        return of(today, today, zone);
    }
}
