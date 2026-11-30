package com.parkit.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.WaitForSelectorState;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * F4 admin management pages in a real browser: slots and blocks, rates and facility settings,
 * bookings (search, counter booking, counter payment, cancellation, refund retry) and customers.
 * The database is shared, so every test works with its own uniquely named rows.
 */
class AdminManagementUiTest extends AbstractUiTest {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    /** Each booking uses its own future day (horizon is 30 days), so tests never compete for slots. */
    private static final AtomicInteger NEXT_DAY = new AtomicInteger(20);

    @BeforeAll
    void addCarSlots() {
        for (int i = 0; i < 2; i++) {
            int sort = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order), 0) + 1 FROM parking_slots", Integer.class);
            jdbc.update("INSERT INTO parking_slots (slot_number, sort_order, vehicle_type) VALUES (?, ?, 'CAR')",
                    "M-" + UUID.randomUUID().toString().substring(0, 5).toUpperCase(), sort);
        }
    }

    @AfterEach
    void restoreSettings() {
        jdbc.update("""
                UPDATE facility_settings SET facility_name = 'ParkIt', opening_time = TIME '00:00',
                       closing_time = TIME '00:00', open_24_hours = TRUE WHERE setting_id = 1""");
        jdbc.update("UPDATE parking_rates SET hourly_rate = 40.00, daily_rate = 200.00 WHERE vehicle_type = 'CAR'");
        jdbc.update("UPDATE parking_rates SET hourly_rate = 20.00, daily_rate = 100.00 WHERE vehicle_type = 'BIKE'");
    }

    // ------------------------------------------------------------------ helpers

    private record Customer(long id, String name, String email, String plate) {
    }

    private Customer customerWithCar(String name) {
        String email = uniqueEmail();
        long id = jdbc.queryForObject("""
                INSERT INTO users (name, email, password_hash, phone) VALUES (?, ?, 'x', '9876543210') RETURNING user_id""",
                Long.class, name, email);
        String plate = uniqueRegistration();
        jdbc.update("INSERT INTO vehicles (user_id, registration_number, vehicle_type) VALUES (?, ?, 'CAR')", id, plate);
        return new Customer(id, name, email, plate);
    }

    private static LocalDateTime dayAt(int hour) {
        return LocalDateTime.now(IST).truncatedTo(ChronoUnit.DAYS).plusDays(NEXT_DAY.getAndIncrement()).withHour(hour);
    }

    /** Creates a counter booking through the admin API (the UI flow is tested separately). */
    private String adminBooking(Customer c, LocalDateTime start) {
        long vehicleId = jdbc.queryForObject("SELECT vehicle_id FROM vehicles WHERE registration_number = ?", Long.class, c.plate());
        return (String) page.evaluate("""
                async ([customerId, vehicleId, start, end]) => { const { api } = await import('/js/api.js');
                  return (await api.post('/api/admin/bookings', { customerId, vehicleId, startTime: start, endTime: end })).booking.reference; }""",
                List.of((int) c.id(), (int) vehicleId, start.toString(), start.plusHours(2).toString()));
    }

    private Locator modal() {
        return page.locator(".modal.show");
    }

    private void waitModalClosed() {
        page.locator(".modal").waitFor(new Locator.WaitForOptions().setState(WaitForSelectorState.DETACHED));
    }

    private void waitIdle() {
        page.locator("[data-page-root][aria-busy=false]").waitFor();
    }

    private void shotsAtAllWidths(String name) {
        for (int i = 0; i < VIEWPORTS.length; i++) {
            page.setViewportSize(VIEWPORTS[i][0], VIEWPORTS[i][1]);
            assertNoHorizontalOverflow(name + " " + VIEWPORT_NAMES[i]);
            shot(name + "-" + VIEWPORT_NAMES[i]);
        }
        page.setViewportSize(1280, 800);
        assertThat(page.locator("main").innerText()).as(name + " shows no raw values")
                .doesNotContain("undefined").doesNotContain("NaN").doesNotContain("[object").doesNotContainPattern("\\bnull\\b");
    }

    private String dbString(String sql, Object... args) {
        return jdbc.queryForObject(sql, String.class, args);
    }

    // ------------------------------------------------------------------ slots and blocks

    @Test
    void adminAddsSlotsInBulkContinuingTheNumbering() {
        signInAdmin();
        open("/admin/slots.html");
        waitIdle();
        int before = jdbc.queryForObject("SELECT COUNT(*) FROM parking_slots", Integer.class);
        int maxOrder = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order), 0) FROM parking_slots", Integer.class);
        int lastCar = jdbc.queryForObject("""
                SELECT COALESCE(MAX(substring(slot_number FROM '^C-(\\d+)$')::int), 0)
                FROM parking_slots WHERE slot_number ~* '^C-\\d+$'""", Integer.class);

        page.locator("[data-action=bulk-add-slots]").click();
        modal().waitFor();
        modal().locator("[name=cars]").fill("2");
        modal().locator("[name=bikes]").fill("1");
        assertAccessible("bulk slot form");
        modal().locator("[type=submit]").click();
        waitModalClosed();
        waitIdle();

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM parking_slots", Integer.class)).isEqualTo(before + 3);
        String expected = "C-%02d".formatted(lastCar + 2);
        assertThat(jdbc.queryForObject("SELECT sort_order FROM parking_slots WHERE slot_number = ?", Integer.class, expected))
                .as("new slots continue after the existing numbers and sort orders").isGreaterThan(maxOrder);
        assertThat(dbString("SELECT vehicle_type FROM parking_slots WHERE slot_number = ?", expected)).isEqualTo("CAR");

        // Zero spaces is refused in the form; nothing is sent.
        page.locator("[data-action=bulk-add-slots]").click();
        modal().waitFor();
        modal().locator("[name=cars]").fill("0");
        modal().locator("[name=bikes]").fill("0");
        modal().locator("[type=submit]").click();
        modal().locator(".invalid-feedback").first().waitFor();
        modal().locator("[data-bs-dismiss=modal].btn-close").click();
        waitModalClosed();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM parking_slots", Integer.class)).isEqualTo(before + 3);
    }

    @Test
    void adminAddsEditsAndBlocksASlot() {
        signInAdmin();
        open("/admin/slots.html");
        waitIdle();
        String number = "UI-" + UUID.randomUUID().toString().substring(0, 5).toUpperCase();

        // Add: the suggested sort order is above every existing slot (sort orders are unique).
        page.locator("[data-action=add-slot]").click();
        modal().waitFor();
        int suggested = Integer.parseInt(modal().locator("[name=sortOrder]").inputValue());
        int max = jdbc.queryForObject("SELECT MAX(sort_order) FROM parking_slots", Integer.class);
        assertThat(suggested).isEqualTo(max + 1);
        modal().locator("[name=slotNumber]").fill(number);
        modal().locator("[name=vehicleType]").selectOption("BIKE");
        shot("admin-slot-form");
        assertAccessible("slot form");
        modal().locator("[type=submit]").click();
        waitModalClosed();
        page.locator("[data-edit=" + number + "]").waitFor();
        assertThat(dbString("SELECT vehicle_type FROM parking_slots WHERE slot_number = ?", number)).isEqualTo("BIKE");

        // A duplicate number is rejected by the server; the error stays in the open form.
        page.locator("[data-action=add-slot]").click();
        modal().waitFor();
        modal().locator("[name=slotNumber]").fill(number);
        modal().locator("[type=submit]").click();
        modal().locator("[data-form-alert]").waitFor();
        assertThat(modal().isVisible()).isTrue();
        modal().locator("[data-bs-dismiss=modal].btn-close").click();
        waitModalClosed();
        forgiveFailures(409, "/api/admin/slots");

        // Edit: deactivate.
        page.locator("[data-edit=" + number + "]").click();
        modal().waitFor();
        modal().locator("[name=operationalStatus]").selectOption("INACTIVE");
        modal().locator("[type=submit]").click();
        waitModalClosed();
        page.locator("tr:has([data-edit=" + number + "]) [data-status=INACTIVE]").waitFor();

        // Blocks: empty, client validation, create, cancel.
        page.locator("[data-blocks=" + number + "]").click();
        Locator panel = page.locator("[data-slot-blocks=" + number + "]");
        panel.locator("text=No blocks").waitFor();
        panel.locator("[data-action=add-block]").click();
        modal().waitFor();
        String start = modal().locator("[name=startTime]").inputValue();
        modal().locator("[name=endTime]").fill(start);
        modal().locator("[name=reason]").fill("Repainting lines");
        modal().locator("[type=submit]").click();
        assertThat(modal().locator("[name=endTime]").getAttribute("class")).contains("is-invalid");
        modal().locator("[name=endTime]").fill(LocalDateTime.parse(start).plusHours(3).toString());
        modal().locator("[type=submit]").click();
        waitModalClosed();
        panel.locator("[data-block-state=Scheduled]").waitFor();
        assertThat(panel.textContent()).contains("Repainting lines");
        shotsAtAllWidths("admin-slots");
        assertAccessible("slots page");

        panel.locator("[data-cancel-block]").click();
        page.locator(".modal.show .btn-danger").click();
        panel.locator("[data-block-state=Cancelled]").waitFor();
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM slot_blocks b JOIN parking_slots s ON s.slot_id = b.slot_id
                 WHERE s.slot_number = ? AND b.cancelled_at IS NOT NULL""", Integer.class, number)).isEqualTo(1);
        assertCleanConsoleAndNetwork("slots page");
    }

    // ------------------------------------------------------------------ rates and facility

    @Test
    void adminUpdatesRatesAndFacilitySettings() {
        signInAdmin();
        open("/admin/settings.html");
        waitIdle();
        Locator car = page.locator("[data-rate-form=CAR]");
        assertThat(car.locator("[name=hourlyRate]").inputValue()).isEqualTo("40.00");
        assertThat(page.locator("[data-rate-form=BIKE] [name=dailyRate]").inputValue()).isEqualTo("100.00");

        car.locator("[name=hourlyRate]").fill("0");
        car.locator("[type=submit]").click();
        assertThat(car.locator("[name=hourlyRate]").getAttribute("aria-invalid")).isEqualTo("true");
        car.locator("[name=hourlyRate]").fill("45.50");
        car.locator("[type=submit]").click();
        page.locator(".toast.tone-success").first().waitFor();
        assertThat(dbString("SELECT hourly_rate::text FROM parking_rates WHERE vehicle_type = 'CAR'")).isEqualTo("45.50");

        Locator facility = page.locator("[data-facility-form]");
        assertThat(facility.locator("[data-hours]").isVisible()).as("hours hidden while open 24 hours").isFalse();
        facility.locator("#open24Hours").uncheck();
        facility.locator("[name=openingTime]").fill("08:00");
        facility.locator("[name=closingTime]").fill("08:00");
        facility.locator("[type=submit]").click();
        assertThat(facility.locator("[name=closingTime]").getAttribute("aria-invalid")).isEqualTo("true");
        facility.locator("[name=closingTime]").fill("22:00");
        facility.locator("[name=facilityName]").fill("ParkIt Central");
        facility.locator("[type=submit]").click();
        page.locator(".toast:has-text('Facility settings saved')").waitFor();
        assertThat(dbString("SELECT facility_name || ' ' || opening_time || ' ' || closing_time || ' ' || open_24_hours FROM facility_settings"))
                .isEqualTo("ParkIt Central 08:00:00 22:00:00 false");
        shotsAtAllWidths("admin-settings");
        assertAccessible("settings page");
        assertCleanConsoleAndNetwork("settings page");
    }

    // ------------------------------------------------------------------ counter booking journey

    @Test
    void counterBookingPaymentCancellationAndFailedRefundRetry() {
        Customer c = customerWithCar("Counter Customer");
        LocalDateTime start = dayAt(10);
        signInAdmin();
        open("/admin/bookings.html");
        waitIdle();

        // New booking: find the customer, pick the vehicle, choose times.
        page.locator("[data-action=new-booking]").click();
        modal().waitFor();
        modal().locator("#nb-search").fill(c.email());
        modal().locator("[data-action=find-customer]").click();
        modal().locator("[name=customerId] option[value='" + c.id() + "']").waitFor(new Locator.WaitForOptions().setState(WaitForSelectorState.ATTACHED));
        modal().locator("[name=customerId]").selectOption(String.valueOf(c.id()));
        modal().locator("[name=vehicleId] option:has-text('" + c.plate() + "')").waitFor(new Locator.WaitForOptions().setState(WaitForSelectorState.ATTACHED));
        modal().locator("[name=vehicleId]").selectOption(new com.microsoft.playwright.options.SelectOption().setLabel(c.plate() + " · Car"));
        modal().locator("[name=startTime]").fill(start.toString());
        modal().locator("[name=endTime]").fill(start.plusHours(3).toString());
        shot("admin-new-booking");
        assertAccessible("new booking form");
        modal().locator("[type=submit]").click();
        page.waitForURL(Pattern.compile(".*/admin/booking\\.html\\?ref=.+"));
        waitIdle();
        String ref = page.url().replaceAll(".*ref=", "");
        assertThat(page.locator("[data-hold]").isVisible()).isTrue();
        assertThat(page.locator("[data-customer-name]").textContent()).isEqualTo("Counter Customer");
        assertThat(dbString("SELECT booking_status FROM bookings WHERE booking_reference = ?", ref)).isEqualTo("PENDING_PAYMENT");

        // Counter payment confirms the booking.
        page.locator("[data-action=counter-payment]").click();
        modal().waitFor();
        modal().locator("[type=submit]").click();
        waitModalClosed();
        page.locator("[data-section=payments] [data-status=SUCCESS]").waitFor();
        assertThat(page.locator("[data-section=payments]").textContent()).contains("Counter simulated");
        assertThat(dbString("SELECT booking_status FROM bookings WHERE booking_reference = ?", ref)).isEqualTo("CONFIRMED");
        assertThat(page.locator("[data-action=counter-payment]").count()).isZero();
        shotsAtAllWidths("admin-booking-confirmed");
        assertAccessible("booking details");

        // Cancel with a failed refund.
        page.locator("[data-action=cancel-booking]").click();
        modal().waitFor();
        modal().locator("[type=submit]").click();
        assertThat(modal().locator("[name=reason]").getAttribute("aria-invalid")).isEqualTo("true");
        modal().locator("[name=reason]").fill("Customer changed plans at the counter");
        modal().locator("[name=simulatedRefundOutcome]").selectOption("FAILURE");
        modal().locator("[type=submit]").click();
        waitModalClosed();
        page.locator("[data-section=refunds] [data-refund-status=FAILED]").waitFor();
        assertThat(page.locator("[data-section=refunds] [data-retry-refund]").count()).isEqualTo(1);
        assertThat(dbString("SELECT booking_status FROM bookings WHERE booking_reference = ?", ref)).isEqualTo("CANCELLED");

        // The bookings page lists it under failed refunds; retry succeeds there.
        open("/admin/bookings.html");
        Locator failed = page.locator("[data-failed-refunds] tr:has(a[href*='" + ref + "'])");
        failed.waitFor();
        shot("admin-failed-refunds");
        assertAccessible("failed refunds panel");
        failed.locator("[data-retry-refund]").click();
        modal().waitFor();
        modal().locator("[type=submit]").click();
        waitModalClosed();
        failed.waitFor(new Locator.WaitForOptions().setState(WaitForSelectorState.DETACHED));

        // Details: the failed refund and the successful retry, no retry left.
        open("/admin/booking.html?ref=" + ref);
        waitIdle();
        page.locator("[data-section=refunds] [data-refund-status=SUCCESS]").waitFor();
        assertThat(page.locator("[data-section=refunds] [data-retry-refund]").count()).isZero();
        assertThat(page.locator("[data-action=cancel-booking]").count()).isZero();
        shot("admin-booking-refunded");
        assertCleanConsoleAndNetwork("counter booking journey");
    }

    // ------------------------------------------------------------------ search and customers

    @Test
    void adminSearchesBookingsAndBrowsesCustomers() {
        Customer c = customerWithCar("Search Customer");
        signInAdmin();
        page.navigate("/admin/index.html");
        String ref = adminBooking(c, dayAt(9));

        // Partial, lower-case plate search.
        open("/admin/bookings.html");
        waitIdle();
        page.locator("[name=q]").fill(c.plate().substring(2, 8).toLowerCase());
        page.locator("[data-filters] [type=submit]").click();
        page.locator("[data-booking-link='" + ref + "']").waitFor();
        assertThat(page.locator("#booking-rows tr").count()).isEqualTo(1);
        assertThat(page.url()).contains("q=");
        shotsAtAllWidths("admin-bookings");
        assertAccessible("bookings page");

        // A status that does not match shows the empty state; clearing filters resets the URL.
        page.locator("[name=status]").selectOption("CANCELLED");
        page.locator("[data-filters] [type=submit]").click();
        page.locator("#booking-rows:has-text('No bookings found')").waitFor();
        page.locator("[data-action=reset-filters]").click();
        waitIdle();
        assertThat(page.url()).endsWith("/admin/bookings.html");

        // Customers: a unique email search selects the customer and shows vehicles and bookings.
        open("/admin/customers.html?q=" + c.email());
        page.locator("[data-customer='" + c.id() + "'] [data-vehicle='" + c.plate() + "']").waitFor();
        page.locator("[data-customer='" + c.id() + "'] a[href*='" + ref + "']").waitFor();
        shotsAtAllWidths("admin-customers");
        assertAccessible("customers page");

        // "All bookings" opens the bookings list filtered to this customer.
        page.locator("[data-all-bookings]").click();
        page.waitForURL(Pattern.compile(".*/admin/bookings\\.html\\?.*customerId=" + c.id() + ".*"));
        page.locator("[data-booking-link='" + ref + "']").waitFor();
        assertThat(page.locator("[data-customer-filter]").textContent()).contains("Search Customer");
        assertThat(page.locator("#booking-rows tr").count()).isEqualTo(1);

        // Unknown reference.
        open("/admin/booking.html?ref=NO-SUCH-BOOKING");
        page.locator("text=Booking not found").waitFor();
        forgiveFailures(404, "/api/admin/bookings/NO-SUCH-BOOKING");
        assertAccessible("booking not found");
        assertCleanConsoleAndNetwork("search and customers");
    }

    @Test
    void sidebarLinksReachEveryF4Page() {
        signInAdmin();
        open("/admin/index.html");
        for (String[] item : new String[][] {
                {"bookings", "/admin/bookings.html"}, {"slots", "/admin/slots.html"},
                {"customers", "/admin/customers.html"}, {"settings", "/admin/settings.html"}}) {
            page.locator("a[data-nav=" + item[0] + "]").click();
            page.waitForURL(Pattern.compile(".*" + Pattern.quote(item[1]) + "$"));
            page.waitForFunction("() => !document.body.classList.contains('app-booting')");
            assertThat(page.locator("[data-nav=" + item[0] + "]").getAttribute("aria-current")).isEqualTo("page");
            waitIdle();
        }
        page.setViewportSize(375, 812);
        page.reload(new Page.ReloadOptions());
        page.waitForFunction("() => !document.body.classList.contains('app-booting')");
        assertNoHorizontalOverflow("settings mobile");
        assertCleanConsoleAndNetwork("sidebar navigation");
    }
}
