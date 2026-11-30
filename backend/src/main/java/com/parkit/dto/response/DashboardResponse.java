package com.parkit.dto.response;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;

/**
 * Admin dashboard tiles; "today" is the current facility-local date.
 *
 * @param expectedArrivalsToday   CONFIRMED, starting today, no reassignment wait, check-in deadline not passed
 * @param overstayingNow          CHECKED_IN bookings past their scheduled end
 * @param outstandingOverstay     PENDING OVERSTAY payments (count and amount)
 * @param failedRefundsAwaitingRetry payments whose refunds all FAILED (count and amount), once per payment
 * @param activeReassignmentWaits CONFIRMED bookings whose wait has not ended
 * @param resolvedWaitsNotCheckedIn CONFIRMED bookings whose wait was resolved with a slot, before scheduled end
 * @param netRevenueToday         revenue report net for today
 */
public record DashboardResponse(Instant generatedAt, LocalDate today, OccupancyReportResponse.CategoryOccupancy occupancy,
                                long expectedArrivalsToday, long overstayingNow,
                                RevenueReportResponse.Amount outstandingOverstay,
                                RevenueReportResponse.Amount failedRefundsAwaitingRetry,
                                long activeReassignmentWaits, long resolvedWaitsNotCheckedIn,
                                BigDecimal netRevenueToday) {
}
