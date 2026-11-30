package com.parkit.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;

/**
 * F4 read-only admin additions: GET /api/admin/refunds?status=FAILED (failed refunds awaiting
 * retry, one per payment) and the customerId / q filters of GET /api/admin/bookings.
 * The database is shared, so assertions are about this test's own rows.
 */
class AdminSearchApiIntegrationTest extends AbstractBookingIntegrationTest {

    private MockHttpSession admin;

    @BeforeEach
    void signIn() throws Exception {
        admin = adminSession();
    }

    // ------------------------------------------------------------------ data

    private long cancelledBooking() {
        Instant start = BASE.plus(30, ChronoUnit.DAYS);
        return insertBooking(newSlot("CAR"), "CANCELLED", start, start.plus(2, ChronoUnit.HOURS), BASE, null, null);
    }

    private long payment(long bookingId) {
        return jdbc.queryForObject("""
                INSERT INTO payments (booking_id, payment_type, payment_method, amount, payment_status, idempotency_key,
                                      transaction_reference, completed_at)
                VALUES (?, 'BOOKING', 'ONLINE_SIMULATED', 80, 'SUCCESS', ?, ?, now()) RETURNING payment_id""",
                Long.class, bookingId, UUID.randomUUID().toString(), "TX-" + UUID.randomUUID());
    }

    private long refund(long paymentId, String status) {
        return jdbc.queryForObject("""
                INSERT INTO refunds (payment_id, amount, refund_status, reason, idempotency_key, failure_reason, completed_at)
                VALUES (?, 80, ?, 'Admin cancellation', ?, ?, CASE WHEN ? = 'PENDING' THEN NULL ELSE now() END)
                RETURNING refund_id""", Long.class, paymentId, status, UUID.randomUUID().toString(),
                status.equals("FAILED") ? "Simulated gateway failure" : null, status);
    }

    private List<Long> failedRefundIds() throws Exception {
        JsonNode list = body(mvc.perform(get("/api/admin/refunds").param("status", "FAILED").session(admin))
                .andExpect(status().isOk()).andReturn());
        List<Long> ids = new ArrayList<>();
        list.forEach(r -> ids.add(r.get("refundId").asLong()));
        return ids;
    }

    private String reference(long bookingId) {
        return jdbc.queryForObject("SELECT booking_reference FROM bookings WHERE booking_id = ?", String.class, bookingId);
    }

    // ------------------------------------------------------------------ failed refunds

    @Test
    void failedRefundListShowsTheLatestFailureOfEachPaymentStillAwaitingRetry() throws Exception {
        long onlyFailed = refund(payment(cancelledBooking()), "FAILED");
        long pB = payment(cancelledBooking());
        long olderFailure = refund(pB, "FAILED");
        long retryFailedToo = refund(pB, "FAILED");
        long pC = payment(cancelledBooking());
        long failedThenSucceeded = refund(pC, "FAILED");
        refund(pC, "SUCCESS");
        long pD = payment(cancelledBooking());
        long failedThenPending = refund(pD, "FAILED");
        refund(pD, "PENDING");

        List<Long> ids = failedRefundIds();
        assertThat(ids).contains(onlyFailed, retryFailedToo)
                .doesNotContain(olderFailure, failedThenSucceeded, failedThenPending);

        // Same population as the dashboard tile: one row per payment whose refunds all FAILED.
        JsonNode dashboard = body(mvc.perform(get("/api/admin/dashboard").session(admin)).andReturn());
        assertThat(dashboard.get("failedRefundsAwaitingRetry").get("count").asLong()).isEqualTo(ids.size());

        JsonNode row = body(mvc.perform(get("/api/admin/refunds").param("status", "FAILED").session(admin)).andReturn());
        JsonNode mine = null;
        for (JsonNode r : row) {
            if (r.get("refundId").asLong() == onlyFailed) {
                mine = r;
            }
        }
        assertThat(mine).isNotNull();
        assertThat(mine.get("status").asText()).isEqualTo("FAILED");
        assertThat(mine.get("bookingReference").asText()).isNotBlank();
        assertThat(mine.get("failureReason").asText()).isEqualTo("Simulated gateway failure");

        // A successful retry removes the payment from the list.
        mvc.perform(post("/api/admin/refunds/{id}/retry", onlyFailed).session(admin).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"simulatedRefundOutcome\":\"SUCCESS\"}"))
                .andExpect(status().isCreated());
        assertThat(failedRefundIds()).doesNotContain(onlyFailed).contains(retryFailedToo);
    }

    @Test
    void failedRefundListIsAdminOnlyAndSupportsOnlyFailed() throws Exception {
        mvc.perform(get("/api/admin/refunds").param("status", "SUCCESS").session(admin)).andExpect(status().is4xxClientError());
        mvc.perform(get("/api/admin/refunds").session(admin)).andExpect(status().isBadRequest());
        mvc.perform(get("/api/admin/refunds").param("status", "NOPE").session(admin)).andExpect(status().isBadRequest());
        mvc.perform(get("/api/admin/refunds").param("status", "FAILED").session(newCustomerSession())).andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/refunds").param("status", "FAILED")).andExpect(status().isUnauthorized());
    }

    // ------------------------------------------------------------------ booking filters

    @Test
    void bookingSearchFiltersByCustomerAndByPartialReferenceOrPlate() throws Exception {
        Instant start = BASE.plus(40, ChronoUnit.DAYS);
        long b1 = insertBooking(newSlot("CAR"), "CONFIRMED", start, start.plus(2, ChronoUnit.HOURS), BASE, null, null);
        long b2 = insertBooking(newSlot("CAR"), "CONFIRMED", start, start.plus(2, ChronoUnit.HOURS), BASE, null, null);
        long customer1 = jdbc.queryForObject("SELECT user_id FROM bookings WHERE booking_id = ?", Long.class, b1);
        String plate1 = jdbc.queryForObject("""
                SELECT v.registration_number FROM bookings b JOIN vehicles v ON v.vehicle_id = b.vehicle_id
                 WHERE b.booking_id = ?""", String.class, b1);
        String ref1 = reference(b1);

        JsonNode byCustomer = search("customerId", String.valueOf(customer1));
        assertThat(byCustomer.get("totalElements").asLong()).isEqualTo(1);
        assertThat(byCustomer.get("content").get(0).get("booking").get("reference").asText()).isEqualTo(ref1);
        assertThat(byCustomer.get("content").get(0).get("customerId").asLong()).isEqualTo(customer1);

        // Partial and case-insensitive on the plate and on the reference.
        String platePart = plate1.substring(2, plate1.length() - 1).toLowerCase();
        assertThat(references(search("q", platePart))).contains(ref1).doesNotContain(reference(b2));
        assertThat(references(search("q", ref1.substring(3, 15).toLowerCase()))).containsExactly(ref1);
        assertThat(references(search("q", "  " + ref1 + "  "))).containsExactly(ref1);

        // LIKE wildcards are literal; a blank q is ignored.
        assertThat(search("q", "%").get("totalElements").asLong()).isZero();
        assertThat(search("q", "   ").get("totalElements").asLong()).isGreaterThanOrEqualTo(2);

        // Filters combine with status.
        JsonNode combined = body(mvc.perform(get("/api/admin/bookings").session(admin)
                .param("customerId", String.valueOf(customer1)).param("status", "CANCELLED")).andReturn());
        assertThat(combined.get("totalElements").asLong()).isZero();

        mvc.perform(get("/api/admin/bookings").param("q", ref1).session(newCustomerSession())).andExpect(status().isForbidden());
    }

    private JsonNode search(String param, String value) throws Exception {
        return body(mvc.perform(get("/api/admin/bookings").param(param, value).param("size", "100").session(admin))
                .andExpect(status().isOk()).andReturn());
    }

    private static List<String> references(JsonNode page) {
        List<String> refs = new ArrayList<>();
        page.get("content").forEach(r -> refs.add(r.get("booking").get("reference").asText()));
        return refs;
    }
}
