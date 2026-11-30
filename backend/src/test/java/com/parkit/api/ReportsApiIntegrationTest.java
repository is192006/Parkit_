package com.parkit.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.ResultActions;

/**
 * Phase 7B: occupancy, revenue, dashboard and audit log viewer. Real PostgreSQL, controllable clock.
 *
 * <p>The test database is shared by all test classes, so: leftover CHECKED_IN bookings are completed
 * before each test (occupancy is global); money and dashboard tests run on a random far-future
 * facility-local day that no other test uses, derived deterministically from the test method name
 * (reproducible across runs; the day is part of every failing assertion's data); current-position totals (pending overstay, failed
 * refunds) are asserted as deltas; audit tests use a unique entity type.
 */
@Import(AbstractBookingIntegrationTest.ClockTestConfig.class)
class ReportsApiIntegrationTest extends AbstractBookingIntegrationTest {

    private MockHttpSession admin;
    private long adminId;
    private String testName;

    @BeforeEach
    void setUp(TestInfo info) throws Exception {
        testName = info.getTestMethod().orElseThrow().getName();
        admin = adminSession();
        adminId = userId(ADMIN_EMAIL);
        jdbc.update("""
                UPDATE bookings SET booking_status = 'COMPLETED',
                       actual_check_out = GREATEST(actual_check_in, scheduled_end)
                 WHERE booking_status = 'CHECKED_IN'""");
    }

    // ============================================================ occupancy

    @Test
    void occupancyCountsCheckedInAgainstOperationalCapacity() throws Exception {
        long free = newSlot("CAR");
        long occupied = newSlot("CAR");
        long blockedNow = newSlot("CAR");
        long cancelledBlock = newSlot("CAR");
        long futureBlock = newSlot("CAR");
        long inactive = newSlot("CAR");
        jdbc.update("UPDATE parking_slots SET operational_status = 'INACTIVE' WHERE slot_id = ?", inactive);
        block(blockedNow, instantAt(-1), instantAt(2), false);               // under maintenance now
        block(cancelledBlock, instantAt(-1), instantAt(2), true);            // cancelled: still capacity
        block(futureBlock, instantAt(3), instantAt(5), false);               // not started: still capacity
        insertBooking(occupied, "CHECKED_IN", instantAt(-1), instantAt(2), BASE, instantAt(-1), null);
        insertBooking(free, "CONFIRMED", instantAt(3), instantAt(5), BASE, null, null); // future: not occupancy

        JsonNode car = category(occupancy(), "CAR");
        assertThat(car.get("operationalCapacity").asLong()).isEqualTo(4);  // free, occupied, cancelledBlock, futureBlock
        assertThat(car.get("blockedSlots").asLong()).isEqualTo(1);
        assertThat(car.get("occupied").asLong()).isEqualTo(1);
        assertThat(car.get("occupancyPercent").decimalValue()).isEqualByComparingTo("25.0");
        JsonNode bike = category(occupancy(), "BIKE");
        assertThat(bike.get("operationalCapacity").asLong()).isZero();
        assertThat(bike.get("occupancyPercent").isNull()).isTrue();          // capacity 0: no percentage
    }

    @Test
    void occupiedBlockedOrInactiveSlotsAreFlaggedAndOccupancyMayExceed100() throws Exception {
        long active = newSlot("CAR");
        long blocked = newSlot("CAR");
        long inactive = newSlot("CAR");
        String r1 = ref(insertBooking(active, "CHECKED_IN", instantAt(-1), instantAt(2), BASE, instantAt(-1), null));
        String r2 = ref(insertBooking(blocked, "CHECKED_IN", instantAt(-1), instantAt(2), BASE, instantAt(-1), null));
        String r3 = ref(insertBooking(inactive, "CHECKED_IN", instantAt(-1), instantAt(2), BASE, instantAt(-1), null));
        block(blocked, instantAt(-1), instantAt(2), false);
        jdbc.update("UPDATE parking_slots SET operational_status = 'INACTIVE' WHERE slot_id = ?", inactive);

        JsonNode report = occupancy();
        JsonNode car = category(report, "CAR");
        assertThat(car.get("occupied").asLong()).isEqualTo(3);
        assertThat(car.get("operationalCapacity").asLong()).isEqualTo(1);
        assertThat(car.get("occupancyPercent").decimalValue()).isEqualByComparingTo("300.0");
        assertThat(slotFlag(report, r1)).isFalse();
        assertThat(slotFlag(report, r2)).isTrue();
        assertThat(slotFlag(report, r3)).isTrue();
        assertThat(report.get("total").get("occupied").asLong()).isEqualTo(3);
    }

    @Test
    void overstayerAppearsOnlyFromItsScheduledEnd() throws Exception {
        long slot = newSlot("CAR");
        String ref = ref(insertBooking(slot, "CHECKED_IN", instantAt(-1), instantAt(2), BASE, instantAt(-1), null));
        clock.set(instantAt(2).minusSeconds(1));
        assertThat(overstayer(occupancy(), ref)).isNull();
        clock.set(instantAt(2).plus(Duration.ofMinutes(30)));
        JsonNode o = overstayer(occupancy(), ref);
        assertThat(o).isNotNull();
        assertThat(o.get("elapsedMinutesOverdue").asLong()).isEqualTo(30);
        assertThat(o.get("slotId").asLong()).isEqualTo(slot);
        assertThat(o.get("registrationNumber").asText()).isNotBlank();
    }

    // ============================================================== revenue

    @Test
    void revenueCountsSuccessfulPaymentsAndRefundsInTheirOwnPeriods() throws Exception {
        LocalDate d = farDay();
        long booking1 = payment("BOOKING", "SUCCESS", "80.00", at(d, 10), at(d, 10));
        payment("OVERSTAY", "SUCCESS", "100.00", at(d, 11), at(d, 11));
        payment("BOOKING", "PENDING", "40.00", at(d, 12), null);             // never revenue
        payment("BOOKING", "FAILED", "60.00", at(d, 13), at(d, 13));          // never revenue
        refund(booking1, "SUCCESS", "80.00", at(d.plusDays(1), 9));         // refund completes the next day

        revenue(d, d).andExpect(status().isOk())
                .andExpect(jsonPath("$.bookingPayments.count").value(1))
                .andExpect(jsonPath("$.bookingPayments.amount").value(80.00))
                .andExpect(jsonPath("$.overstayPayments.amount").value(100.00))
                .andExpect(jsonPath("$.refunds.count").value(0))
                .andExpect(jsonPath("$.netRevenue").value(180.00))
                .andExpect(jsonPath("$.pendingPayments.count").value(1))
                .andExpect(jsonPath("$.pendingPayments.amount").value(40.00))
                .andExpect(jsonPath("$.failedPayments.count").value(1))
                .andExpect(jsonPath("$.failedPayments.amount").value(60.00));
        revenue(d.plusDays(1), d.plusDays(1))                                // the later period carries the refund
                .andExpect(jsonPath("$.refunds.amount").value(80.00))
                .andExpect(jsonPath("$.netRevenue").value(-80.00));
        revenue(d, d.plusDays(1)).andExpect(jsonPath("$.netRevenue").value(100.00));
    }

    @Test
    void facilityLocalDayBoundariesDecideThePeriod() throws Exception {
        LocalDate d = farDay();
        payment("BOOKING", "SUCCESS", "10.00", at(d, 23, 59), at(d, 23, 59));
        payment("BOOKING", "SUCCESS", "20.00", at(d.plusDays(1), 0), at(d.plusDays(1), 0));
        revenue(d, d).andExpect(jsonPath("$.bookingPayments.amount").value(10.00));
        revenue(d.plusDays(1), d.plusDays(1)).andExpect(jsonPath("$.bookingPayments.amount").value(20.00));
    }

    @Test
    void retriedRefundCountsOnceAndRepeatedFailuresAreOneOutstandingRefund() throws Exception {
        LocalDate d = farDay();
        BigDecimal outstandingBefore = outstandingRefundAmount();
        long retried = payment("BOOKING", "SUCCESS", "50.00", at(d, 9), at(d, 9));
        refund(retried, "FAILED", "50.00", at(d, 10));
        refund(retried, "SUCCESS", "50.00", at(d, 11));                      // admin retry succeeded
        long stuck = payment("BOOKING", "SUCCESS", "70.00", at(d, 9), at(d, 9));
        refund(stuck, "FAILED", "70.00", at(d, 10));
        refund(stuck, "FAILED", "70.00", at(d, 12));                         // two failed attempts, one payment

        revenue(d, d).andExpect(jsonPath("$.refunds.count").value(1))
                .andExpect(jsonPath("$.refunds.amount").value(50.00))
                .andExpect(jsonPath("$.netRevenue").value(70.00));
        assertThat(outstandingRefundAmount().subtract(outstandingBefore)).isEqualByComparingTo("70.00");
        // Current position, independent of the selected range.
        assertThat(body(revenue(d.minusDays(30), d.minusDays(30)).andReturn())
                .get("outstandingFailedRefunds").get("amount").decimalValue())
                .isEqualByComparingTo(outstandingRefundAmount());
    }

    @Test
    void expiredHoldContributesNothingAndNetReconcilesWithIndependentSql() throws Exception {
        LocalDate d = farDay();
        long slot = newSlot("CAR");
        insertBooking(slot, "PAYMENT_EXPIRED", at(d, 14), at(d, 16), null, null, at(d, 9));
        payment("BOOKING", "SUCCESS", "80.00", at(d, 9), at(d, 9));
        long p = payment("OVERSTAY", "SUCCESS", "100.00", at(d.plusDays(2), 9), at(d.plusDays(2), 9));
        refund(p, "SUCCESS", "100.00", at(d.plusDays(3), 9));

        LocalDate to = d.plusDays(3);
        BigDecimal net = body(revenue(d, to).andReturn()).get("netRevenue").decimalValue();
        Instant start = d.atStartOfDay(IST).toInstant();
        Instant end = to.plusDays(1).atStartOfDay(IST).toInstant();
        BigDecimal independent = jdbc.queryForObject("""
                SELECT (SELECT COALESCE(SUM(amount), 0) FROM payments WHERE payment_status = 'SUCCESS'
                          AND completed_at >= ? AND completed_at < ?)
                     - (SELECT COALESCE(SUM(amount), 0) FROM refunds WHERE refund_status = 'SUCCESS'
                          AND completed_at >= ? AND completed_at < ?)""", BigDecimal.class,
                ts(start), ts(end), ts(start), ts(end));
        assertThat(net).isEqualByComparingTo(independent).isEqualByComparingTo("80.00");
    }

    @Test
    void revenueRangeIsValidated() throws Exception {
        LocalDate d = LocalDate.of(2030, 1, 1);
        revenue(d, d.plusDays(365)).andExpect(status().isOk());
        revenue(d, d.plusDays(366)).andExpect(status().isUnprocessableEntity());
        revenue(d, d.minusDays(1)).andExpect(status().isUnprocessableEntity());
        mvc.perform(get("/api/admin/reports/revenue").param("from", "2030-01-01").session(admin))
                .andExpect(status().isBadRequest());
    }

    // ============================================================ dashboard

    @Test
    void dashboardTilesFollowTheClockNotTheScheduler() throws Exception {
        LocalDate d = farDay();
        Instant now = at(d, 10, 20);                                          // off-grid clock, on-grid bookings
        clock.set(now);
        BigDecimal overstayBefore = body(dashboard().andReturn()).get("outstandingOverstay").get("amount").decimalValue();

        insertBooking(newSlot("CAR"), "CONFIRMED", at(d, 12), at(d, 14), now, null, null);          // expected
        insertBooking(newSlot("CAR"), "CONFIRMED", at(d, 10), at(d, 12), now, null, null);           // late (deadline 10:15), not swept
        insertBooking(newSlot("CAR"), "CONFIRMED", at(d.plusDays(1), 12), at(d.plusDays(1), 14), now, null, null);
        long waiting = insertBooking(newSlot("CAR"), "CONFIRMED", at(d, 10, 15), at(d, 12), now, null, null);
        jdbc.update("UPDATE bookings SET reassignment_wait_until = ? WHERE booking_id = ?", ts(now.plus(m(5))), waiting);
        long resolved = insertBooking(newSlot("CAR"), "CONFIRMED", at(d, 9, 15), at(d, 11), now, null, null);
        jdbc.update("UPDATE bookings SET reassignment_wait_until = ?, wait_resolved_at = ? WHERE booking_id = ?",
                ts(now.minus(m(30))), ts(now.minus(m(29))), resolved);
        long overdue = insertBooking(newSlot("CAR"), "COMPLETED", at(d, 6), at(d, 8), now, at(d, 6), null);
        jdbc.update("""
                INSERT INTO payments (booking_id, payment_type, payment_method, amount, payment_status, idempotency_key)
                VALUES (?, 'OVERSTAY', 'COUNTER_SIMULATED', 100.00, 'PENDING', ?)""", overdue, key());
        insertBooking(newSlot("CAR"), "CHECKED_IN", at(d, 7), at(d, 9), now, at(d, 7), null);       // overstaying
        payment("BOOKING", "SUCCESS", "80.00", at(d, 9), at(d, 9));

        JsonNode tiles = body(dashboard().andExpect(status().isOk()).andReturn());
        assertThat(tiles.get("today").asText()).isEqualTo(d.toString());
        assertThat(tiles.get("expectedArrivalsToday").asLong()).isEqualTo(1);
        assertThat(tiles.get("activeReassignmentWaits").asLong()).isEqualTo(1);
        assertThat(tiles.get("resolvedWaitsNotCheckedIn").asLong()).isEqualTo(1);
        assertThat(tiles.get("overstayingNow").asLong()).isEqualTo(1);
        assertThat(tiles.get("occupancy").get("occupied").asLong()).isEqualTo(1);
        assertThat(tiles.get("outstandingOverstay").get("amount").decimalValue().subtract(overstayBefore))
                .isEqualByComparingTo("100.00");
        BigDecimal todayNet = body(revenue(d, d).andReturn()).get("netRevenue").decimalValue();
        assertThat(tiles.get("netRevenueToday").decimalValue()).isEqualByComparingTo(todayNet)
                .isEqualByComparingTo("80.00");
        assertThat(tiles.get("failedRefundsAwaitingRetry").get("amount").decimalValue())
                .isEqualByComparingTo(outstandingRefundAmount());
    }

    // ============================================================ audit log

    @Test
    void auditFiltersWorkAloneAndCombined() throws Exception {
        String type = uniqueType();
        Instant t = BASE;
        long a = audit("USER", adminId, "ALPHA", type, 1L, t, "{\"k\":\"a\"}");
        long b = audit("SYSTEM", null, "BETA", type, 2L, t.plusSeconds(60), null);
        long c = audit("USER", adminId, "BETA", type, 1L, t.plus(Duration.ofDays(3)), null);

        assertThat(audits("entityType", type)).containsExactly(c, b, a);
        assertThat(audits("entityType", type, "actorType", "SYSTEM")).containsExactly(b);
        assertThat(audits("entityType", type, "actorUserId", String.valueOf(adminId))).containsExactly(c, a);
        assertThat(audits("entityType", type, "entityId", "1")).containsExactly(c, a);
        assertThat(audits("entityType", type, "action", "BETA")).containsExactly(c, b);
        assertThat(audits("entityType", type, "action", "BETA", "entityId", "1")).containsExactly(c);
        String day = LocalDate.ofInstant(t, IST).toString();
        assertThat(audits("entityType", type, "from", day, "to", day)).containsExactly(b, a);
        assertThat(audits("entityType", type, "from", LocalDate.ofInstant(t, IST).plusDays(1).toString()))
                .containsExactly(c);
    }

    @Test
    void auditIsNewestFirstWithIdTieBreakAndIgnoresClientSort() throws Exception {
        String type = uniqueType();
        long first = audit("SYSTEM", null, "X", type, null, BASE, null);
        long second = audit("SYSTEM", null, "X", type, null, BASE, null);    // same instant: higher id first
        long older = audit("SYSTEM", null, "X", type, null, BASE.minusSeconds(1), null);
        assertThat(audits("entityType", type)).containsExactly(second, first, older);
        assertThat(audits("entityType", type, "sort", "createdAt,asc")).containsExactly(second, first, older);
    }

    @Test
    void auditPagingAndSizeCap() throws Exception {
        String type = uniqueType();
        for (int i = 0; i < 3; i++) {
            audit("SYSTEM", null, "P", type, (long) i, BASE.plusSeconds(i), null);
        }
        JsonNode page0 = auditPage("entityType", type, "size", "2");
        assertThat(page0.get("content")).hasSize(2);
        assertThat(page0.get("totalElements").asLong()).isEqualTo(3);
        assertThat(page0.get("totalPages").asInt()).isEqualTo(2);
        assertThat(auditPage("entityType", type, "size", "2", "page", "1").get("content")).hasSize(1);
        assertThat(auditPage("entityType", type, "size", "500").get("size").asInt()).isEqualTo(100);
        auditRequest("size", "0").andExpect(status().isBadRequest());
        auditRequest("page", "-1").andExpect(status().isBadRequest());
    }

    @Test
    void auditEntriesKeepDetailsAndSystemEntriesHaveNoActor() throws Exception {
        String type = uniqueType();
        audit("USER", adminId, "D", type, 7L, BASE, "{\"reference\":\"R1\",\"nested\":{\"n\":2},\"list\":[1,2]}");
        audit("SYSTEM", null, "S", type, 7L, BASE.minusSeconds(5), null);
        JsonNode content = auditPage("entityType", type).get("content");
        JsonNode user = content.get(0);
        assertThat(user.get("actorUserId").asLong()).isEqualTo(adminId);
        assertThat(user.get("actorEmail").asText()).isEqualTo(ADMIN_EMAIL);
        assertThat(user.get("details").get("nested").get("n").asInt()).isEqualTo(2);
        assertThat(user.get("details").get("list")).hasSize(2);
        JsonNode system = content.get(1);
        assertThat(system.get("actorType").asText()).isEqualTo("SYSTEM");
        assertThat(system.get("actorUserId").isNull()).isTrue();
        assertThat(system.get("actorName").isNull()).isTrue();
    }

    @Test
    void oneSidedAuditRangesAreOpenEndedAndNotLimitedTo366Days() throws Exception {
        String type = uniqueType();
        long early = audit("SYSTEM", null, "O", type, null, BASE, null);
        long middle = audit("SYSTEM", null, "O", type, null, BASE.plus(Duration.ofDays(3)), null);
        long late = audit("SYSTEM", null, "O", type, null, BASE.plus(Duration.ofDays(800)), null);
        String middleDay = LocalDate.ofInstant(BASE.plus(Duration.ofDays(3)), IST).toString();
        String longAgo = LocalDate.ofInstant(BASE, IST).minusYears(5).toString();

        assertThat(audits("entityType", type, "from", middleDay)).containsExactly(late, middle);  // spans > 366 days
        assertThat(audits("entityType", type, "to", middleDay)).containsExactly(middle, early);
        assertThat(audits("entityType", type, "from", longAgo)).containsExactly(late, middle, early);
        assertThat(audits("entityType", type, "to", LocalDate.ofInstant(BASE, IST).plusYears(5).toString()))
                .containsExactly(late, middle, early);
    }

    @Test
    void auditRangeIsValidated() throws Exception {
        auditRequest("from", "2030-01-01", "to", "2031-01-02").andExpect(status().isUnprocessableEntity());
        auditRequest("from", "2030-01-02", "to", "2030-01-01").andExpect(status().isUnprocessableEntity());
        auditRequest("actorType", "ROBOT").andExpect(status().isBadRequest());
        auditRequest("from", "2030-01-01", "to", "2030-12-31").andExpect(status().isOk());
    }

    // ============================================================= security

    @Test
    void onlyAdminsCanReadAndTheAuditLogIsReadOnly() throws Exception {
        MockHttpSession customer = newCustomerSession();
        List<String> paths = List.of("/api/admin/reports/occupancy",
                "/api/admin/reports/revenue?from=2030-01-01&to=2030-01-02", "/api/admin/dashboard",
                "/api/admin/audit-logs");
        for (String path : paths) {
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
            mvc.perform(get(path).session(customer)).andExpect(status().isForbidden());
            mvc.perform(get(path).session(admin)).andExpect(status().isOk());
        }
        mvc.perform(post("/api/admin/audit-logs").with(csrf()).session(admin)).andExpect(status().isMethodNotAllowed());
        mvc.perform(put("/api/admin/audit-logs").with(csrf()).session(admin)).andExpect(status().isMethodNotAllowed());
        mvc.perform(delete("/api/admin/audit-logs").with(csrf()).session(admin)).andExpect(status().isMethodNotAllowed());
    }

    // ============================================================= helpers

    private static Duration m(long minutes) {
        return Duration.ofMinutes(minutes);
    }

    /**
     * A facility-local day centuries ahead, so no other test has money or bookings on it. Fixed per
     * test method (seeded by its name), so every run uses the same day and failures are reproducible.
     */
    private LocalDate farDay() {
        return LocalDate.of(2300, 1, 1).plusDays(Math.floorMod(testName.hashCode(), 100_000) * 10L);
    }

    private static Instant at(LocalDate d, int hour) {
        return at(d, hour, 0);
    }

    private static Instant at(LocalDate d, int hour, int minute) {
        return LocalDateTime.of(d, java.time.LocalTime.of(hour, minute)).atZone(IST).toInstant();
    }

    private static String key() {
        return "test-" + UUID.randomUUID();
    }

    private static String uniqueType() {
        return "T" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
    }

    /** A payment on its own (cancelled) booking, so the one-per-type unique indexes never interfere. */
    private long payment(String type, String status, String amount, Instant created, Instant completed) {
        long booking = insertBooking(newSlot("CAR"), "CANCELLED", BASE.plus(Duration.ofDays(400)),
                BASE.plus(Duration.ofDays(400)).plus(Duration.ofHours(1)), null, null, null);
        return jdbc.queryForObject("""
                INSERT INTO payments (booking_id, payment_type, payment_method, amount, payment_status,
                                      idempotency_key, created_at, completed_at)
                VALUES (?, ?, 'ONLINE_SIMULATED', ?::numeric, ?, ?, ?, ?) RETURNING payment_id""", Long.class,
                booking, type, amount, status, key(), ts(created), ts(completed));
    }

    private void refund(long paymentId, String status, String amount, Instant completed) {
        jdbc.update("""
                INSERT INTO refunds (payment_id, amount, refund_status, reason, idempotency_key, created_at, completed_at)
                VALUES (?, ?::numeric, ?, 'test', ?, ?, ?)""", paymentId, amount, status, key(), ts(completed),
                ts(completed));
    }

    private void block(long slotId, Instant start, Instant end, boolean cancelled) {
        jdbc.update("""
                INSERT INTO slot_blocks (slot_id, start_time, end_time, reason, created_by_user_id,
                                         cancelled_at, cancelled_by_user_id)
                VALUES (?, ?, ?, 'Maintenance', ?, ?, ?)""", slotId, ts(start), ts(end), adminId,
                cancelled ? ts(BASE) : null, cancelled ? adminId : null);
    }

    private long audit(String actorType, Long actor, String action, String entityType, Long entityId, Instant at,
                       String detailsJson) {
        return jdbc.queryForObject("""
                INSERT INTO audit_logs (actor_type, actor_user_id, action, entity_type, entity_id, details, created_at)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?) RETURNING log_id""", Long.class,
                actorType, actor, action, entityType, entityId, detailsJson, ts(at));
    }

    private String ref(long bookingId) {
        return jdbc.queryForObject("SELECT booking_reference FROM bookings WHERE booking_id = ?", String.class,
                bookingId);
    }

    private JsonNode occupancy() throws Exception {
        return body(mvc.perform(get("/api/admin/reports/occupancy").session(admin))
                .andExpect(status().isOk()).andReturn());
    }

    private static JsonNode category(JsonNode report, String name) {
        for (JsonNode c : report.get("categories")) {
            if (c.get("category").asText().equals(name)) {
                return c;
            }
        }
        throw new AssertionError("no category " + name);
    }

    private static Boolean slotFlag(JsonNode report, String ref) {
        for (JsonNode s : report.get("occupiedSlots")) {
            if (s.get("bookingReference").asText().equals(ref)) {
                return s.get("outsideCapacity").asBoolean();
            }
        }
        return null;
    }

    private static JsonNode overstayer(JsonNode report, String ref) {
        for (JsonNode o : report.get("overstaying")) {
            if (o.get("bookingReference").asText().equals(ref)) {
                return o;
            }
        }
        return null;
    }

    private ResultActions revenue(LocalDate from, LocalDate to) throws Exception {
        return mvc.perform(get("/api/admin/reports/revenue").param("from", from.toString())
                .param("to", to.toString()).session(admin));
    }

    private BigDecimal outstandingRefundAmount() throws Exception {
        return body(revenue(LocalDate.of(2030, 1, 1), LocalDate.of(2030, 1, 1)).andReturn())
                .get("outstandingFailedRefunds").get("amount").decimalValue();
    }

    private ResultActions dashboard() throws Exception {
        return mvc.perform(get("/api/admin/dashboard").session(admin));
    }

    private ResultActions auditRequest(String... params) throws Exception {
        var request = get("/api/admin/audit-logs").session(admin);
        for (int i = 0; i < params.length; i += 2) {
            request = request.param(params[i], params[i + 1]);
        }
        return mvc.perform(request);
    }

    private JsonNode auditPage(String... params) throws Exception {
        return body(auditRequest(params).andExpect(status().isOk()).andReturn());
    }

    private List<Long> audits(String... params) throws Exception {
        return ids(auditPage(params));
    }

    private static List<Long> ids(JsonNode page) {
        List<Long> ids = new java.util.ArrayList<>();
        page.get("content").forEach(n -> ids.add(n.get("id").asLong()));
        return ids;
    }
}
