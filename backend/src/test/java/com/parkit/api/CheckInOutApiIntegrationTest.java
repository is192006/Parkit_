package com.parkit.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.times;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import com.parkit.exception.ParkItException;
import com.parkit.gateway.PaymentGateway;
import com.parkit.service.BookingSweepService;
import com.parkit.service.CheckInOutService;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.ResultActions;

/**
 * Phase 7A: QR, verification, check-in (early, lazy NO_SHOW, reassignment, wait), check-out,
 * overstay and its collection, and the no-show / wait sweeps. Real PostgreSQL, controllable clock.
 * Booking used throughout: start BASE+3h (13:00 IST), end BASE+5h, 2 h, 80.00.
 */
@Import(AbstractBookingIntegrationTest.ClockTestConfig.class)
class CheckInOutApiIntegrationTest extends AbstractBookingIntegrationTest {

    private static final Duration H = Duration.ofHours(1);
    private static Duration m(long minutes) {
        return Duration.ofMinutes(minutes);
    }

    @Autowired
    private CheckInOutService checkInOutService;
    @Autowired
    private BookingSweepService sweepService;
    @MockitoSpyBean
    private PaymentGateway gateway;

    private MockHttpSession customer;
    private long customerId;
    private long car;
    private MockHttpSession admin;
    private long adminId;
    private long slot0;

    @BeforeEach
    void setUp() throws Exception {
        String email = uniqueEmail();
        register(email, PASSWORD);
        customer = login(email, PASSWORD);
        customerId = userId(email);
        car = newVehicle(customerId, "CAR");
        admin = adminSession();
        adminId = userId(ADMIN_EMAIL);
        slot0 = newSlot("CAR");
    }

    // ================================================== QR and verification

    @Test
    void qrEncodesOnlyTheReferenceAndIsOwnerOnlyAndConfirmedOnly() throws Exception {
        String hold = hold(customer, car);
        mvc.perform(get("/api/bookings/{ref}/qr", hold).session(customer)).andExpect(status().isConflict());

        String ref = pay(customer, hold);
        byte[] png = mvc.perform(get("/api/bookings/{ref}/qr", ref).session(customer))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.IMAGE_PNG))
                .andReturn().getResponse().getContentAsByteArray();
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
        int[] px = image.getRGB(0, 0, image.getWidth(), image.getHeight(), null, 0, image.getWidth());
        String decoded = new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(
                new RGBLuminanceSource(image.getWidth(), image.getHeight(), px))),
                // PURE_BARCODE: ZXing's mode for clean, generated images. The camera-oriented
                // detector misses ~0.5% of valid synthetic codes (finder-pattern false negatives).
                java.util.Map.of(com.google.zxing.DecodeHintType.PURE_BARCODE, Boolean.TRUE)).getText();
        assertThat(decoded).isEqualTo(ref); // nothing but the opaque reference

        mvc.perform(get("/api/bookings/{ref}/qr", ref).session(newCustomerSession())).andExpect(status().isNotFound());
    }

    /**
     * F0: the frontend shows the QR with a same-origin {@code <img src="/api/bookings/{ref}/qr">},
     * which sends only the session cookie (no CSRF header is needed for GET).
     */
    @Test
    void qrImageWorksWithSessionCookieOnlyAndIsNeverCachedOrPublic() throws Exception {
        String ref = confirmed();
        mvc.perform(get("/api/bookings/{ref}/qr", ref).session(customer).accept(MediaType.IMAGE_PNG, MediaType.ALL))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.IMAGE_PNG))
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")));
        mvc.perform(get("/api/bookings/{ref}/qr", ref)).andExpect(status().isUnauthorized());
        // Admins verify by reference (GET /api/admin/bookings/{ref}/verify), not by the customer image.
        mvc.perform(get("/api/bookings/{ref}/qr", ref).session(admin)).andExpect(status().isForbidden());
        mvc.perform(get("/api/bookings/{ref}/qr", "NO-SUCH-REF").session(customer)).andExpect(status().isNotFound());
    }

    @Test
    void verifyWorksForTypedOrScannedReferenceAndExplainsWhyNot() throws Exception {
        String ref = confirmed();
        verify(ref) // the QR payload is exactly this reference, so a scan and manual entry are identical
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.canCheckIn").value(false))
                .andExpect(jsonPath("$.reason").value("Check-in has not opened yet."))
                .andExpect(jsonPath("$.booking.booking.reference").value(ref));
        clock.set(instantAt(3).minus(Duration.ofMinutes(30)));
        verify(ref).andExpect(jsonPath("$.canCheckIn").value(true)).andExpect(jsonPath("$.reason").doesNotExist());
        verify("does-not-exist").andExpect(status().isNotFound());
    }

    // ============================================================== check-in

    @Test
    void checkInOnTimeThenAgainIsRejected() throws Exception {
        String ref = confirmed();
        clock.set(instantAt(3));
        checkIn(ref).andExpect(status().isOk())
                .andExpect(jsonPath("$.booking.status").value("CHECKED_IN"))
                .andExpect(jsonPath("$.booking.actualCheckIn").isNotEmpty());
        assertThat(db(ref, "actual_check_in")).isEqualTo(java.sql.Timestamp.from(instantAt(3)));
        checkIn(ref).andExpect(status().isConflict());
        assertThat(audit("CHECK_IN", ref)).isEqualTo(1);
    }

    @Test
    void earlyCheckInIsAllowedFrom30MinutesBeforeStartAtNoExtraCharge() throws Exception {
        String ref = confirmed();
        clock.set(instantAt(3).minus(Duration.ofMinutes(31)));
        checkIn(ref).andExpect(status().isUnprocessableEntity());
        clock.set(instantAt(3).minus(Duration.ofMinutes(30)));
        checkIn(ref).andExpect(status().isOk()).andExpect(jsonPath("$.booking.status").value("CHECKED_IN"));
        // Scheduled times and price never change.
        assertThat(db(ref, "scheduled_start")).isEqualTo(java.sql.Timestamp.from(instantAt(3)));
        assertThat(db(ref, "booking_amount")).isEqualTo(new java.math.BigDecimal("80.00"));
    }

    @Test
    void earlyCheckInIsRefusedWhileAnotherBookingStillOccupiesTheSlot() throws Exception {
        String ref = confirmed();
        insertBooking(slot0, "CONFIRMED", instantAt(1), instantAt(3), BASE, null, null); // ends exactly at our start
        clock.set(instantAt(3).minus(Duration.ofMinutes(20)));
        checkIn(ref).andExpect(status().isConflict());
        assertThat(statusOf(ref)).isEqualTo("CONFIRMED");
        clock.set(instantAt(3)); // from the scheduled start the slot is ours
        checkIn(ref).andExpect(status().isOk());
    }

    @Test
    void checkInIsRefusedWhenTheFacilityIsClosed() throws Exception {
        String ref = confirmed();
        setHours("13:30", "22:00");
        clock.set(instantAt(3).minus(Duration.ofMinutes(30))); // 12:30, closed
        checkIn(ref).andExpect(status().isUnprocessableEntity());
        assertThat(statusOf(ref)).isEqualTo("CONFIRMED");
    }

    @Test
    void lazyNoShowIsCommittedBeforeThe422() throws Exception {
        String ref = confirmed();
        clock.set(instantAt(3).plusSeconds(14 * 60 + 59));
        verify(ref).andExpect(jsonPath("$.canCheckIn").value(true));
        clock.set(instantAt(3).plus(Duration.ofMinutes(15)));
        checkIn(ref).andExpect(status().isUnprocessableEntity());
        assertThat(statusOf(ref)).isEqualTo("NO_SHOW");                       // visible on another connection
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM audit_logs WHERE action = 'NO_SHOW_MARKED' AND actor_type = 'SYSTEM'
                  AND entity_id = (SELECT booking_id FROM bookings WHERE booking_reference = ?)""",
                Long.class, ref)).isEqualTo(1);
        checkIn(ref).andExpect(status().isConflict());                       // NO_SHOW cannot be checked in
        assertThat(refunds(ref)).isZero();                                   // no refund for a no-show
    }

    @Test
    void noShowSweepMarksOnlyDueBookings() throws Exception {
        String ref = confirmed();
        clock.set(instantAt(3).plusSeconds(14 * 60 + 59));
        sweepService.markNoShows();                                          // the sweep is global: assert on our booking
        assertThat(statusOf(ref)).isEqualTo("CONFIRMED");
        clock.set(instantAt(3).plus(Duration.ofMinutes(15)));
        assertThat(sweepService.markNoShows()).isGreaterThanOrEqualTo(1);
        assertThat(sweepService.markNoShows()).isZero();                     // idempotent
        assertThat(statusOf(ref)).isEqualTo("NO_SHOW");
    }

    // =========================================================== reassignment

    @Test
    void overstayerBlockingTheSlotTriggersReassignmentKeepingPriceAndTimes() throws Exception {
        long slot1 = newSlot("CAR");
        String ref = confirmed();
        assertThat(db(ref, "slot_id")).isEqualTo(slot0);
        insertBooking(slot0, "CHECKED_IN", instantAt(-3), instantAt(3), BASE, instantAt(-3), null);
        clock.set(instantAt(3)); // the previous vehicle is now overstaying

        checkIn(ref).andExpect(status().isOk()).andExpect(jsonPath("$.booking.status").value("CHECKED_IN"));
        assertThat(db(ref, "slot_id")).isEqualTo(slot1);
        assertThat(db(ref, "booking_amount")).isEqualTo(new java.math.BigDecimal("80.00"));
        assertThat(db(ref, "hourly_rate_snapshot")).isEqualTo(new java.math.BigDecimal("40.00"));
        assertThat(db(ref, "scheduled_start")).isEqualTo(java.sql.Timestamp.from(instantAt(3)));
        assertThat(db(ref, "scheduled_end")).isEqualTo(java.sql.Timestamp.from(instantAt(5)));
        assertThat(jdbc.queryForObject("""
                SELECT details->>'oldSlotId' || '>' || (details->>'newSlotId') FROM audit_logs
                WHERE action = 'BOOKING_REASSIGNED' AND entity_id = (SELECT booking_id FROM bookings
                WHERE booking_reference = ?)""", String.class, ref)).isEqualTo(slot0 + ">" + slot1);
    }

    @Test
    void noFreeSlotMeansConflictThenASingleWait() throws Exception {
        String ref = confirmed();
        insertBooking(slot0, "CHECKED_IN", instantAt(-3), instantAt(3), BASE, instantAt(-3), null);
        clock.set(instantAt(3));
        checkIn(ref).andExpect(status().isConflict());
        wait(ref).andExpect(status().isOk())
                .andExpect(jsonPath("$.reassignmentWaitUntil").value(instantAt(3).plus(m(15)).toString()));
        wait(ref).andExpect(status().isConflict());                          // one wait per booking
        clock.set(instantAt(3).plus(m(5)));
        wait(ref).andExpect(status().isConflict());                          // cannot be restarted or extended
        assertThat(audit("REASSIGNMENT_WAIT_STARTED", ref)).isEqualTo(1);
    }

    @Test
    void waitRefusedWithoutOverstayerOrWhenAnotherSlotIsFree() throws Exception {
        String ref = confirmed();
        clock.set(instantAt(3));
        wait(ref).andExpect(status().isConflict());                          // nothing blocks the slot
        newSlot("CAR");
        insertBooking(slot0, "CHECKED_IN", instantAt(-3), instantAt(3), BASE, instantAt(-3), null);
        wait(ref).andExpect(status().isConflict());                          // a free slot exists: check in instead
        assertThat(db(ref, "reassignment_wait_until")).isNull();
    }

    @Test
    void activeWaitPreventsBothSchedulerAndLazyCheckInFromMarkingNoShow() throws Exception {
        String ref = confirmed();
        long overstayer = insertBooking(slot0, "CHECKED_IN", instantAt(-3), instantAt(3), BASE, instantAt(-3), null);
        clock.set(instantAt(3).plus(m(10)));
        wait(ref).andExpect(status().isOk());                                // wait until start + 25 min

        clock.set(instantAt(3).plus(m(20)));                                // past start + 15 min, wait active
        sweepService.markNoShows();                                          // scheduler
        assertThat(statusOf(ref)).isEqualTo("CONFIRMED");
        checkIn(ref).andExpect(status().isConflict());                       // lazy path: still blocked, NOT no-show
        assertThat(statusOf(ref)).isEqualTo("CONFIRMED");

        // The overstayer leaves; the retry during the wait succeeds even though the normal deadline passed.
        jdbc.update("UPDATE bookings SET booking_status = 'COMPLETED', actual_check_out = ? WHERE booking_id = ?",
                java.sql.Timestamp.from(clock.instant()), overstayer);
        checkIn(ref).andExpect(status().isOk()).andExpect(jsonPath("$.booking.status").value("CHECKED_IN"));
    }

    @Test
    void expiredWaitWithoutASlotIsCancelledLazilyAndRefundsInFull() throws Exception {
        String ref = confirmed();
        insertBooking(slot0, "CHECKED_IN", instantAt(-3), instantAt(3), BASE, instantAt(-3), null);
        clock.set(instantAt(3).plus(m(10)));
        wait(ref).andExpect(status().isOk());

        clock.set(instantAt(3).plus(m(26)));                                // wait over; overstayer still there
        checkIn(ref).andExpect(status().isUnprocessableEntity());            // lazy path resolves: no slot
        assertThat(statusOf(ref)).isEqualTo("CANCELLED");                      // committed
        assertThat(db(ref, "cancellation_reason")).isEqualTo("NO_SLOT_AFTER_OVERSTAY");
        assertThat(refunds(ref)).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                SELECT r.refund_status || '/' || COALESCE(r.initiated_by_user_id::text, 'system') FROM refunds r
                JOIN payments p ON p.payment_id = r.payment_id JOIN bookings b ON b.booking_id = p.booking_id
                WHERE b.booking_reference = ?""", String.class, ref)).isEqualTo("SUCCESS/system");
        checkIn(ref).andExpect(status().isConflict());
        sweepService.expireWaits();                                          // nothing left to do for our booking
        assertThat(refunds(ref)).isEqualTo(1);
    }

    @Test
    void schedulerCancelsAndRefundsAnExpiredWaitOnceAndNeverMarksNoShow() throws Exception {
        String ref = confirmed();
        insertBooking(slot0, "CHECKED_IN", instantAt(-3), instantAt(3), BASE, instantAt(-3), null);
        clock.set(instantAt(3).plus(m(10)));
        wait(ref).andExpect(status().isOk());
        clock.set(instantAt(3).plus(m(26)));

        sweepService.markNoShows();                                          // a booking that had a wait is never a no-show
        assertThat(statusOf(ref)).isEqualTo("CONFIRMED");
        assertThat(sweepService.expireWaits()).isGreaterThanOrEqualTo(1);
        assertThat(sweepService.expireWaits()).isZero();                     // idempotent
        assertThat(statusOf(ref)).isEqualTo("CANCELLED");
        assertThat(refunds(ref)).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM audit_logs WHERE actor_type = 'SYSTEM' AND action IN ('BOOKING_CANCELLED', 'REFUND_ISSUED')
                  AND entity_id IN (SELECT booking_id FROM bookings WHERE booking_reference = ?)""",
                Long.class, ref)).isEqualTo(1);                              // the BOOKING_CANCELLED entry (refund audit is on the refund)
    }

    // ============================================================= check-out

    @Test
    void checkOutOnTimeHasNoPenalty() throws Exception {
        String ref = checkedIn();
        clock.set(instantAt(5));
        checkOut(ref).andExpect(status().isOk())
                .andExpect(jsonPath("$.booking.status").value("COMPLETED"))
                .andExpect(jsonPath("$.booking.overstayMinutes").value(0))
                .andExpect(jsonPath("$.booking.overstayAmount").value(0.0));
        assertThat(overstayPayments(ref)).isZero();
    }

    @Test
    void checkOutRequiresCheckInAndAnOpenFacility() throws Exception {
        String ref = confirmed();
        checkOut(ref).andExpect(status().isConflict());
        clock.set(instantAt(3));
        checkIn(ref).andExpect(status().isOk());
        setHours("00:30", "01:00");
        clock.set(instantAt(5));
        checkOut(ref).andExpect(status().isUnprocessableEntity());
    }

    @Test
    void overstayIsAssessedOnceAndCollectedAtTheCounter() throws Exception {
        String ref = checkedIn();
        clock.set(instantAt(5).plus(m(90)));
        checkOut(ref).andExpect(status().isOk())
                .andExpect(jsonPath("$.booking.overstayMinutes").value(90))
                .andExpect(jsonPath("$.booking.overstayAmount").value(100.00))
                .andExpect(jsonPath("$.booking.overstayPaymentStatus").value("PENDING"));
        assertThat(overstayPayments(ref)).isEqualTo(1);
        assertThat(statusOf(ref)).isEqualTo("COMPLETED");                      // check-out was not blocked by non-payment

        // The customer sees it read-only; only an admin can collect.
        mvc.perform(get("/api/bookings/{ref}", ref).session(customer))
                .andExpect(jsonPath("$.overstayMinutes").value(90))
                .andExpect(jsonPath("$.overstayAmount").value(100.00))
                .andExpect(jsonPath("$.overstayPaymentStatus").value("PENDING"));
        mvc.perform(post("/api/admin/bookings/{ref}/overstay-payment", ref).with(csrf()).session(customer))
                .andExpect(status().isForbidden());

        long first = body(collect(ref).andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.paymentType").value("OVERSTAY"))
                .andExpect(jsonPath("$.amount").value(100.00)).andReturn()).get("paymentId").asLong();
        collect(ref).andExpect(status().isOk()).andExpect(jsonPath("$.paymentId").value(first));
        assertThat(overstayPayments(ref)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT recorded_by_user_id FROM payments WHERE payment_id = ?",
                Long.class, first)).isEqualTo(adminId);
        mvc.perform(get("/api/bookings/{ref}", ref).session(customer))
                .andExpect(jsonPath("$.overstayPaymentStatus").value("SUCCESS"));
        assertThat(audit("OVERSTAY_ASSESSED", ref)).isEqualTo(1);
        assertThat(audit("OVERSTAY_COLLECTED", ref)).isEqualTo(1);
        assertThat(audit("CHECK_OUT", ref)).isEqualTo(1);
    }

    @Test
    void collectingWithNothingAssessedIsRejected() throws Exception {
        String ref = checkedIn();
        clock.set(instantAt(5));
        checkOut(ref).andExpect(status().isOk());
        collect(ref).andExpect(status().isConflict());
    }

    @Test
    void overstayCountsOnlyOpenMinutesInTheFacilityTimeZone() throws Exception {
        String ref = checkedIn();                       // ends 15:00 IST
        setHours("08:00", "16:00");
        clock.set(instantAt(5).plus(Duration.ofHours(17).plus(m(30))));    // 08:30 next day
        checkOut(ref).andExpect(status().isOk())
                .andExpect(jsonPath("$.booking.overstayMinutes").value(90)); // 15:00-16:00 + 08:00-08:30
    }

    @Test
    void overstayInClosedHoursOnlyIsFree() throws Exception {
        String ref = checkedIn();                       // ends 15:00 IST
        setHours("08:00", "15:00");
        clock.set(instantAt(5).plus(Duration.ofHours(17)));                 // 08:00 next day: open again, 0 open minutes
        checkOut(ref).andExpect(status().isOk())
                .andExpect(jsonPath("$.booking.overstayMinutes").value(0))
                .andExpect(jsonPath("$.booking.overstayAmount").value(0.0));
        assertThat(overstayPayments(ref)).isZero();
    }

    // ============================================================= security

    @Test
    void customersCannotUseAnyAdminOperation() throws Exception {
        String ref = confirmed();
        for (String path : List.of("check-in", "reassignment-wait", "check-out", "overstay-payment")) {
            mvc.perform(post("/api/admin/bookings/{ref}/" + path, ref).with(csrf()).session(customer))
                    .andExpect(status().isForbidden());
        }
        mvc.perform(get("/api/admin/bookings/{ref}/verify", ref).session(customer)).andExpect(status().isForbidden());
    }

    // ========================================================== concurrency

    @Test
    void concurrentCheckInsOfOneBookingSucceedOnce() throws Exception {
        String ref = confirmed();
        clock.set(instantAt(3));
        List<Object> results = race(java.util.stream.IntStream.range(0, 6).<Callable<Object>>mapToObj(i -> () -> {
            try {
                return checkInOutService.checkIn(adminId, ref);
            } catch (ParkItException e) {
                return e;
            }
        }).toList());
        assertThat(results.stream().filter(r -> r instanceof CheckInOutService.OperationResult)).hasSize(1);
        assertThat(statusOf(ref)).isEqualTo("CHECKED_IN");
        assertThat(audit("CHECK_IN", ref)).isEqualTo(1);
    }

    @Test
    void concurrentReassignmentsCompeteForTheLastFreeSlot() throws Exception {
        long slot1 = newSlot("CAR");
        String ref1 = confirmed();                                           // -> slot0
        String email2 = uniqueEmail();
        register(email2, PASSWORD);
        MockHttpSession c2 = login(email2, PASSWORD);
        long v2 = newVehicle(userId(email2), "CAR");
        String ref2 = pay(c2, hold(c2, v2));                                 // -> slot1
        insertBooking(slot0, "CHECKED_IN", instantAt(-3), instantAt(3), BASE, instantAt(-3), null);
        insertBooking(slot1, "CHECKED_IN", instantAt(-3), instantAt(3), BASE, instantAt(-3), null);
        long free = newSlot("CAR");
        clock.set(instantAt(3));

        List<Object> results = race(List.of(
                () -> attempt(ref1), () -> attempt(ref2), () -> attempt(ref1), () -> attempt(ref2)));
        assertThat(results.stream().filter(r -> r instanceof CheckInOutService.OperationResult)).hasSize(1);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM bookings WHERE slot_id = ? AND booking_status = 'CHECKED_IN'",
                Long.class, free)).isEqualTo(1);
    }

    @Test
    void mixedSchedulerCheckInAndWaitRequestsNeverProduceNoShowDuringAValidWait() throws Exception {
        String ref = confirmed();
        insertBooking(slot0, "CHECKED_IN", instantAt(-3), instantAt(3), BASE, instantAt(-3), null);
        clock.set(instantAt(3).plus(m(10)));
        wait(ref).andExpect(status().isOk());
        clock.set(instantAt(3).plus(m(20)));

        List<Callable<Object>> tasks = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            tasks.add(() -> sweepService.markNoShows());
            tasks.add(() -> attempt(ref));
            tasks.add(() -> {
                try {
                    return checkInOutService.startReassignmentWait(adminId, ref);
                } catch (ParkItException e) {
                    return e;
                }
            });
        }
        race(tasks);
        assertThat(statusOf(ref)).isEqualTo("CONFIRMED");
        assertThat(db(ref, "reassignment_wait_until"))
                .isEqualTo(java.sql.Timestamp.from(instantAt(3).plus(m(25))));  // never extended
    }

    // ============================================== resolved wait (BR-26 clarification)

    @Test
    void waitResolvedWithASlotKeepsTheBookingOnceAndAllowsCheckInUntilScheduledEnd() throws Exception {
        String ref = confirmed();
        long overstayer = waitThenExpire(ref);
        leave(overstayer);                                                   // a slot is free at resolution

        sweepService.expireWaits();
        assertThat(statusOf(ref)).isEqualTo("CONFIRMED");
        assertThat(db(ref, "wait_resolved_at")).isEqualTo(java.sql.Timestamp.from(clock.instant()));
        assertThat(refunds(ref)).isZero();
        assertThat(audit("REASSIGNMENT_WAIT_RESOLVED", ref)).isEqualTo(1);
        sweepService.expireWaits();                                          // resolved exactly once
        sweepService.markNoShows();                                          // the BR-16 deadline no longer applies
        assertThat(audit("REASSIGNMENT_WAIT_RESOLVED", ref)).isEqualTo(1);
        assertThat(statusOf(ref)).isEqualTo("CONFIRMED");
        verify(ref).andExpect(jsonPath("$.canCheckIn").value(true))
                .andExpect(jsonPath("$.checkInDeadline").value(instantAt(5).toString()));

        clock.set(instantAt(5).minusSeconds(1));                             // long after the wait, before the end
        checkIn(ref).andExpect(status().isOk()).andExpect(jsonPath("$.booking.status").value("CHECKED_IN"))
                .andExpect(jsonPath("$.waitResolvedAt").isNotEmpty());
        assertThat(db(ref, "reassignment_wait_until"))
                .isEqualTo(java.sql.Timestamp.from(instantAt(3).plus(m(25))));  // never restarted or extended
    }

    @Test
    void lazyResolutionWithAFreeSlotChecksInImmediately() throws Exception {
        String ref = confirmed();
        leave(waitThenExpire(ref));
        checkIn(ref).andExpect(status().isOk()).andExpect(jsonPath("$.booking.status").value("CHECKED_IN"));
        assertThat(audit("REASSIGNMENT_WAIT_RESOLVED", ref)).isEqualTo(1);
        assertThat(refunds(ref)).isZero();
    }

    @Test
    void everyCheckInAfterResolutionRechecksAvailabilityAndNeverRestartsTheWait() throws Exception {
        String ref = confirmed();
        leave(waitThenExpire(ref));
        sweepService.expireWaits();                                          // kept: slot was free
        // Another vehicle now blocks slot0 as an overstayer and no other slot exists.
        long second = insertBooking(slot0, "CHECKED_IN", instantAt(2), instantAt(3), BASE, instantAt(2), null);
        clock.set(instantAt(3).plus(m(40)));
        checkIn(ref).andExpect(status().isConflict());                       // never checked in without a slot
        assertThat(statusOf(ref)).isEqualTo("CONFIRMED");                     // and not cancelled either
        wait(ref).andExpect(status().isConflict());                          // a second wait is refused
        sweepService.expireWaits();                                          // not re-resolved, so not refunded
        assertThat(refunds(ref)).isZero();
        long other = newSlot("CAR");                                         // a compatible slot appears
        checkIn(ref).andExpect(status().isOk());
        assertThat(db(ref, "slot_id")).isEqualTo(other);
        assertThat(second).isPositive();
    }

    @Test
    void notCheckedInByScheduledEndBecomesNoShowWithoutRefund() throws Exception {
        String ref = confirmed();
        leave(waitThenExpire(ref));
        sweepService.expireWaits();

        clock.set(instantAt(5).minusSeconds(1));
        sweepService.markNoShowsAfterResolvedWait();
        assertThat(statusOf(ref)).isEqualTo("CONFIRMED");
        clock.set(instantAt(5));
        assertThat(sweepService.markNoShowsAfterResolvedWait()).isGreaterThanOrEqualTo(1);
        assertThat(sweepService.markNoShowsAfterResolvedWait()).isZero();    // idempotent
        assertThat(statusOf(ref)).isEqualTo("NO_SHOW");
        assertThat(db(ref, "cancellation_reason")).isNull();
        assertThat(refunds(ref)).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT actor_type || '/' || (details->>'afterReassignmentWait') || '/' || (details->>'trigger')
                  FROM audit_logs WHERE action = 'NO_SHOW_MARKED'
                   AND entity_id = (SELECT booking_id FROM bookings WHERE booking_reference = ?)""",
                String.class, ref)).isEqualTo("SYSTEM/true/SCHEDULER");
        checkIn(ref).andExpect(status().isConflict());
    }

    @Test
    void lazyCheckInAtScheduledEndAfterResolvedWaitCommitsNoShow() throws Exception {
        String ref = confirmed();
        leave(waitThenExpire(ref));
        sweepService.expireWaits();
        clock.set(instantAt(5));
        checkIn(ref).andExpect(status().isUnprocessableEntity());
        assertThat(statusOf(ref)).isEqualTo("NO_SHOW");
        assertThat(refunds(ref)).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT details->>'afterReassignmentWait' || '/' || (details->>'trigger') FROM audit_logs
                 WHERE action = 'NO_SHOW_MARKED'
                   AND entity_id = (SELECT booking_id FROM bookings WHERE booking_reference = ?)""",
                String.class, ref)).isEqualTo("true/CHECK_IN_ATTEMPT");
    }

    @Test
    void waitFirstResolvedAfterScheduledEndIsRefundedNotNoShow() throws Exception {
        String ref = confirmed();
        leave(waitThenExpire(ref));
        clock.set(instantAt(5).plus(m(10)));                                 // scheduler was down until after the end
        sweepService.markNoShows();
        sweepService.markNoShowsAfterResolvedWait();
        assertThat(statusOf(ref)).isEqualTo("CONFIRMED");                     // unresolved: never NO_SHOW
        sweepService.expireWaits();
        assertThat(statusOf(ref)).isEqualTo("CANCELLED");
        assertThat(db(ref, "cancellation_reason")).isEqualTo("NO_SLOT_AFTER_OVERSTAY");
        assertThat(refunds(ref)).isEqualTo(1);
    }

    @Test
    void concurrentSchedulerAndLazyResolutionWithoutASlotCancelAndRefundOnce() throws Exception {
        String ref = confirmed();
        waitThenExpire(ref);                                                 // overstayer stays: no slot
        long id = bookingId(ref);
        List<Callable<Object>> tasks = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            tasks.add(() -> checkInOutService.resolveExpiredWait(id));
            tasks.add(() -> attempt(ref));
        }
        List<Object> results = race(tasks);
        assertThat(results.stream().filter(r -> r == CheckInOutService.WaitOutcome.CANCELLED
                || (r instanceof CheckInOutService.OperationResult o
                    && o.rejection() == CheckInOutService.Rejection.WAIT_EXPIRED))).hasSize(1);
        assertThat(statusOf(ref)).isEqualTo("CANCELLED");
        assertThat(refunds(ref)).isEqualTo(1);
        assertThat(audit("BOOKING_CANCELLED", ref)).isEqualTo(1);
    }

    @Test
    void concurrentSchedulerAndLazyResolutionWithASlotResolveOnceAndCheckInOnce() throws Exception {
        String ref = confirmed();
        leave(waitThenExpire(ref));
        long id = bookingId(ref);
        List<Callable<Object>> tasks = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            tasks.add(() -> checkInOutService.resolveExpiredWait(id));
            tasks.add(() -> attempt(ref));
        }
        race(tasks);
        assertThat(statusOf(ref)).isEqualTo("CHECKED_IN");
        assertThat(audit("REASSIGNMENT_WAIT_RESOLVED", ref)).isEqualTo(1);
        assertThat(audit("CHECK_IN", ref)).isEqualTo(1);
        assertThat(refunds(ref)).isZero();
    }

    @Test
    void concurrentEndOfBookingSweepAndCheckInApplyNoShowOnce() throws Exception {
        String ref = confirmed();
        leave(waitThenExpire(ref));
        sweepService.expireWaits();
        clock.set(instantAt(5));
        List<Callable<Object>> tasks = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            tasks.add(() -> sweepService.markNoShowsAfterResolvedWait());
            tasks.add(() -> attempt(ref));
        }
        race(tasks);
        assertThat(statusOf(ref)).isEqualTo("NO_SHOW");
        assertThat(audit("NO_SHOW_MARKED", ref)).isEqualTo(1);
        assertThat(refunds(ref)).isZero();
    }

    @Test
    void sixConcurrentOverstayCollectionsCollectExactlyOnce() throws Exception {
        String ref = checkedIn();
        clock.set(instantAt(5).plus(m(90)));
        checkOut(ref).andExpect(status().isOk());
        org.mockito.Mockito.clearInvocations(gateway);

        List<Object> statuses = race(java.util.stream.IntStream.range(0, 6).<Callable<Object>>mapToObj(i ->
                () -> collect(ref).andReturn().getResponse().getStatus()).toList());
        assertThat(statuses).filteredOn(s -> s.equals(201)).hasSize(1);
        assertThat(statuses).filteredOn(s -> s.equals(200)).hasSize(5);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM payments p JOIN bookings b ON b.booking_id = p.booking_id
                 WHERE b.booking_reference = ? AND p.payment_type = 'OVERSTAY' AND p.payment_status = 'SUCCESS'""",
                Long.class, ref)).isEqualTo(1);
        assertThat(overstayPayments(ref)).isEqualTo(1);
        assertThat(audit("OVERSTAY_COLLECTED", ref)).isEqualTo(1);
        String key = "OV:" + bookingId(ref);
        org.mockito.Mockito.verify(gateway, times(1)).charge(argThat(r -> r.idempotencyKey().equals(key)));
    }

    @Test
    void concurrentCheckOutsCompleteOnceAndAssessTheOverstayOnce() throws Exception {
        String ref = checkedIn();
        clock.set(instantAt(5).plus(m(90)));
        List<Object> statuses = race(java.util.stream.IntStream.range(0, 4).<Callable<Object>>mapToObj(i ->
                () -> checkOut(ref).andReturn().getResponse().getStatus()).toList());
        assertThat(statuses).filteredOn(s -> s.equals(200)).hasSize(1);
        assertThat(statuses).filteredOn(s -> !s.equals(200)).containsOnly(409);
        assertThat(db(ref, "booking_status")).isEqualTo("COMPLETED");
        assertThat(overstayPayments(ref)).isEqualTo(1);
    }

    @Test
    void concurrentReassignmentWaitStartsBeginExactlyOneWait() throws Exception {
        String ref = confirmed();
        insertBooking(slot0, "CHECKED_IN", instantAt(-3), instantAt(3), BASE, instantAt(-3), null);
        clock.set(instantAt(3));
        List<Object> statuses = race(java.util.stream.IntStream.range(0, 4).<Callable<Object>>mapToObj(i ->
                () -> wait(ref).andReturn().getResponse().getStatus()).toList());
        assertThat(statuses).filteredOn(s -> s.equals(200)).hasSize(1);
        assertThat(statuses).filteredOn(s -> !s.equals(200)).containsOnly(409);
        assertThat(audit("REASSIGNMENT_WAIT_STARTED", ref)).isEqualTo(1);
    }

    // ============================================================= helpers

    /** Overstayer on slot0, wait started at start + 10 min (until + 25 min), clock moved to + 26 min. */
    private long waitThenExpire(String ref) throws Exception {
        long overstayer = insertBooking(slot0, "CHECKED_IN", instantAt(-3), instantAt(3), BASE, instantAt(-3), null);
        clock.set(instantAt(3).plus(m(10)));
        wait(ref).andExpect(status().isOk());
        clock.set(instantAt(3).plus(m(26)));
        return overstayer;
    }

    private void leave(long overstayer) {
        jdbc.update("UPDATE bookings SET booking_status = 'COMPLETED', actual_check_out = ? WHERE booking_id = ?",
                java.sql.Timestamp.from(clock.instant()), overstayer);
    }

    private long bookingId(String ref) {
        return ((Number) db(ref, "booking_id")).longValue();
    }

    private Object attempt(String ref) {
        try {
            return checkInOutService.checkIn(adminId, ref);
        } catch (ParkItException e) {
            return e;
        }
    }

    private String hold(MockHttpSession session, long vehicle) throws Exception {
        return body(mvc.perform(post("/api/bookings").with(csrf()).session(session)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"vehicleId\":%d,\"startTime\":\"%s\",\"endTime\":\"%s\"}".formatted(vehicle, at(3), at(5))))
                .andExpect(status().isCreated()).andReturn()).get("reference").asText();
    }

    private String pay(MockHttpSession session, String ref) throws Exception {
        mvc.perform(post("/api/bookings/{ref}/payments", ref).with(csrf()).session(session)
                .header("Idempotency-Key", "k-" + ref.substring(0, 12))).andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("SUCCESS"));
        return ref;
    }

    private String confirmed() throws Exception {
        return pay(customer, hold(customer, car));
    }

    private String checkedIn() throws Exception {
        String ref = confirmed();
        clock.set(instantAt(3));
        checkIn(ref).andExpect(status().isOk());
        return ref;
    }

    private ResultActions verify(String ref) throws Exception {
        return mvc.perform(get("/api/admin/bookings/{ref}/verify", ref).session(admin));
    }

    private ResultActions checkIn(String ref) throws Exception {
        return mvc.perform(post("/api/admin/bookings/{ref}/check-in", ref).with(csrf()).session(admin));
    }

    private ResultActions wait(String ref) throws Exception {
        return mvc.perform(post("/api/admin/bookings/{ref}/reassignment-wait", ref).with(csrf()).session(admin));
    }

    private ResultActions checkOut(String ref) throws Exception {
        return mvc.perform(post("/api/admin/bookings/{ref}/check-out", ref).with(csrf()).session(admin));
    }

    private ResultActions collect(String ref) throws Exception {
        return mvc.perform(post("/api/admin/bookings/{ref}/overstay-payment", ref).with(csrf()).session(admin));
    }

    private void setHours(String open, String close) {
        jdbc.update("""
                UPDATE facility_settings SET open_24_hours = FALSE, opening_time = ?::time, closing_time = ?::time
                WHERE setting_id = 1""", open, close);
    }

    private Object db(String ref, String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM bookings WHERE booking_reference = ?", Object.class, ref);
    }

    private String statusOf(String ref) {
        return (String) db(ref, "booking_status");
    }

    private long refunds(String ref) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM refunds r JOIN payments p ON p.payment_id = r.payment_id
                JOIN bookings b ON b.booking_id = p.booking_id WHERE b.booking_reference = ?""", Long.class, ref);
    }

    private long overstayPayments(String ref) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM payments p JOIN bookings b ON b.booking_id = p.booking_id
                WHERE b.booking_reference = ? AND p.payment_type = 'OVERSTAY'""", Long.class, ref);
    }

    private long audit(String action, String ref) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM audit_logs WHERE action = ? AND entity_type = 'BOOKING'
                  AND entity_id = (SELECT booking_id FROM bookings WHERE booking_reference = ?)""",
                Long.class, action, ref);
    }

    private static List<Object> race(List<Callable<Object>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        try {
            CountDownLatch ready = new CountDownLatch(tasks.size());
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Object>> futures = new ArrayList<>();
            for (Callable<Object> task : tasks) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return task.call();
                }));
            }
            ready.await();
            go.countDown();
            List<Object> results = new ArrayList<>();
            for (Future<Object> f : futures) {
                results.add(f.get());
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
