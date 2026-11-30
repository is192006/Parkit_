package com.parkit.dto.response;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * Revenue for a facility-local date range (BR-25, FR-58).
 *
 * <p>Successful payments and successful refunds are attributed to the period of their own
 * {@code completed_at}; {@code net = bookingPayments + overstayPayments - refunds}, which can be
 * negative when a refund completes in a later period than its payment. Pending (by
 * {@code created_at}) and failed (by {@code completed_at}) payments are never revenue.
 * {@code outstandingFailedRefunds} is the current position (payments whose refunds all FAILED),
 * independent of the range, counted once per payment.
 */
public record RevenueReportResponse(LocalDate from, LocalDate to, Amount bookingPayments, Amount overstayPayments,
                                    Amount refunds, BigDecimal netRevenue, Amount pendingPayments,
                                    Amount failedPayments, Amount outstandingFailedRefunds) {

    public record Amount(long count, BigDecimal amount) {
    }
}
