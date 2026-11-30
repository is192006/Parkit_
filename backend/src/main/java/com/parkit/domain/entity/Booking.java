package com.parkit.domain.entity;

import com.parkit.domain.enums.BookingStatus;
import com.parkit.exception.HoldExpiredException;
import com.parkit.exception.InvalidStateTransitionException;
import jakarta.persistence.AttributeOverride;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;

/**
 * Parking booking (table {@code bookings}).
 *
 * <p>A new booking always starts as a PENDING_PAYMENT hold (BR-10). Status
 * has no public setter: it changes only through the transition methods
 * below, each checked against the {@link BookingStatus} transition table.
 * Check-in, check-out and cancellation of confirmed bookings are added with
 * their use cases in later phases.
 *
 * <p>The composite FK {@code (vehicle_id, user_id) -> vehicles} guarantees
 * the vehicle belongs to the customer; it is enforced by the database.
 */
@Entity
@Table(name = "bookings")
@AttributeOverride(name = "id", column = @Column(name = "booking_id"))
public class Booking extends BaseEntity {

    @NotBlank
    @Size(max = 32)
    @Column(name = "booking_reference", nullable = false, length = 32, unique = true, updatable = false)
    private String bookingReference;

    /** The customer (deliberate denormalization, kept consistent by the composite FK). */
    @NotNull
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false, updatable = false)
    private User customer;

    @NotNull
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "vehicle_id", nullable = false, updatable = false)
    private Vehicle vehicle;

    /** Current slot; may change on reassignment (BR-26). */
    @NotNull
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "slot_id", nullable = false)
    private ParkingSlot slot;

    @NotNull
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "created_by_user_id", nullable = false, updatable = false)
    private User createdBy;

    @NotNull
    @Column(name = "scheduled_start", nullable = false, updatable = false)
    private Instant scheduledStart;

    @NotNull
    @Column(name = "scheduled_end", nullable = false, updatable = false)
    private Instant scheduledEnd;

    /** Set once at creation, never extended (BR-10). */
    @NotNull
    @Column(name = "hold_expires_at", nullable = false, updatable = false)
    private Instant holdExpiresAt;

    /** Set once on first confirmation, never cleared (BR-09). */
    @Column(name = "confirmed_at")
    private Instant confirmedAt;

    @Column(name = "actual_check_in")
    private Instant actualCheckIn;

    @Column(name = "actual_check_out")
    private Instant actualCheckOut;

    @NotNull
    @DecimalMin(value = "0.00", inclusive = false)
    @Digits(integer = 8, fraction = 2)
    @Column(name = "hourly_rate_snapshot", nullable = false, precision = 10, scale = 2, updatable = false)
    private BigDecimal hourlyRateSnapshot;

    @NotNull
    @DecimalMin(value = "0.00", inclusive = false)
    @Digits(integer = 8, fraction = 2)
    @Column(name = "daily_rate_snapshot", nullable = false, precision = 10, scale = 2, updatable = false)
    private BigDecimal dailyRateSnapshot;

    @NotNull
    @DecimalMin(value = "0.00", inclusive = false)
    @Digits(integer = 8, fraction = 2)
    @Column(name = "booking_amount", nullable = false, precision = 10, scale = 2, updatable = false)
    private BigDecimal bookingAmount;

    @NotNull
    @DecimalMin("0.00")
    @Digits(integer = 8, fraction = 2)
    @Column(name = "overstay_amount", nullable = false, precision = 10, scale = 2)
    private BigDecimal overstayAmount = BigDecimal.ZERO.setScale(2);

    /** Open-hours overstay minutes only (BR-19). */
    @PositiveOrZero
    @Column(name = "overstay_minutes", nullable = false)
    private int overstayMinutes;

    @Column(name = "reassignment_wait_until")
    private Instant reassignmentWaitUntil;

    /** Set once when an expired wait is resolved with a compatible slot available (BR-26). */
    @Column(name = "wait_resolved_at")
    private Instant waitResolvedAt;

    @NotNull
    @Enumerated(EnumType.STRING)
    @Column(name = "booking_status", nullable = false, length = 20)
    private BookingStatus status;

    @Column(name = "cancelled_at")
    private Instant cancelledAt;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "cancelled_by_user_id")
    private User cancelledBy;

    @Size(max = 255)
    @Column(name = "cancellation_reason", length = 255)
    private String cancellationReason;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    protected Booking() {
        // for JPA
    }

    /** Creates a new PENDING_PAYMENT hold with a rate snapshot (BR-10, BR-20). */
    public Booking(String bookingReference, User customer, Vehicle vehicle, ParkingSlot slot, User createdBy,
                   Instant scheduledStart, Instant scheduledEnd, Instant holdExpiresAt,
                   BigDecimal hourlyRateSnapshot, BigDecimal dailyRateSnapshot, BigDecimal bookingAmount) {
        this.bookingReference = bookingReference;
        this.customer = customer;
        this.vehicle = vehicle;
        this.slot = slot;
        this.createdBy = createdBy;
        this.scheduledStart = scheduledStart;
        this.scheduledEnd = scheduledEnd;
        this.holdExpiresAt = holdExpiresAt;
        this.hourlyRateSnapshot = hourlyRateSnapshot;
        this.dailyRateSnapshot = dailyRateSnapshot;
        this.bookingAmount = bookingAmount;
        this.status = BookingStatus.PENDING_PAYMENT;
    }

    /** Cancellation reason when a customer releases their own hold (BR-10). */
    public static final String REASON_HOLD_RELEASED = "HOLD_RELEASED";

    /** True while the payment hold is still valid at {@code now} (BR-08, BR-10). */
    public boolean isHoldActive(Instant now) {
        return status == BookingStatus.PENDING_PAYMENT && holdExpiresAt.isAfter(now);
    }

    /**
     * PENDING_PAYMENT to PAYMENT_EXPIRED once the hold has run out (BR-10).
     *
     * @throws InvalidStateTransitionException if not a hold, or the hold has not expired yet
     */
    public void expireHold(Instant now) {
        requireTransition(BookingStatus.PAYMENT_EXPIRED);
        if (holdExpiresAt.isAfter(now)) {
            throw new InvalidStateTransitionException("The payment hold has not expired yet.");
        }
        this.status = BookingStatus.PAYMENT_EXPIRED;
    }

    /**
     * The customer releases their own hold: PENDING_PAYMENT to CANCELLED with
     * reason HOLD_RELEASED. No refund applies: nothing was paid (BR-10).
     * {@code confirmed_at} stays null, which keeps a released hold
     * distinguishable from a cancelled confirmed booking.
     *
     * @throws InvalidStateTransitionException if the booking is not a hold
     * @throws HoldExpiredException            if the hold has already expired
     */
    public void releaseHold(Instant now, User releasedBy) {
        // CONFIRMED -> CANCELLED is also a valid transition (BR-13), so the
        // table alone is not enough: only a PENDING_PAYMENT hold can be released.
        if (status != BookingStatus.PENDING_PAYMENT) {
            throw new InvalidStateTransitionException(
                    "Only a payment hold can be released; this booking is %s.".formatted(status));
        }
        if (!holdExpiresAt.isAfter(now)) {
            throw new HoldExpiredException("The payment hold has already expired.");
        }
        this.status = BookingStatus.CANCELLED;
        this.cancelledAt = now;
        this.cancelledBy = releasedBy;
        this.cancellationReason = REASON_HOLD_RELEASED;
    }

    /**
     * PENDING_PAYMENT to CONFIRMED after a successful payment within the hold
     * (BR-11). {@code confirmed_at} is set once and never cleared (BR-09).
     * Invoked by the payment flow (later phase); the hold is never extended.
     *
     * @throws InvalidStateTransitionException if the booking is not a hold
     * @throws HoldExpiredException            if the hold has expired
     */
    public void confirm(Instant now) {
        requireTransition(BookingStatus.CONFIRMED);
        if (!holdExpiresAt.isAfter(now)) {
            throw new HoldExpiredException("The payment hold has expired.");
        }
        this.status = BookingStatus.CONFIRMED;
        this.confirmedAt = now;
    }

    /** CONFIRMED to CHECKED_IN. The check-in window and facility hours are checked by the caller (BR-16 to BR-18). */
    public void checkIn(Instant now) {
        requireTransition(BookingStatus.CHECKED_IN);
        this.status = BookingStatus.CHECKED_IN;
        this.actualCheckIn = now;
    }

    /**
     * CONFIRMED to NO_SHOW (BR-16). Never valid during an active or unresolved reassignment wait;
     * after a wait resolved with a slot available it applies at scheduled end (BR-26). The caller enforces that.
     */
    public void markNoShow() {
        requireTransition(BookingStatus.NO_SHOW);
        this.status = BookingStatus.NO_SHOW;
    }

    /**
     * CHECKED_IN to COMPLETED, recording the open-hours overstay (BR-18, BR-19).
     * {@code overstayMinutes > 0} exactly when {@code penalty > 0} (ck_overstay).
     */
    public void checkOut(Instant now, int overstayMinutes, BigDecimal penalty) {
        requireTransition(BookingStatus.COMPLETED);
        if (now.isBefore(actualCheckIn)) {
            throw new InvalidStateTransitionException("Check-out cannot be before check-in.");
        }
        this.status = BookingStatus.COMPLETED;
        this.actualCheckOut = now;
        this.overstayMinutes = overstayMinutes;
        this.overstayAmount = penalty.setScale(2);
    }

    /** Starts the one-and-only reassignment wait (BR-26); it can never be restarted or extended. */
    public void startReassignmentWait(Instant until) {
        if (status != BookingStatus.CONFIRMED) {
            throw new InvalidStateTransitionException("Only a confirmed booking can wait for a slot.");
        }
        if (reassignmentWaitUntil != null) {
            throw new InvalidStateTransitionException("A reassignment wait was already used for this booking.");
        }
        this.reassignmentWaitUntil = until;
    }

    /**
     * Records that the expired wait was resolved with a compatible slot available, so the
     * booking stays CONFIRMED (BR-26). Happens at most once.
     */
    public void resolveWaitWithSlot(Instant now) {
        if (status != BookingStatus.CONFIRMED || reassignmentWaitUntil == null || now.isBefore(reassignmentWaitUntil)) {
            throw new InvalidStateTransitionException("Only a confirmed booking with an ended wait can be resolved.");
        }
        if (waitResolvedAt != null) {
            throw new InvalidStateTransitionException("This reassignment wait was already resolved.");
        }
        this.waitResolvedAt = now;
    }

    /** Moves a CONFIRMED booking to another slot; times and price never change (BR-26). */
    public void reassignTo(ParkingSlot newSlot) {
        if (status != BookingStatus.CONFIRMED) {
            throw new InvalidStateTransitionException("Only a confirmed booking can be reassigned.");
        }
        this.slot = newSlot;
    }

    /**
     * Cancels a PENDING_PAYMENT or CONFIRMED booking (BR-13, BR-14). The caller
     * checks who may cancel and when, and issues any refund in the same
     * transaction. A reason is mandatory (ck_cancelled).
     *
     * @throws InvalidStateTransitionException for any other status
     */
    public void cancel(Instant now, User cancelledBy, String reason) {
        requireTransition(BookingStatus.CANCELLED);
        this.status = BookingStatus.CANCELLED;
        this.cancelledAt = now;
        this.cancelledBy = cancelledBy;
        this.cancellationReason = reason;
    }

    private void requireTransition(BookingStatus target) {
        if (!status.canTransitionTo(target)) {
            throw new InvalidStateTransitionException(
                    "A booking in status %s cannot become %s.".formatted(status, target));
        }
    }

    public String getBookingReference() {
        return bookingReference;
    }

    public User getCustomer() {
        return customer;
    }

    public Vehicle getVehicle() {
        return vehicle;
    }

    public ParkingSlot getSlot() {
        return slot;
    }

    public User getCreatedBy() {
        return createdBy;
    }

    public Instant getScheduledStart() {
        return scheduledStart;
    }

    public Instant getScheduledEnd() {
        return scheduledEnd;
    }

    public Instant getHoldExpiresAt() {
        return holdExpiresAt;
    }

    public Instant getConfirmedAt() {
        return confirmedAt;
    }

    public Instant getActualCheckIn() {
        return actualCheckIn;
    }

    public Instant getActualCheckOut() {
        return actualCheckOut;
    }

    public BigDecimal getHourlyRateSnapshot() {
        return hourlyRateSnapshot;
    }

    public BigDecimal getDailyRateSnapshot() {
        return dailyRateSnapshot;
    }

    public BigDecimal getBookingAmount() {
        return bookingAmount;
    }

    public BigDecimal getOverstayAmount() {
        return overstayAmount;
    }

    public int getOverstayMinutes() {
        return overstayMinutes;
    }

    public Instant getReassignmentWaitUntil() {
        return reassignmentWaitUntil;
    }

    public Instant getWaitResolvedAt() {
        return waitResolvedAt;
    }

    public BookingStatus getStatus() {
        return status;
    }

    public Instant getCancelledAt() {
        return cancelledAt;
    }

    public User getCancelledBy() {
        return cancelledBy;
    }

    public String getCancellationReason() {
        return cancellationReason;
    }

    public long getVersion() {
        return version;
    }
}
