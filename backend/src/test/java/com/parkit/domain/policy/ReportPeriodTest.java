package com.parkit.domain.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.parkit.exception.BookingRuleViolationException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;

class ReportPeriodTest {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    @Test
    void localDaysBecomeAHalfOpenUtcIntervalInTheFacilityZone() {
        ReportPeriod p = ReportPeriod.of(LocalDate.of(2030, 1, 7), LocalDate.of(2030, 1, 7), IST);
        assertThat(p.start()).isEqualTo(Instant.parse("2030-01-06T18:30:00Z"));   // 00:00 IST
        assertThat(p.end()).isEqualTo(Instant.parse("2030-01-07T18:30:00Z"));     // next 00:00 IST, exclusive
    }

    @Test
    void lastMinuteOfTheDayIsInsideAndNextMidnightIsOutside() {
        ReportPeriod p = ReportPeriod.of(LocalDate.of(2030, 1, 7), LocalDate.of(2030, 1, 7), IST);
        Instant lastMinute = LocalDateTime.of(2030, 1, 7, 23, 59).atZone(IST).toInstant();
        Instant nextMidnight = LocalDateTime.of(2030, 1, 8, 0, 0).atZone(IST).toInstant();
        assertThat(!lastMinute.isBefore(p.start()) && lastMinute.isBefore(p.end())).isTrue();
        assertThat(nextMidnight.isBefore(p.end())).isFalse();
    }

    @Test
    void exactly366DaysIsAllowedAnd367IsNot() {
        LocalDate from = LocalDate.of(2030, 1, 1);
        assertThat(ReportPeriod.of(from, from.plusDays(365), IST).to()).isEqualTo(from.plusDays(365));
        assertThatThrownBy(() -> ReportPeriod.of(from, from.plusDays(366), IST))
                .isInstanceOf(BookingRuleViolationException.class);
    }

    @Test
    void reversedOrMissingDatesAreRejected() {
        LocalDate d = LocalDate.of(2030, 1, 7);
        assertThatThrownBy(() -> ReportPeriod.of(d, d.minusDays(1), IST))
                .isInstanceOf(BookingRuleViolationException.class);
        assertThatThrownBy(() -> ReportPeriod.of(null, d, IST)).isInstanceOf(BookingRuleViolationException.class);
    }

    @Test
    void dayIsTheFacilityLocalDateOfNow() {
        Instant lateUtcEvening = Instant.parse("2030-01-07T19:00:00Z");           // 00:30 IST on Jan 8
        assertThat(ReportPeriod.day(lateUtcEvening, IST).from()).isEqualTo(LocalDate.of(2030, 1, 8));
    }
}
