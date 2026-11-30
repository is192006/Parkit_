package com.parkit.dto.response;

import java.time.Instant;

/**
 * Admin view of a booking: the booking plus its customer and creator (FR-31, FR-48, FR-55).
 * {@code reassignmentWaitUntil} is set once an admin has started the (single) reassignment wait.
 * {@code waitResolvedAt} is set once an expired wait was resolved with a slot available (BR-26).
 */
public record AdminBookingResponse(BookingResponse booking, Long customerId, String customerName,
                                   String customerEmail, Long createdByUserId, Instant reassignmentWaitUntil,
                                   Instant waitResolvedAt) {
}
