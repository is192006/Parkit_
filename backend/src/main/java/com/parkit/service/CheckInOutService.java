package com.parkit.service;

import com.parkit.config.PolicyProperties;
import com.parkit.domain.entity.Booking;
import com.parkit.domain.entity.ParkingSlot;
import com.parkit.domain.entity.Payment;
import com.parkit.domain.enums.BookingStatus;
import com.parkit.domain.enums.PaymentMethod;
import com.parkit.domain.enums.PaymentStatus;
import com.parkit.domain.enums.PaymentType;
import com.parkit.domain.enums.VehicleType;
import com.parkit.domain.policy.BookingInterval;
import com.parkit.domain.policy.OperatingHoursPolicy;
import com.parkit.dto.response.AdminBookingResponse;
import com.parkit.dto.response.PaymentResponse;
import com.parkit.dto.response.VerificationResponse;
import com.parkit.exception.BookingRuleViolationException;
import com.parkit.exception.InvalidStateTransitionException;
import com.parkit.exception.ResourceNotFoundException;
import com.parkit.exception.SlotUnavailableException;
import com.parkit.gateway.ChargeRequest;
import com.parkit.gateway.GatewayResult;
import com.parkit.gateway.PaymentGateway;
import com.parkit.gateway.SimulatedOutcome;
import com.parkit.repository.BookingRepository;
import com.parkit.repository.ParkingSlotRepository;
import com.parkit.repository.PaymentRepository;
import com.parkit.repository.SlotBlockRepository;
import com.parkit.repository.UserRepository;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Admin verification, check-in, reassignment wait, check-out, overstay and its
 * collection (BR-16 to BR-19, BR-26, FR-48 to FR-54).
 *
 * <p><b>Lock order</b> (ARCHITECTURE.md §6): category slots (ascending id) first, then the
 * booking row, then payments/refunds. Operations that may allocate a slot (check-in,
 * starting a wait) read only the vehicle category without loading the booking, lock the
 * category's slots, and only then lock the booking, so they can never deadlock with hold
 * creation or each other, and the booking state they validate is read after the locks.
 * Check-out and collection lock only the booking (no slot is chosen).
 *
 * <p><b>Window rules</b> are evaluated against the injected clock, never by trusting the
 * scheduler (BR-16):
 * <ul>
 *   <li>no wait: check-in from {@code start - 30 min} until {@code start + 15 min} (exclusive);
 *       at or after that instant the CONFIRMED booking becomes NO_SHOW;</li>
 *   <li>an ACTIVE wait suspends the no-show rule;</li>
 *   <li>an EXPIRED wait is resolved exactly once ({@link #resolveExpiredWait}, or lazily on a
 *       check-in attempt, both under the category slot locks): if no compatible slot is free the
 *       booking is cancelled with a full refund (NO_SLOT_AFTER_OVERSTAY); otherwise it stays
 *       CONFIRMED, {@code wait_resolved_at} is set and the wait is never restarted;</li>
 *   <li>after a wait resolved with a slot, check-in is allowed until {@code scheduled_end}, each
 *       attempt re-checking slot availability; at or after {@code scheduled_end} the booking
 *       becomes NO_SHOW without refund (BR-16). It is never NO_SHOW before its wait is resolved.</li>
 * </ul>
 * Lazy transitions (NO_SHOW, wait expiry) are <i>returned</i> as a {@link Rejection}, not
 * thrown, so they commit; the controller then answers HTTP 422.
 *
 * <p><b>Overstay limitation:</b> open minutes are computed with the facility operating
 * hours configured at check-out time; if an admin changes the hours, earlier periods are
 * not recalculated with the old hours. Only whole open minutes count.
 */
@Service
public class CheckInOutService {

    /** Why a request was refused after a lazy state change that has already been committed. */
    public enum Rejection { NO_SHOW, WAIT_EXPIRED }

    /** Booking after a successful operation, or the committed rejection (booking is then null). */
    public record OperationResult(AdminBookingResponse booking, Rejection rejection) {
        static OperationResult ok(AdminBookingResponse b) {
            return new OperationResult(b, null);
        }

        static OperationResult rejected(Rejection r) {
            return new OperationResult(null, r);
        }
    }

    /** Result of resolving an expired reassignment wait. */
    public enum WaitOutcome { CANCELLED, KEPT, NOT_DUE }

    private enum Window { OPEN, TOO_EARLY, NO_SHOW, WAIT_EXPIRED, NO_SHOW_AFTER_WAIT }

    private record Locked(Booking booking, Map<Long, ParkingSlot> slots) {
    }

    private final BookingRepository bookingRepository;
    private final ParkingSlotRepository slotRepository;
    private final PaymentRepository paymentRepository;
    private final SlotBlockRepository blockRepository;
    private final UserRepository userRepository;
    private final SlotAllocationService allocationService;
    private final CancellationService cancellationService;
    private final FacilityService facilityService;
    private final BookingMapper mapper;
    private final AuditService auditService;
    private final PaymentGateway gateway;
    private final PolicyProperties policy;
    private final Clock clock;

    public CheckInOutService(BookingRepository bookingRepository, ParkingSlotRepository slotRepository,
                             PaymentRepository paymentRepository, SlotBlockRepository blockRepository,
                             UserRepository userRepository, SlotAllocationService allocationService,
                             CancellationService cancellationService, FacilityService facilityService,
                             BookingMapper mapper, AuditService auditService, PaymentGateway gateway,
                             PolicyProperties policy, Clock clock) {
        this.bookingRepository = bookingRepository;
        this.slotRepository = slotRepository;
        this.paymentRepository = paymentRepository;
        this.blockRepository = blockRepository;
        this.userRepository = userRepository;
        this.allocationService = allocationService;
        this.cancellationService = cancellationService;
        this.facilityService = facilityService;
        this.mapper = mapper;
        this.auditService = auditService;
        this.gateway = gateway;
        this.policy = policy;
        this.clock = clock;
    }

    static String overstayKey(Booking booking) {
        return "OV:" + booking.getId();
    }

    // ============================================================== verify

    /** Read-only check-in readiness for a reference typed by hand or decoded from the QR code (FR-48). */
    @Transactional(readOnly = true)
    public VerificationResponse verify(String reference) {
        Booking b = bookingRepository.findByBookingReference(reference.strip())
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found."));
        Instant now = Instant.now(clock);
        ZoneId zone = facilityService.getZoneId();
        boolean open = isOpen(now);
        Window window = window(b, now);
        boolean overstayer = b.getStatus() == BookingStatus.CONFIRMED
                && bookingRepository.existsOverstayerOnSlot(b.getSlot().getId(), b.getId(), now);

        String reason = null;
        if (b.getStatus() != BookingStatus.CONFIRMED) {
            reason = "Booking is " + b.getStatus() + ".";
        } else if (window == Window.NO_SHOW) {
            reason = "The late-arrival deadline has passed; this booking is a no-show.";
        } else if (window == Window.NO_SHOW_AFTER_WAIT) {
            reason = "The scheduled end has passed after the reassignment wait; this booking is a no-show.";
        } else if (window == Window.WAIT_EXPIRED) {
            reason = "The reassignment wait has ended; check-in will re-check slot availability. If no slot is "
                    + "free the booking is cancelled and refunded.";
        } else if (window == Window.TOO_EARLY) {
            reason = "Check-in has not opened yet.";
        } else if (!open) {
            reason = "The facility is closed.";
        }
        BigDecimal outstanding = paymentRepository.findByIdempotencyKey(overstayKey(b))
                .filter(p -> p.getStatus() == PaymentStatus.PENDING).map(Payment::getAmount)
                .orElse(BigDecimal.ZERO.setScale(2));
        Instant deadline = b.getReassignmentWaitUntil() == null
                ? b.getScheduledStart().plus(policy.lateArrivalGrace())
                : b.getWaitResolvedAt() != null ? b.getScheduledEnd() : b.getReassignmentWaitUntil();
        return new VerificationResponse(mapper.toAdminResponse(b, zone, now), reason == null, reason,
                b.getScheduledStart().minus(policy.earlyCheckInAllowance()), deadline, open, overstayer,
                outstanding);
    }

    // ============================================================ check-in

    /** Checks a customer in; reassigns if an overstayer blocks the slot (BR-16, BR-17, BR-18, BR-26). */
    @Transactional
    public OperationResult checkIn(Long adminId, String reference) {
        Locked locked = lock(reference);
        Booking b = locked.booking();
        Instant now = Instant.now(clock);
        requireConfirmed(b);

        OperationResult rejected = applyLazyRules(b, now);
        if (rejected != null) {
            return rejected;
        }
        requireOpen(now);

        ParkingSlot slot = b.getSlot();
        boolean early = now.isBefore(b.getScheduledStart());
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("reference", b.getBookingReference());
        details.put("early", early);
        if (bookingRepository.existsOverstayerOnSlot(slot.getId(), b.getId(), now)) {
            ParkingSlot newSlot;
            try {
                newSlot = allocationService.allocate(b.getVehicle().getVehicleType(),
                        new BookingInterval(now, b.getScheduledEnd()), now, locked.slots());
            } catch (SlotUnavailableException e) {
                throw new SlotUnavailableException("The assigned slot is occupied by an overstaying vehicle and "
                        + "no other compatible slot is free. An admin may start a reassignment wait.");
            }
            b.reassignTo(newSlot); // price and scheduled times are immutable columns
            Map<String, Object> change = new LinkedHashMap<>();
            change.put("reference", b.getBookingReference());
            change.put("oldSlotId", slot.getId());
            change.put("newSlotId", newSlot.getId());
            change.put("reason", "OVERSTAY");
            auditService.recordUserAction(adminId, AuditService.BOOKING_REASSIGNED, AuditService.ENTITY_BOOKING,
                    b.getId(), change);
            details.put("reassignedFromSlotId", slot.getId());
        } else if (early && (bookingRepository.existsOccupancyConflictForSlot(slot.getId(), now,
                b.getScheduledStart(), now)
                || blockRepository.existsActiveOverlapping(slot.getId(), now, b.getScheduledStart()))) {
            throw new InvalidStateTransitionException(
                    "The assigned slot is not free yet. The customer must wait until the scheduled start.");
        }
        b.checkIn(now);
        bookingRepository.saveAndFlush(b);
        details.put("slotId", b.getSlot().getId());
        auditService.recordUserAction(adminId, AuditService.CHECK_IN, AuditService.ENTITY_BOOKING, b.getId(),
                details);
        return OperationResult.ok(mapper.toAdminResponse(b, facilityService.getZoneId(), now));
    }

    // ========================================================= wait (BR-26)

    /**
     * Starts the single reassignment wait. Allowed only if an overstayer really blocks the
     * assigned slot and no other compatible slot is free now. Cannot be restarted or extended.
     */
    @Transactional
    public OperationResult startReassignmentWait(Long adminId, String reference) {
        Locked locked = lock(reference);
        Booking b = locked.booking();
        Instant now = Instant.now(clock);
        requireConfirmed(b);
        if (b.getReassignmentWaitUntil() != null) {
            throw new InvalidStateTransitionException("A reassignment wait was already used for this booking.");
        }
        OperationResult rejected = applyLazyRules(b, now); // may turn a late booking into NO_SHOW
        if (rejected != null) {
            return rejected;
        }
        requireOpen(now);
        if (!bookingRepository.existsOverstayerOnSlot(b.getSlot().getId(), b.getId(), now)) {
            throw new InvalidStateTransitionException("No overstaying vehicle blocks this booking's slot.");
        }
        if (allocationService.isAnyAvailable(b.getVehicle().getVehicleType(),
                new BookingInterval(now, b.getScheduledEnd()), now)) {
            throw new InvalidStateTransitionException(
                    "A compatible slot is available; check the customer in to reassign instead.");
        }
        Instant until = now.plus(policy.reassignmentWait());
        b.startReassignmentWait(until);
        bookingRepository.saveAndFlush(b);
        auditService.recordUserAction(adminId, AuditService.REASSIGNMENT_WAIT_STARTED, AuditService.ENTITY_BOOKING,
                b.getId(), Map.of("reference", b.getBookingReference(), "waitUntil", until.toString()));
        return OperationResult.ok(mapper.toAdminResponse(b, facilityService.getZoneId(), now));
    }

    /**
     * Scheduler entry point: resolves one expired, unresolved reassignment wait exactly once
     * (BR-26). Locks the category slots, then the booking, and re-checks everything under the
     * locks, so it cannot race a lazy resolution on check-in or another sweep.
     */
    @Transactional
    public WaitOutcome resolveExpiredWait(Long bookingId) {
        VehicleType category = bookingRepository.findVehicleTypeById(bookingId).orElse(null);
        if (category == null) {
            return WaitOutcome.NOT_DUE;
        }
        slotRepository.lockActiveByCategory(category);
        Booking b = bookingRepository.findByIdForUpdate(bookingId).orElse(null);
        Instant now = Instant.now(clock);
        if (b == null || b.getStatus() != BookingStatus.CONFIRMED || b.getReassignmentWaitUntil() == null
                || b.getReassignmentWaitUntil().isAfter(now) || b.getWaitResolvedAt() != null) {
            return WaitOutcome.NOT_DUE;
        }
        return resolveLocked(b, now, "SCHEDULER");
    }

    /**
     * Caller holds the category slot locks and the booking lock; the wait is expired and
     * unresolved. Cancels and refunds if no slot is free, otherwise marks the wait resolved.
     */
    private WaitOutcome resolveLocked(Booking b, Instant now, String trigger) {
        if (!compatibleSlotAvailable(b, now)) {
            cancellationService.cancelNoSlot(b, now);
            return WaitOutcome.CANCELLED;
        }
        b.resolveWaitWithSlot(now);
        bookingRepository.saveAndFlush(b);
        auditService.recordSystemAction(AuditService.REASSIGNMENT_WAIT_RESOLVED, AuditService.ENTITY_BOOKING,
                b.getId(), Map.of("reference", b.getBookingReference(), "outcome", "SLOT_AVAILABLE",
                        "waitUntil", b.getReassignmentWaitUntil().toString(), "trigger", trigger));
        return WaitOutcome.KEPT;
    }

    /**
     * True if the booking could be checked in now: its own slot is not held by an overstayer, or
     * another compatible slot is free for {@code [now, scheduled_end)}. If the scheduled end has
     * already passed when the wait is first resolved (e.g. the scheduler was down), no slot can
     * be offered any more, so the booking is treated as having had no slot and is refunded.
     */
    private boolean compatibleSlotAvailable(Booking b, Instant now) {
        if (!now.isBefore(b.getScheduledEnd())) {
            return false;
        }
        return !bookingRepository.existsOverstayerOnSlot(b.getSlot().getId(), b.getId(), now)
                || allocationService.isAnyAvailable(b.getVehicle().getVehicleType(),
                        new BookingInterval(now, b.getScheduledEnd()), now);
    }

    // =========================================================== check-out

    /**
     * Checks out (CHECKED_IN to COMPLETED) while the facility is open. Overstay is the number of
     * OPEN minutes in {@code [scheduled_end, now)} in the facility time zone; one fixed penalty is
     * assessed if it is positive, as a PENDING OVERSTAY payment. Never blocked by non-payment.
     */
    @Transactional
    public AdminBookingResponse checkOut(Long adminId, String reference) {
        Booking b = bookingRepository.findByReferenceForUpdate(reference.strip())
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found."));
        Instant now = Instant.now(clock);
        if (b.getStatus() != BookingStatus.CHECKED_IN) {
            throw new InvalidStateTransitionException(
                    "Only a checked-in booking can be checked out; this booking is %s.".formatted(b.getStatus()));
        }
        requireOpen(now);

        long minutes = 0;
        if (now.isAfter(b.getScheduledEnd().plus(policy.overstayGrace()))) {
            minutes = facilityService.getOperatingHours()
                    .openMinutesBetween(b.getScheduledEnd(), now, facilityService.getZoneId());
        }
        BigDecimal penalty = minutes > 0 ? policy.overstayPenalty() : BigDecimal.ZERO;
        b.checkOut(now, (int) minutes, penalty);
        bookingRepository.saveAndFlush(b);

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("reference", b.getBookingReference());
        details.put("overstayMinutes", minutes);
        if (minutes > 0) {
            Payment pending = paymentRepository.saveAndFlush(new Payment(b, PaymentType.OVERSTAY,
                    PaymentMethod.COUNTER_SIMULATED, b.getOverstayAmount(), overstayKey(b), null));
            auditService.recordUserAction(adminId, AuditService.OVERSTAY_ASSESSED, AuditService.ENTITY_BOOKING,
                    b.getId(), Map.of("reference", b.getBookingReference(), "overstayMinutes", minutes,
                            "amount", b.getOverstayAmount().toPlainString(), "paymentId", pending.getId()));
            details.put("overstayAmount", b.getOverstayAmount().toPlainString());
        }
        auditService.recordUserAction(adminId, AuditService.CHECK_OUT, AuditService.ENTITY_BOOKING, b.getId(),
                details);
        return mapper.toAdminResponse(b, facilityService.getZoneId(), now);
    }

    // ===================================================== overstay payment

    /**
     * Records counter collection of the assessed overstay penalty (BR-19). Always succeeds.
     * Naturally idempotent: the single OVERSTAY payment per booking is PENDING or SUCCESS, so a
     * repeat returns the same payment (replayed) and never collects twice.
     */
    @Transactional
    public PaymentService.PaymentAttempt collectOverstay(Long adminId, String reference) {
        Booking b = bookingRepository.findByReferenceForUpdate(reference.strip())
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found."));
        Payment payment = paymentRepository.findByIdempotencyKey(overstayKey(b))
                .orElseThrow(() -> new InvalidStateTransitionException(
                        "No overstay penalty has been assessed for this booking."));
        if (payment.getStatus() == PaymentStatus.SUCCESS) {
            return new PaymentService.PaymentAttempt(PaymentResponse.from(payment), true, false);
        }
        Instant now = Instant.now(clock);
        GatewayResult result = gateway.charge(new ChargeRequest(payment.getIdempotencyKey(),
                b.getBookingReference(), payment.getAmount(), SimulatedOutcome.SUCCESS));
        payment.collect(userRepository.getReferenceById(adminId), result.reference(), now);
        paymentRepository.saveAndFlush(payment);
        auditService.recordUserAction(adminId, AuditService.OVERSTAY_COLLECTED, AuditService.ENTITY_BOOKING,
                b.getId(), Map.of("reference", b.getBookingReference(), "paymentId", payment.getId(),
                        "amount", payment.getAmount().toPlainString()));
        return new PaymentService.PaymentAttempt(PaymentResponse.from(payment), false, false);
    }

    // ============================================================ internals

    /** Slots first, then the booking (global lock order), then the caller re-validates fresh state. */
    private Locked lock(String reference) {
        String ref = reference.strip();
        VehicleType category = bookingRepository.findVehicleTypeByReference(ref)
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found."));
        Map<Long, ParkingSlot> slots = slotRepository.lockActiveByCategory(category).stream()
                .collect(Collectors.toMap(ParkingSlot::getId, Function.identity(), (a, c) -> a,
                        LinkedHashMap::new));
        Booking booking = bookingRepository.findByReferenceForUpdate(ref)
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found."));
        return new Locked(booking, slots);
    }

    private static void requireConfirmed(Booking b) {
        if (b.getStatus() != BookingStatus.CONFIRMED) {
            throw new InvalidStateTransitionException(b.getStatus() == BookingStatus.CHECKED_IN
                    ? "This booking is already checked in."
                    : "A booking in status %s cannot be checked in.".formatted(b.getStatus()));
        }
    }

    /**
     * Applies the lazy NO_SHOW / wait-expiry rules (committed by the caller's transaction) or
     * refuses early arrivals. Returns a rejection to commit-and-report, or null if check-in may proceed.
     */
    private OperationResult applyLazyRules(Booking b, Instant now) {
        switch (window(b, now)) {
            case NO_SHOW -> {
                b.markNoShow();
                bookingRepository.saveAndFlush(b);
                auditService.recordSystemAction(AuditService.NO_SHOW_MARKED, AuditService.ENTITY_BOOKING,
                        b.getId(), Map.of("reference", b.getBookingReference(), "trigger", "CHECK_IN_ATTEMPT"));
                return OperationResult.rejected(Rejection.NO_SHOW);
            }
            case NO_SHOW_AFTER_WAIT -> {
                b.markNoShow();
                bookingRepository.saveAndFlush(b);
                auditService.recordSystemAction(AuditService.NO_SHOW_MARKED, AuditService.ENTITY_BOOKING,
                        b.getId(), noShowAfterWaitDetails(b, "CHECK_IN_ATTEMPT"));
                return OperationResult.rejected(Rejection.NO_SHOW);
            }
            case WAIT_EXPIRED -> {
                // Only reached from checkIn, which holds the category slot locks (startReassignmentWait
                // refuses bookings that already had a wait before calling this).
                if (resolveLocked(b, now, "CHECK_IN_ATTEMPT") == WaitOutcome.CANCELLED) {
                    return OperationResult.rejected(Rejection.WAIT_EXPIRED);
                }
                return applyLazyRules(b, now); // now OPEN or NO_SHOW_AFTER_WAIT
            }
            case TOO_EARLY -> throw new BookingRuleViolationException(
                    "Check-in opens %d minutes before the scheduled start."
                            .formatted(policy.earlyCheckInAllowance().toMinutes()));
            default -> {
                return null;
            }
        }
    }

    /** Audit details of a NO_SHOW that follows a wait resolved with a slot available (BR-16, BR-26). */
    static Map<String, Object> noShowAfterWaitDetails(Booking b, String trigger) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("reference", b.getBookingReference());
        details.put("trigger", trigger);
        details.put("afterReassignmentWait", true);
        details.put("waitUntil", b.getReassignmentWaitUntil().toString());
        details.put("waitResolvedAt", b.getWaitResolvedAt().toString());
        return details;
    }

    private Window window(Booking b, Instant now) {
        Instant wait = b.getReassignmentWaitUntil();
        if (wait != null) {
            if (wait.isAfter(now)) {
                return Window.OPEN;                                  // an active wait suspends BR-16
            }
            if (b.getWaitResolvedAt() == null) {
                return Window.WAIT_EXPIRED;                          // resolve first, exactly once
            }
            return now.isBefore(b.getScheduledEnd()) ? Window.OPEN : Window.NO_SHOW_AFTER_WAIT;
        }
        if (!now.isBefore(b.getScheduledStart().plus(policy.lateArrivalGrace()))) {
            return Window.NO_SHOW;
        }
        if (now.isBefore(b.getScheduledStart().minus(policy.earlyCheckInAllowance()))) {
            return Window.TOO_EARLY;
        }
        return Window.OPEN;
    }

    private boolean isOpen(Instant now) {
        OperatingHoursPolicy hours = facilityService.getOperatingHours();
        return hours.isOpenAt(now.atZone(facilityService.getZoneId()).toLocalTime());
    }

    private void requireOpen(Instant now) {
        if (!isOpen(now)) {
            throw new BookingRuleViolationException("The facility is closed.");
        }
    }
}
