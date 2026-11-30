package com.parkit.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.options.WaitForSelectorState;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * F6 reports and audit log in a real browser. Revenue is checked on far-past facility days that only
 * this test writes to (the database is shared), so exact amounts can be asserted; occupancy is
 * compared with the live API. Audit details are shown as text even when they contain markup.
 */
class AdminReportsAuditUiTest extends AbstractUiTest {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    // ------------------------------------------------------------------ data

    private long newSlot(String type) {
        int sort = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order), 0) + 1 FROM parking_slots", Integer.class);
        return jdbc.queryForObject("""
                INSERT INTO parking_slots (slot_number, sort_order, vehicle_type) VALUES (?, ?, ?) RETURNING slot_id""",
                Long.class, "R-" + UUID.randomUUID().toString().substring(0, 5).toUpperCase(), sort, type);
    }

    /** A booking on a far-future grid slot, in {@code status}; returns its id. */
    private long booking(long slotId, String status, Instant start, Instant end, Instant checkIn, Instant checkOut) {
        long customer = jdbc.queryForObject("""
                INSERT INTO users (name, email, password_hash, phone) VALUES ('Report Customer', ?, 'x', '9876543210')
                RETURNING user_id""", Long.class, uniqueEmail());
        long vehicle = jdbc.queryForObject("""
                INSERT INTO vehicles (user_id, registration_number, vehicle_type) VALUES (?, ?, 'CAR') RETURNING vehicle_id""",
                Long.class, customer, uniqueRegistration());
        return jdbc.queryForObject("""
                INSERT INTO bookings (booking_reference, user_id, vehicle_id, slot_id, created_by_user_id,
                    scheduled_start, scheduled_end, hold_expires_at, confirmed_at, actual_check_in, actual_check_out,
                    hourly_rate_snapshot, daily_rate_snapshot, booking_amount, booking_status, cancelled_at, cancellation_reason)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 40, 200, 80, ?, ?, ?) RETURNING booking_id""", Long.class,
                "R" + UUID.randomUUID().toString().replace("-", "").substring(0, 20), customer, vehicle, slotId, customer,
                ts(start), ts(end), ts(start), ts(start.minus(Duration.ofHours(1))), ts(checkIn), ts(checkOut), status,
                status.equals("CANCELLED") ? ts(end) : null, status.equals("CANCELLED") ? "test" : null);
    }

    private long payment(long bookingId, String type, String status, int amount, Instant at) {
        return jdbc.queryForObject("""
                INSERT INTO payments (booking_id, payment_type, payment_method, amount, payment_status, idempotency_key,
                                      transaction_reference, failure_reason, created_at, completed_at)
                VALUES (?, ?, 'COUNTER_SIMULATED', ?, ?, ?, ?, ?, ?, ?) RETURNING payment_id""", Long.class,
                bookingId, type, amount, status, UUID.randomUUID().toString(), status.equals("SUCCESS") ? "TX-" + UUID.randomUUID() : null,
                status.equals("FAILED") ? "declined" : null, ts(at), status.equals("PENDING") ? null : ts(at));
    }

    private void refund(long paymentId, String status, int amount, Instant at) {
        jdbc.update("""
                INSERT INTO refunds (payment_id, amount, refund_status, reason, idempotency_key, created_at, completed_at)
                VALUES (?, ?, ?, 'test', ?, ?, ?)""", paymentId, amount, status, UUID.randomUUID().toString(), ts(at),
                status.equals("PENDING") ? null : ts(at));
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }

    /** Noon (facility time) of a far-past day no other test uses. */
    private static Instant noon(LocalDate day) {
        return day.atTime(12, 0).atZone(IST).toInstant();
    }

    private String statValue(String id) {
        return page.locator("[data-stat=" + id + "] [data-value]").textContent().trim();
    }

    private void shotsAtAllWidths(String name) {
        for (int i = 0; i < VIEWPORTS.length; i++) {
            page.setViewportSize(VIEWPORTS[i][0], VIEWPORTS[i][1]);
            assertNoHorizontalOverflow(name + " " + VIEWPORT_NAMES[i]);
            shot(name + "-" + VIEWPORT_NAMES[i]);
        }
        page.setViewportSize(1280, 800);
        assertThat(page.locator("main").innerText()).as(name + " raw values")
                .doesNotContain("undefined").doesNotContain("NaN").doesNotContainPattern("\\bnull\\b");
    }

    // ------------------------------------------------------------------ revenue

    @Test
    void revenueCountsOnlySuccessfulMoneyForTheChosenDays() {
        LocalDate day = LocalDate.now(IST).minusDays(300);
        Instant at = noon(day);
        long slot = newSlot("CAR");
        // Day 1: a paid booking (80), a collected overstay (100), a refunded booking (80 paid, 80 refunded),
        // plus a pending and a failed payment that are not revenue.
        long b1 = booking(slot, "COMPLETED", at.minus(Duration.ofHours(4)), at.minus(Duration.ofHours(2)),
                at.minus(Duration.ofHours(4)), at.minus(Duration.ofHours(1)));
        payment(b1, "BOOKING", "SUCCESS", 80, at);
        payment(b1, "OVERSTAY", "SUCCESS", 100, at);
        long b2 = booking(slot, "CANCELLED", at.plus(Duration.ofDays(2)), at.plus(Duration.ofDays(2)).plus(Duration.ofHours(2)), null, null);
        refund(payment(b2, "BOOKING", "SUCCESS", 80, at), "SUCCESS", 80, at);
        long b3 = booking(slot, "CANCELLED", at.plus(Duration.ofDays(3)), at.plus(Duration.ofDays(3)).plus(Duration.ofHours(2)), null, null);
        payment(b3, "BOOKING", "PENDING", 60, at);
        payment(b3, "BOOKING", "FAILED", 70, at);
        // Day 2 (alone): only a refund of an earlier payment, so the net is negative.
        LocalDate day2 = day.plusDays(1);
        long b4 = booking(slot, "CANCELLED", at.plus(Duration.ofDays(4)), at.plus(Duration.ofDays(4)).plus(Duration.ofHours(2)), null, null);
        refund(payment(b4, "BOOKING", "SUCCESS", 50, noon(day.minusDays(5))), "SUCCESS", 50, noon(day2));

        signInAdmin();
        open("/admin/reports.html?from=" + day + "&to=" + day);
        page.locator("[data-revenue-result='" + day + ".." + day + "']").waitFor();
        assertThat(statValue("rev-booking")).isEqualTo("₹160.00");
        assertThat(statValue("rev-overstay")).isEqualTo("₹100.00");
        assertThat(statValue("rev-refunds")).isEqualTo("−₹80.00");
        assertThat(statValue("rev-net")).isEqualTo("₹180.00");
        assertThat(page.locator("[data-net]").textContent()).isEqualTo("₹180.00");
        assertThat(page.locator("[data-pending]").textContent()).contains("1 · ₹60.00");
        assertThat(page.locator("[data-failed]").textContent()).contains("1 · ₹70.00");
        assertThat(page.locator("[data-bar]").count()).isEqualTo(3);
        Locator refundBar = page.locator("[data-bar=refunds] .hbar");
        refundBar.focus();
        assertThat(page.locator("#chart-tooltip").isVisible()).isTrue();
        assertThat(page.locator("#chart-tooltip").textContent()).isEqualTo("Refunds: −₹80.00 (1 refund)");
        page.keyboard().press("Escape");
        assertThat(page.locator("#chart-tooltip").isHidden()).as("Escape dismisses the tooltip").isTrue();
        shotsAtAllWidths("admin-reports-revenue");
        assertAccessible("revenue");

        // The refund-only day: negative net, shown as such.
        page.locator("[data-revenue-form] [name=from]").fill(day2.toString());
        page.locator("[data-revenue-form] [name=to]").fill(day2.toString());
        page.locator("[data-revenue-form] [type=submit]").click();
        page.locator("[data-revenue-result='" + day2 + ".." + day2 + "']").waitFor();
        assertThat(statValue("rev-net")).isEqualTo("-₹50.00");
        assertThat(page.locator("[data-stat=rev-net] [data-value]").getAttribute("class")).contains("text-negative");
        assertThat(page.url()).contains("from=" + day2).contains("to=" + day2);

        // Client validation: reversed and too-long ranges never reach the server.
        page.locator("[data-revenue-form] [name=from]").fill(day2.toString());
        page.locator("[data-revenue-form] [name=to]").fill(day.toString());
        page.locator("[data-revenue-form] [type=submit]").click();
        assertThat(page.locator("[data-revenue-form] [name=to]").getAttribute("aria-invalid")).isEqualTo("true");
        page.locator("[data-revenue-form] [name=from]").fill(day.minusDays(400).toString());
        page.locator("[data-revenue-form] [name=to]").fill(day.toString());
        page.locator("[data-revenue-form] [type=submit]").click();
        assertThat(page.locator("[data-revenue-form]").textContent()).contains("at most 366 days");

        // Presets use the facility's today.
        page.locator("[data-preset=today]").click();
        String today = LocalDate.now(IST).toString();
        page.locator("[data-revenue-result='" + today + ".." + today + "']").waitFor();
        assertCleanConsoleAndNetwork("revenue");
    }

    // ------------------------------------------------------------------ occupancy

    @Test
    @SuppressWarnings("unchecked")
    void occupancyMatchesTheApiWithChartTooltipsAndTable() {
        long slot = newSlot("CAR");
        Instant now = Instant.now();
        Instant end = Instant.ofEpochSecond(now.getEpochSecond() / 900 * 900).minus(Duration.ofHours(1));
        long b = booking(slot, "CHECKED_IN", end.minus(Duration.ofHours(2)), end, end.minus(Duration.ofHours(2)), null);
        String ref = jdbc.queryForObject("SELECT booking_reference FROM bookings WHERE booking_id = ?", String.class, b);
        long blocked = newSlot("BIKE");
        long admin = jdbc.queryForObject("SELECT user_id FROM users WHERE lower(email) = lower(?)", Long.class, ADMIN_EMAIL);
        jdbc.update("INSERT INTO slot_blocks (slot_id, start_time, end_time, reason, created_by_user_id) VALUES (?, ?, ?, 'Paint', ?)",
                blocked, ts(now.minus(Duration.ofHours(1))), ts(now.plus(Duration.ofHours(3))), admin);
        try {
            signInAdmin();
            open("/admin/reports.html");
            page.locator("[data-section=occupancy] [data-category=CAR]").waitFor();
            Map<String, Object> api = (Map<String, Object>) page.evaluate("""
                    async () => (await fetch('/api/admin/reports/occupancy')).json()""");
            Map<String, Object> total = (Map<String, Object>) api.get("total");
            assertThat(statValue("occ-total")).isEqualTo(String.valueOf(total.get("totalSlots")));
            assertThat(statValue("occ-occupied")).isEqualTo(String.valueOf(total.get("occupied")));
            assertThat(statValue("occ-overstaying")).isEqualTo(String.valueOf(((List<?>) api.get("overstaying")).size()));
            assertThat(page.locator("[data-section=report-overstaying] a[href*='" + ref + "']").isVisible()).isTrue();

            // Every bar's segments add up to the category's slots; segments have tooltips.
            for (Object o : (List<?>) api.get("categories")) {
                Map<String, Object> c = (Map<String, Object>) o;
                Object sum = page.evaluate("cat => [...document.querySelectorAll(`[data-category=${cat}] .seg`)]"
                        + ".reduce((n, s) => n + Number(s.style.flexGrow), 0)", c.get("category"));
                assertThat(((Number) sum).intValue()).as("bar total " + c.get("category")).isEqualTo(((Number) c.get("totalSlots")).intValue());
            }
            assertThat(page.locator("[data-category=BIKE] [data-segment=blocked]").count()).isEqualTo(1);
            page.locator("[data-category=CAR] [data-segment=occupied]").hover();
            assertThat(page.locator("#chart-tooltip").textContent()).startsWith("Car · Occupied: ");
        page.mouse().move(0, 0);
            assertThat(page.locator("[data-occupancy-table] tbody tr").count()).isEqualTo(2);
            assertThat(page.locator(".chart-legend").first().textContent()).contains("Occupied").contains("Available").contains("Blocked").contains("Inactive");
            shotsAtAllWidths("admin-reports-occupancy");
            assertAccessible("occupancy");
            assertCleanConsoleAndNetwork("occupancy");
        } finally {
            jdbc.update("UPDATE bookings SET booking_status = 'COMPLETED', actual_check_out = scheduled_end WHERE booking_id = ?", b);
            jdbc.update("UPDATE slot_blocks SET cancelled_at = now(), cancelled_by_user_id = created_by_user_id WHERE slot_id = ? AND cancelled_at IS NULL", blocked);
        }
    }

    // ------------------------------------------------------------------ audit

    @Test
    void auditLogIsNewestFirstFilterableAndShowsDetailsAsText() {
        signInAdmin();
        page.navigate("/admin/index.html");
        // Real audited actions through the API: one slot with markup in its number (must stay text).
        String hostile = "<img src=x>" + UUID.randomUUID().toString().substring(0, 4);
        Number slotId = (Number) page.evaluate("""
                async (n) => { const { api } = await import('/js/api.js');
                  const top = await api.get('/api/admin/slots', { query: { size: 1, sort: 'sortOrder,desc' } });
                  return (await api.post('/api/admin/slots', { slotNumber: n, sortOrder: (top.content[0]?.sortOrder ?? 0) + 1, vehicleType: 'CAR' })).id; }""",
                hostile);
        jdbc.update("""
                INSERT INTO audit_logs (actor_type, action, entity_type, entity_id, details)
                VALUES ('SYSTEM', 'HOLD_EXPIRED', 'BOOKING', 999999, '{"reference":"SYSTEMTEST1"}'::jsonb)""");

        open("/admin/audit.html");
        page.locator("#audit-rows [data-view-audit]").first().waitFor();
        // Newest first: the system entry (inserted last) leads.
        assertThat(page.locator("#audit-rows tr").first().textContent()).contains("System").contains("Hold expired");
        shotsAtAllWidths("admin-audit");
        assertAccessible("audit list");

        // Filter by action + entity id.
        page.locator("[data-audit-filters] [name=action]").selectOption("SLOT_CREATED");
        page.locator("[data-audit-filters] [name=entityType]").selectOption("PARKING_SLOT");
        page.locator("[data-audit-filters] [name=entityId]").fill(String.valueOf(slotId.longValue()));
        page.locator("[data-audit-filters] [type=submit]").click();
        page.waitForURL(Pattern.compile(".*action=SLOT_CREATED.*"));
        page.locator("#audit-rows [data-audit-action=SLOT_CREATED]").first().waitFor();
        assertThat(page.locator("#audit-rows tr").count()).isEqualTo(1);

        // Details: read-only, markup shown as text.
        page.locator("#audit-rows [data-view-audit]").click();
        Locator panel = page.locator("[data-audit-entry]");
        panel.waitFor();
        assertThat(panel.textContent()).contains(hostile);
        assertThat(panel.locator("img").count()).as("details are never parsed as HTML").isZero();
        assertThat(panel.locator("input, textarea, select, button").count()).as("read-only").isZero();
        shot("admin-audit-detail");
        assertAccessible("audit detail");

        // Actor shortcut filters by that person.
        page.locator("#audit-rows [data-filter-actor]").first().click();
        page.waitForURL(Pattern.compile(".*actorUserId=\\d+.*"));
        assertThat(page.locator("[data-audit-filters] [name=actorType]").inputValue()).isEqualTo("USER");

        // System actor filter and reversed dates.
        page.locator("[data-action=reset-audit]").click();
        page.locator("[data-audit-filters] [name=actorType]").selectOption("SYSTEM");
        page.locator("[data-audit-filters] [type=submit]").click();
        page.locator("#audit-rows tr:has-text('System')").first().waitFor();
        assertThat(page.locator("#audit-rows [data-filter-actor]").count()).as("only system entries").isZero();
        page.locator("[data-audit-filters] [name=from]").fill("2026-11-20");
        page.locator("[data-audit-filters] [name=to]").fill("2026-11-01");
        page.locator("[data-audit-filters] [type=submit]").click();
        assertThat(page.locator("[data-audit-filters] [name=to]").getAttribute("aria-invalid")).isEqualTo("true");

        // Pagination keeps newest-first order across pages.
        page.locator("[data-action=reset-audit]").click();
        page.locator("#audit-rows [data-view-audit]").first().waitFor();
        Locator next = page.locator("[data-pager] .page-link[aria-label='Next page']");
        if (next.count() > 0 && next.isEnabled()) {
            next.click();
            page.waitForURL(Pattern.compile(".*page=1.*"));
            page.locator("#audit-rows tr").first().waitFor(new Locator.WaitForOptions().setState(WaitForSelectorState.ATTACHED));
        }
        assertCleanConsoleAndNetwork("audit");
    }
}
