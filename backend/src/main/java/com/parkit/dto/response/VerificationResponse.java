package com.parkit.dto.response;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Result of verifying a booking reference (typed by hand or read from the QR code) before
 * check-in (FR-48). Read-only: nothing is changed. {@code reason} explains why check-in is not
 * possible right now.
 *
 * @param checkInOpensAt  start minus the early check-in allowance
 * @param checkInDeadline start plus the late-arrival grace; the wait end while a wait is active or
 *                        unresolved; the scheduled end once the wait was resolved with a slot (BR-26)
 * @param outstandingOverstay unpaid overstay penalty, 0.00 if none
 */
public record VerificationResponse(AdminBookingResponse booking, boolean canCheckIn, String reason,
                                   Instant checkInOpensAt, Instant checkInDeadline, boolean facilityOpen,
                                   boolean slotOccupiedByOverstay, BigDecimal outstandingOverstay) {
}
