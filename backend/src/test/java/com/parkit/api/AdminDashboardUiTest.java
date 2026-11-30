package com.parkit.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Route;
import com.microsoft.playwright.options.WaitForSelectorState;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * F4a: admin operations dashboard (read-only). The test database is shared with other
 * test classes, so the live-data test compares the page with the API's own figures instead
 * of fixed numbers, and edge cases (capacity 0, over 100 %, negative revenue, every attention
 * item open) are rendered from mocked API responses.
 */
class AdminDashboardUiTest extends AbstractUiTest {

    private final List<Long> createdSlots = new ArrayList<>();
    private final List<Long> createdBookings = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        // Leave nothing occupied or blocked for other test classes.
        for (long booking : createdBookings) {
            jdbc.update("""
                    UPDATE bookings SET booking_status = 'COMPLETED',
                           actual_check_out = GREATEST(actual_check_in, scheduled_end) WHERE booking_id = ?""", booking);
        }
        for (long slot : createdSlots) {
            jdbc.update("""
                    UPDATE slot_blocks SET cancelled_at = now(), cancelled_by_user_id = created_by_user_id
                     WHERE slot_id = ? AND cancelled_at IS NULL""", slot);
        }
        createdBookings.clear();
        createdSlots.clear();
    }

    // ------------------------------------------------------------------ data helpers

    private long newSlot(String type) {
        int sort = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order), 0) + 1 FROM parking_slots", Integer.class);
        long id = jdbc.queryForObject("""
                INSERT INTO parking_slots (slot_number, sort_order, vehicle_type) VALUES (?, ?, ?) RETURNING slot_id""",
                Long.class, "D-" + UUID.randomUUID().toString().substring(0, 6).toUpperCase(), sort, type);
        createdSlots.add(id);
        return id;
    }

    /** A checked-in CAR booking on {@code slotId}; past {@code end} it is overstaying. */
    private String checkedIn(long slotId, Instant start, Instant end) {
        long customer = jdbc.queryForObject("""
                INSERT INTO users (name, email, password_hash, phone) VALUES ('Dash Cust', ?, 'x', '9876543210')
                RETURNING user_id""", Long.class, uniqueEmail());
        long vehicle = jdbc.queryForObject("""
                INSERT INTO vehicles (user_id, registration_number, vehicle_type) VALUES (?, ?, 'CAR') RETURNING vehicle_id""",
                Long.class, customer, uniqueRegistration());
        String ref = "T" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        long id = jdbc.queryForObject("""
                INSERT INTO bookings (booking_reference, user_id, vehicle_id, slot_id, created_by_user_id,
                    scheduled_start, scheduled_end, hold_expires_at, confirmed_at, actual_check_in,
                    hourly_rate_snapshot, daily_rate_snapshot, booking_amount, booking_status)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 40, 200, 80, 'CHECKED_IN') RETURNING booking_id""", Long.class,
                ref, customer, vehicle, slotId, customer, Timestamp.from(start), Timestamp.from(end),
                Timestamp.from(start), Timestamp.from(start.minus(Duration.ofHours(1))), Timestamp.from(start));
        createdBookings.add(id);
        return ref;
    }

    private void blockNow(long slotId) {
        long admin = jdbc.queryForObject("SELECT user_id FROM users WHERE lower(email) = lower(?)", Long.class, ADMIN_EMAIL);
        Instant now = Instant.now();
        jdbc.update("""
                INSERT INTO slot_blocks (slot_id, start_time, end_time, reason, created_by_user_id)
                VALUES (?, ?, ?, 'Maintenance', ?)""", slotId, Timestamp.from(now.minus(Duration.ofHours(1))),
                Timestamp.from(now.plus(Duration.ofHours(2))), admin);
    }

    private void waitForDashboard() {
        page.locator("[data-dashboard][aria-busy=false] [data-stat=occupancy]").waitFor();
    }

    private Locator stat(String id) {
        return page.locator("[data-stat=" + id + "]");
    }

    private String statValue(String id) {
        return stat(id).locator("[data-value]").textContent().trim();
    }

    // ------------------------------------------------------------------ live data

    @Test
    @SuppressWarnings("unchecked")
    void dashboardShowsTheLiveApiFiguresAtEveryWidth() {
        // Booking times sit on the 15-minute grid (ck_grid): ended 60-74 minutes ago.
        Instant end = Instant.ofEpochSecond(Instant.now().getEpochSecond() / 900 * 900).minus(Duration.ofHours(1));
        String overstayer = checkedIn(newSlot("CAR"), end.minus(Duration.ofHours(2)), end);
        blockNow(newSlot("CAR"));
        signInAdmin();

        for (int i = 0; i < VIEWPORTS.length; i++) {
            page.setViewportSize(VIEWPORTS[i][0], VIEWPORTS[i][1]);
            open("/admin/index.html");
            waitForDashboard();
            assertNoHorizontalOverflow("admin dashboard " + VIEWPORT_NAMES[i]);
            assertSidebarIsNavy("admin dashboard " + VIEWPORT_NAMES[i]);
            shot("admin-dashboard-" + VIEWPORT_NAMES[i]);
        }

        // Every figure on the page equals what the API returns right now.
        List<String> mismatches = (List<String>) page.evaluate("""
                async () => {
                  const { money } = await import('/js/format.js');
                  const get = (p) => fetch(p, { headers: { Accept: 'application/json' } }).then((r) => r.json());
                  const [d, o] = await Promise.all([get('/api/admin/dashboard'), get('/api/admin/reports/occupancy')]);
                  const out = [];
                  const eq = (what, actual, expected) => { if (actual !== expected) out.push(`${what}: page "${actual}" vs api "${expected}"`); };
                  const value = (id) => document.querySelector(`[data-stat=${id}] [data-value]`).textContent.trim();
                  eq('occupancy', value('occupancy'), `${d.occupancy.occupied} / ${d.occupancy.operationalCapacity}`);
                  eq('arrivals', value('arrivals'), String(d.expectedArrivalsToday));
                  eq('overstaying', value('overstaying'), String(d.overstayingNow));
                  eq('revenue', value('revenue'), money(d.netRevenueToday));
                  for (const c of o.categories) {
                    const row = document.querySelector(`[data-category=${c.category}] [data-occupied]`);
                    eq(`category ${c.category}`, row.firstChild.textContent, `${c.occupied} / ${c.operationalCapacity}`);
                  }
                  const count = (id) => document.querySelector(`[data-attention=${id}]`).dataset.count;
                  eq('overstay payments', count('overstay-payments'), String(d.outstandingOverstay.count));
                  eq('failed refunds', count('failed-refunds'), String(d.failedRefundsAwaitingRetry.count));
                  eq('reassignment waits', count('reassignment-waits'), String(d.activeReassignmentWaits));
                  eq('resolved waits', count('resolved-waits'), String(d.resolvedWaitsNotCheckedIn));
                  eq('overstay rows', document.querySelectorAll('[data-overstay]').length, o.overstaying.length);
                  return out;
                }""");
        assertThat(mismatches).as("page vs API").isEmpty();

        // Our seeded data is visible: an overstaying vehicle and a blocked CAR slot.
        assertThat(Integer.parseInt(statValue("overstaying"))).isGreaterThanOrEqualTo(1);
        assertThat(stat("overstaying").getAttribute("class")).contains("tone-warning");
        Locator row = page.locator("[data-overstay=" + overstayer + "]");
        assertThat(row.isVisible()).isTrue();
        assertThat(row.locator("td").last().textContent()).as("overdue by 60-74 min").matches("1 h( [0-9]{1,2} min)?");
        assertThat(page.locator("[data-category=CAR]").textContent()).contains("blocked");
        assertThat(page.locator("[data-category=BIKE]").count()).isEqualTo(1);

        assertThat(page.locator("[data-today]").textContent()).endsWith("· facility time");
        assertThat(page.locator("[data-updated-at]").textContent()).startsWith("Updated ");
        assertThat(page.locator("main").innerText()).doesNotContain("undefined").doesNotContain("null").doesNotContain("NaN");
        // Read-only: tiles are not links or buttons.
        assertThat(page.locator("[data-dashboard] [data-stat] a, [data-dashboard] [data-stat] button").count()).isZero();
        assertThat(page.locator("[data-nav=dashboard]").getAttribute("aria-current")).isEqualTo("page");
        assertCleanConsoleAndNetwork("admin dashboard");
        assertAccessible("admin dashboard");
    }

    // ------------------------------------------------------------------ edge cases + manual refresh

    private static final String DASHBOARD_A = """
            {"generatedAt":"2026-11-20T03:30:00Z","today":"2026-11-20",
             "occupancy":{"category":"ALL","totalSlots":12,"inactiveSlots":2,"blockedSlots":5,"operationalCapacity":5,"occupied":6,"occupancyPercent":120.0},
             "expectedArrivalsToday":0,"overstayingNow":0,
             "outstandingOverstay":{"count":0,"amount":0.00},"failedRefundsAwaitingRetry":{"count":0,"amount":0.00},
             "activeReassignmentWaits":0,"resolvedWaitsNotCheckedIn":0,"netRevenueToday":-150.00}""";
    private static final String OCCUPANCY_A = """
            {"generatedAt":"2026-11-20T03:30:00Z",
             "total":{"category":"ALL","totalSlots":12,"inactiveSlots":2,"blockedSlots":5,"operationalCapacity":5,"occupied":6,"occupancyPercent":120.0},
             "categories":[
               {"category":"CAR","totalSlots":8,"inactiveSlots":1,"blockedSlots":2,"operationalCapacity":5,"occupied":6,"occupancyPercent":120.0},
               {"category":"BIKE","totalSlots":4,"inactiveSlots":1,"blockedSlots":3,"operationalCapacity":0,"occupied":0,"occupancyPercent":null}],
             "occupiedSlots":[],"overstaying":[]}""";
    private static final String DASHBOARD_B = """
            {"generatedAt":"2026-11-20T03:35:00Z","today":"2026-11-20",
             "occupancy":{"category":"ALL","totalSlots":12,"inactiveSlots":12,"blockedSlots":0,"operationalCapacity":0,"occupied":0,"occupancyPercent":null},
             "expectedArrivalsToday":7,"overstayingNow":2,
             "outstandingOverstay":{"count":1,"amount":80.00},"failedRefundsAwaitingRetry":{"count":2,"amount":400.00},
             "activeReassignmentWaits":3,"resolvedWaitsNotCheckedIn":1,"netRevenueToday":1240.50}""";
    private static final String OCCUPANCY_B = """
            {"generatedAt":"2026-11-20T03:35:00Z",
             "total":{"category":"ALL","totalSlots":12,"inactiveSlots":12,"blockedSlots":0,"operationalCapacity":0,"occupied":0,"occupancyPercent":null},
             "categories":[
               {"category":"CAR","totalSlots":8,"inactiveSlots":8,"blockedSlots":0,"operationalCapacity":0,"occupied":0,"occupancyPercent":null},
               {"category":"BIKE","totalSlots":4,"inactiveSlots":4,"blockedSlots":0,"operationalCapacity":0,"occupied":0,"occupancyPercent":null}],
             "occupiedSlots":[],
             "overstaying":[
               {"bookingReference":"PK-SHORT","slotId":1,"slotNumber":"C-01","registrationNumber":"KA01AB1234","scheduledEnd":"2026-11-20T03:05:00Z","elapsedMinutesOverdue":30},
               {"bookingReference":"PK-LONG","slotId":2,"slotNumber":"C-02","registrationNumber":"KA02CD5678","scheduledEnd":"2026-11-20T01:30:00Z","elapsedMinutesOverdue":125}]}""";

    private static void json(Route route, String body) {
        route.fulfill(new Route.FulfillOptions().setStatus(200).setContentType("application/json").setBody(body));
    }

    @Test
    void edgeCasesRenderAndManualRefreshReplacesTheFigures() {
        AtomicInteger dashboardCalls = new AtomicInteger();
        AtomicInteger occupancyCalls = new AtomicInteger();
        page.route("**/api/admin/dashboard", r -> json(r, dashboardCalls.incrementAndGet() == 1 ? DASHBOARD_A : DASHBOARD_B));
        page.route("**/api/admin/reports/occupancy", r -> json(r, occupancyCalls.incrementAndGet() == 1 ? OCCUPANCY_A : OCCUPANCY_B));
        signInAdmin();
        open("/admin/index.html");
        waitForDashboard();

        // A: over 100 %, a category without capacity, negative revenue, nothing needing attention.
        assertThat(page.locator("[data-today]").textContent()).isEqualTo("Friday, 20 Nov 2026 · facility time");
        assertThat(page.locator("[data-updated-at]").textContent()).isEqualTo("Updated 9:00 am");
        assertThat(statValue("occupancy")).isEqualTo("6 / 5");
        assertThat(stat("occupancy").textContent()).contains("120.0% of available slots");
        assertThat(stat("occupancy").getAttribute("class")).contains("tone-danger");
        assertThat(page.evaluate("() => document.querySelector('[data-stat=occupancy] .occupancy-bar > div').style.width"))
                .as("bar is capped at 100%").isEqualTo("100%");
        assertThat(page.locator("[data-category=BIKE] [data-occupied]").textContent()).isEqualTo("0 / 0—");
        assertThat(page.locator("[data-category=CAR]").textContent()).contains("8 slots · 2 blocked · 1 inactive");
        assertThat(statValue("revenue")).contains("150.00").startsWith("-");
        assertThat(stat("revenue").locator("[data-value]").getAttribute("class")).contains("text-negative");
        assertThat(page.locator("[data-attention-summary]").textContent()).isEqualTo("All clear");
        assertThat(page.locator("[data-section=overstaying]").textContent()).contains("No vehicles overstaying");
        assertThat(stat("overstaying").getAttribute("class")).doesNotContain("tone-warning");
        shot("admin-dashboard-edge-cases");
        assertAccessible("dashboard edge cases");

        // Manual refresh only: nothing reloads on its own.
        page.waitForTimeout(1500);
        assertThat(dashboardCalls.get()).as("no automatic refresh").isEqualTo(1);

        // B: after Refresh, the new figures and timestamp replace the old ones.
        page.locator("[data-action=refresh]").click();
        page.locator("[data-updated-at]:text('Updated 9:05 am')").waitFor();
        assertThat(dashboardCalls.get()).isEqualTo(2);
        assertThat(occupancyCalls.get()).isEqualTo(2);
        assertThat(statValue("occupancy")).isEqualTo("0 / 0");
        assertThat(stat("occupancy").textContent()).contains("No operational capacity right now");
        assertThat(statValue("arrivals")).isEqualTo("7");
        assertThat(statValue("overstaying")).isEqualTo("2");
        assertThat(stat("overstaying").getAttribute("class")).contains("tone-warning");
        assertThat(statValue("revenue")).isEqualTo("₹1,240.50");
        assertThat(page.locator("[data-attention-summary]").textContent()).isEqualTo("4 open");
        assertThat(page.locator("[data-attention=overstay-payments]").textContent()).contains("₹80.00");
        assertThat(page.locator("[data-attention=failed-refunds]").textContent()).contains("₹400.00");
        assertThat(page.locator("[data-attention=reassignment-waits]").getAttribute("data-count")).isEqualTo("3");
        assertThat(page.locator("[data-overstay]").evaluateAll("rows => rows.map(r => r.dataset.overstay)"))
                .as("longest overdue first").isEqualTo(List.of("PK-LONG", "PK-SHORT"));
        assertThat(page.locator("[data-overstay=PK-LONG]").textContent()).contains("2 h 5 min").contains("C-02");
        assertThat(page.locator("[data-action=refresh]").isEnabled()).isTrue();
        shot("admin-dashboard-attention");

        page.setViewportSize(375, 812);
        assertNoHorizontalOverflow("dashboard attention mobile");
        shot("admin-dashboard-attention-mobile");
        assertCleanConsoleAndNetwork("dashboard edge cases");
        assertAccessible("dashboard attention");
    }

    // ------------------------------------------------------------------ errors

    @Test
    void loadFailureOffersRetryAndRefreshFailureKeepsTheLastFigures() {
        AtomicBoolean fail = new AtomicBoolean(true);
        page.route("**/api/admin/dashboard", r -> {
            if (fail.get()) {
                r.fulfill(new Route.FulfillOptions().setStatus(500).setContentType("application/problem+json")
                        .setBody("{\"title\":\"Internal Server Error\",\"status\":500,\"detail\":\"Database unavailable\"}"));
            } else {
                r.resume();
            }
        });
        signInAdmin();
        open("/admin/index.html");
        page.locator("[data-section=error]").waitFor();
        assertThat(page.locator("[data-section=error] h2").textContent()).isEqualTo("The dashboard could not be loaded");
        assertThat(page.locator("[data-stat]").count()).isZero();
        shot("admin-dashboard-error");
        assertAccessible("dashboard error state");

        fail.set(false);
        page.locator("[data-action=retry]").click();
        waitForDashboard();
        assertThat(page.locator("[data-section=error]").count()).isZero();
        String shown = statValue("occupancy");

        // A failed refresh shows a toast and leaves the previous figures on screen.
        fail.set(true);
        page.locator("[data-action=refresh]").click();
        page.locator(".toast.tone-danger").waitFor();
        page.locator("[data-action=refresh]:not([disabled])").waitFor();
        assertThat(page.locator("[data-section=error]").count()).isZero();
        assertThat(statValue("occupancy")).isEqualTo(shown);
        page.locator("[data-dashboard][aria-busy=false]").waitFor(new Locator.WaitForOptions().setState(WaitForSelectorState.ATTACHED));

        forgiveFailures(500, "/api/admin/dashboard");
        assertCleanConsoleAndNetwork("dashboard errors");
    }
}
