package com.parkit.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import com.microsoft.playwright.APIResponse;
import com.microsoft.playwright.Locator;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Phase F3 browser tests: quote, reservation with automatic slot allocation, payment
 * failure/retry/success, hold countdown and expiry, QR confirmation, history filters
 * and pagination, details, cancellation and refunds — against the real API.
 */
class CustomerBookingUiTest extends AbstractUiTest {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    /** Each test books on its own future day, so tests never compete for slots. */
    private static final AtomicInteger NEXT_DAY = new AtomicInteger(2);

    @BeforeAll
    void addSlots() {
        for (String type : List.of("CAR", "CAR", "BIKE")) {
            int sort = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order), 0) + 1 FROM parking_slots", Integer.class);
            jdbc.update("INSERT INTO parking_slots (slot_number, sort_order, vehicle_type) VALUES (?, ?, ?)",
                    (type.equals("CAR") ? "C-" : "B-") + UUID.randomUUID().toString().substring(0, 5).toUpperCase(), sort, type);
        }
    }

    // ------------------------------------------------------------------ helpers

    private record Customer(String email, long vehicleId, String plate) {
    }

    private Customer customerWithCar() {
        String email = signInNewCustomer("Rohan Mehta");
        String plate = "KA03" + (1000 + (int) (Math.random() * 8999)) + "Z";
        Number id = (Number) page.evaluate("""
                async (plate) => { const { api } = await import('/js/api.js');
                  return (await api.post('/api/vehicles', { registrationNumber: plate, vehicleType: 'CAR', electric: false })).id; }""",
                plate);
        return new Customer(email, id.longValue(), plate);
    }

    private static LocalDateTime dayAt(int hour) {
        return LocalDateTime.now(IST).truncatedTo(ChronoUnit.DAYS).plusDays(NEXT_DAY.getAndIncrement()).withHour(hour);
    }

    private void waitForApp() {
        page.waitForFunction("() => !document.body.classList.contains('app-booting')");
    }

    /** Creates and pays a booking through the API (the UI flow is tested separately). */
    private String confirmedBooking(Customer c, LocalDateTime start, int hours) {
        return (String) page.evaluate("""
                async ([vehicleId, start, end]) => { const { api, idempotencyKey } = await import('/js/api.js');
                  const b = await api.post('/api/bookings', { vehicleId, startTime: start, endTime: end });
                  await api.post(`/api/bookings/${b.reference}/payments`, { simulatedOutcome: 'SUCCESS' },
                    { headers: { 'Idempotency-Key': idempotencyKey() } });
                  return b.reference; }""", List.of((int) c.vehicleId(), start.toString(), start.plusHours(hours).toString()));
    }

    private String holdOnly(Customer c, LocalDateTime start, int hours) {
        return (String) page.evaluate("""
                async ([vehicleId, start, end]) => { const { api } = await import('/js/api.js');
                  return (await api.post('/api/bookings', { vehicleId, startTime: start, endTime: end })).reference; }""",
                List.of((int) c.vehicleId(), start.toString(), start.plusHours(hours).toString()));
    }

    private String status(String ref) {
        return jdbc.queryForObject("SELECT booking_status FROM bookings WHERE booking_reference = ?", String.class, ref);
    }

    private void fillTimes(LocalDateTime start, LocalDateTime end) {
        pickTime("start", start);
        pickTime("end", end);
    }

    /** Sets one of the booking form's date + time inputs ("start" or "end"). */
    private void pickTime(String which, LocalDateTime at) {
        page.fill("#" + which + "Date", at.toLocalDate().toString());
        page.fill("#" + which + "Clock", at.toLocalTime().toString());
    }

    private void shotsAtAllWidths(String name) {
        assertThat(page.locator("main").innerText()).as(name + " shows no raw null/undefined")
                .doesNotContainPattern("\\b(null|undefined|NaN)\\b");
        for (int i = 0; i < VIEWPORTS.length; i++) {
            page.setViewportSize(VIEWPORTS[i][0], VIEWPORTS[i][1]);
            page.evaluate("() => document.fonts.ready");
            assertNoHorizontalOverflow(name + " " + VIEWPORT_NAMES[i]);
            shot("f3-" + name + "-" + VIEWPORT_NAMES[i]);
        }
        page.setViewportSize(1280, 800);
    }

    private static String decodeQr(byte[] png) throws Exception {
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
        int[] px = image.getRGB(0, 0, image.getWidth(), image.getHeight(), null, 0, image.getWidth());
        return new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(
                new RGBLuminanceSource(image.getWidth(), image.getHeight(), px))),
                // PURE_BARCODE: ZXing's mode for clean, generated images. The camera-oriented
                // detector misses ~0.5% of valid synthetic codes (finder-pattern false negatives).
                java.util.Map.of(com.google.zxing.DecodeHintType.PURE_BARCODE, Boolean.TRUE)).getText();
    }

    // ------------------------------------------------------------------ full journey

    @Test
    void quoteReserveDeclineRetryPayAndConfirmWithQr() throws Exception {
        Customer c = customerWithCar();
        LocalDateTime start = dayAt(10).plusMinutes(7); // any minute, not only quarter hours
        page.navigate("/customer/book.html");
        waitForApp();
        page.locator("#vehicleId option").first().waitFor(new Locator.WaitForOptions().setState(com.microsoft.playwright.options.WaitForSelectorState.ATTACHED));
        page.selectOption("#vehicleId", String.valueOf(c.vehicleId()));
        fillTimes(start, start.plusHours(2));
        page.click("#booking-form button[type=submit]");
        Locator total = page.locator("[data-total]");
        total.waitFor();

        // The displayed total is exactly the server's quotation.
        @SuppressWarnings("unchecked")
        Map<String, Object> quote = (Map<String, Object>) page.evaluate("""
                async ([vehicleId, s, e]) => { const { api } = await import('/js/api.js');
                  return await api.post('/api/bookings/quote', { vehicleId, startTime: s, endTime: e }); }""",
                List.of((int) c.vehicleId(), start.toString(), start.plusHours(2).toString()));
        @SuppressWarnings("unchecked")
        Object serverTotal = ((Map<String, Object>) quote.get("price")).get("total");
        assertThat(total.getAttribute("data-total")).isEqualTo(serverTotal.toString());
        assertThat(total.textContent()).isEqualTo("₹80.00");
        assertThat(page.locator("[data-availability]").getAttribute("data-availability")).isEqualTo("available");
        assertThat(page.locator("[data-cancellation]").textContent()).startsWith("Free cancellation until");
        assertThat(page.locator("[data-quote]").textContent()).contains("Assigned automatically");
        assertThat(page.locator("select[name=slot], [name=slotId]").count()).as("customer never picks a slot").isZero();
        shotsAtAllWidths("book-quote");
        assertAccessible("book (quote)");

        // Changing the time invalidates the quote (no stale price can be reserved).
        pickTime("end", start.plusHours(3));
        assertThat(page.locator("[data-total]").count()).isZero();
        pickTime("end", start.plusHours(2));
        page.click("#booking-form button[type=submit]");
        page.locator("[data-reserve]").click();

        page.waitForURL(Pattern.compile(".*/customer/pay\\.html\\?ref=.+"));
        waitForApp();
        String ref = page.url().replaceAll(".*ref=", "");
        page.locator("[data-pay-state=open]").waitFor();
        String allocated = jdbc.queryForObject("""
                SELECT s.slot_number FROM bookings b JOIN parking_slots s ON s.slot_id = b.slot_id
                WHERE b.booking_reference = ?""", String.class, ref);
        assertThat(page.locator(".slot-chip").getAttribute("data-slot")).as("server-allocated slot").isEqualTo(allocated);
        assertThat(page.locator(".pay-countdown").textContent()).matches("0[0-5]:[0-5]\\d");
        assertThat(status(ref)).isEqualTo("PENDING_PAYMENT");
        // The countdown runs against the server's holdExpiresAt.
        String shown = page.locator(".pay-countdown").textContent();
        page.waitForFunction("t => document.querySelector('.pay-countdown').textContent !== t", shown);
        double secondsLeft = ((Number) page.evaluate(
                "() => (new Date(document.querySelector('.pay-countdown').dataset.holdExpires) - Date.now()) / 1000")).doubleValue();
        assertThat(secondsLeft).isBetween(200.0, 300.0);
        shotsAtAllWidths("pay");
        assertAccessible("pay");

        // Declined payment: hold stays open with the SAME expiry; nothing is confirmed.
        String expiresBefore = page.locator(".pay-countdown").getAttribute("data-hold-expires");
        Object dbExpiryBefore = jdbc.queryForObject("SELECT hold_expires_at FROM bookings WHERE booking_reference = ?", Object.class, ref);
        page.check("input[value=FAILURE]");
        page.click("[data-pay]");
        page.locator("[data-pay-failed='1']").waitFor();
        assertThat(page.locator("[data-pay-result]").textContent()).contains("Payment declined").contains("still held");
        assertThat(status(ref)).isEqualTo("PENDING_PAYMENT");
        assertThat(page.locator(".pay-countdown").getAttribute("data-hold-expires")).isEqualTo(expiresBefore);
        assertThat(jdbc.queryForObject("SELECT hold_expires_at FROM bookings WHERE booking_reference = ?", Object.class, ref))
                .as("a retry never extends the hold").isEqualTo(dbExpiryBefore);
        assertThat(page.locator("[data-confirm-state]").count()).isZero();
        shot("f3-pay-declined-desktop");

        // Retry succeeds -> confirmation with QR.
        page.check("input[value=SUCCESS]");
        page.click("[data-pay]");
        page.waitForURL(Pattern.compile(".*/customer/confirmation\\.html\\?ref=" + Pattern.quote(ref) + "$"));
        waitForApp();
        page.locator("[data-confirm-state=confirmed]").waitFor();
        assertThat(page.locator("h1").textContent()).isEqualTo("Booking confirmed");
        assertThat(page.locator("[data-reference]").textContent()).isEqualTo(ref);
        page.waitForFunction("() => document.querySelector('img[data-qr]').naturalWidth > 0");
        assertThat(status(ref)).isEqualTo("CONFIRMED");
        assertThat(jdbc.queryForList("SELECT p.payment_status FROM payments p JOIN bookings b ON b.booking_id = p.booking_id "
                + "WHERE b.booking_reference = ? ORDER BY p.payment_id", String.class, ref)).containsExactly("FAILED", "SUCCESS");
        assertThat(jdbc.queryForObject("SELECT COUNT(DISTINCT idempotency_key) FROM payments p JOIN bookings b "
                + "ON b.booking_id = p.booking_id WHERE b.booking_reference = ?", Integer.class, ref)).isEqualTo(2);

        // The QR (fetched with the same session) encodes only the reference.
        APIResponse png = context.request().get("/api/bookings/" + ref + "/qr");
        assertThat(png.status()).isEqualTo(200);
        assertThat(png.headers().get("cache-control")).contains("no-store");
        assertThat(decodeQr(png.body())).isEqualTo(ref);
        shotsAtAllWidths("confirmation");
        assertAccessible("confirmation");
        assertCleanConsoleAndNetwork("booking journey");
    }

    @Test
    void doubleSubmittingPaymentChargesOnce() {
        Customer c = customerWithCar();
        String ref = holdOnly(c, dayAt(9), 1);
        page.navigate("/customer/pay.html?ref=" + ref);
        waitForApp();
        page.locator("[data-pay]").waitFor();
        // Two clicks in the same task, before any response can arrive.
        page.evaluate("() => { const b = document.querySelector('[data-pay]'); b.click(); b.click(); "
                + "document.querySelector('[data-pay-form]').requestSubmit(); }");
        page.waitForURL(Pattern.compile(".*/customer/confirmation\\.html.*"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM payments p JOIN bookings b ON b.booking_id = p.booking_id "
                + "WHERE b.booking_reference = ?", Integer.class, ref)).isEqualTo(1);
    }

    // ------------------------------------------------------------------ hold expiry

    @Test
    void holdCountdownExpiresOnTheClientAndTheServerRefusesLatePayment() throws Exception {
        Customer c = customerWithCar();
        // (a) The countdown reaches zero: the page switches to the expired state.
        String first = holdOnly(c, dayAt(11), 2);
        jdbc.update("UPDATE bookings SET hold_expires_at = now() + interval '4 seconds' WHERE booking_reference = ?", first);
        page.navigate("/customer/pay.html?ref=" + first);
        waitForApp();
        page.locator("[data-pay-state=open]").waitFor();
        page.locator("[data-pay-state=expired]").waitFor(new Locator.WaitForOptions().setTimeout(15000));
        assertThat(page.locator("[data-pay-state=expired]").textContent())
                .contains("Your payment hold has expired").contains("No payment was taken");
        assertThat(page.locator("[data-pay-state=expired] a").getAttribute("href")).isEqualTo("/customer/book.html?vehicle=" + c.vehicleId());
        shotsAtAllWidths("pay-expired");

        // (b) The page still shows time left, but the server's hold has ended: 410 is shown.
        String second = holdOnly(c, dayAt(14), 2);
        page.navigate("/customer/pay.html?ref=" + second);
        waitForApp();
        page.locator("[data-pay-state=open]").waitFor();
        Thread.sleep(1100);
        jdbc.update("UPDATE bookings SET hold_expires_at = now() - interval '1 second' WHERE booking_reference = ?", second);
        page.click("[data-pay]");
        page.locator("[data-pay-state=expired]").waitFor();
        assertThat(page.locator("[data-pay-state=expired]").textContent()).containsIgnoringCase("expired");
        assertThat(status(second)).isEqualTo("PAYMENT_EXPIRED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM payments p JOIN bookings b ON b.booking_id = p.booking_id "
                + "WHERE b.booking_reference = ? AND p.payment_status = 'SUCCESS'", Integer.class, second)).isZero();
        forgiveFailures(410, "/payments");
        assertCleanConsoleAndNetwork("hold expiry");
    }

    @Test
    void releasingAHoldFreesTheSlotWithoutPayment() {
        Customer c = customerWithCar();
        String ref = holdOnly(c, dayAt(8), 1);
        page.navigate("/customer/pay.html?ref=" + ref);
        waitForApp();
        page.locator("[data-release]").click();
        page.locator(".modal.show[role=dialog] .btn-danger").click();
        page.locator("[data-pay-state=expired]").waitFor();
        assertThat(page.locator("[data-pay-state=expired]").textContent()).contains("This hold was released");
        assertThat(status(ref)).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM payments p JOIN bookings b ON b.booking_id = p.booking_id "
                + "WHERE b.booking_reference = ?", Integer.class, ref)).isZero();
    }

    // ------------------------------------------------------------------ history

    @Test
    void historyFiltersAndPaginates() {
        Customer c = customerWithCar();
        LocalDateTime base = dayAt(0);
        List<String> confirmed = new java.util.ArrayList<>();
        for (int i = 0; i < 11; i++) {
            confirmed.add(confirmedBooking(c, base.plusHours(2L * i), 1));
        }
        String cancelled = confirmed.get(0);
        page.evaluate("async (ref) => { const { api } = await import('/js/api.js'); await api.post(`/api/bookings/${ref}/cancel`); }", cancelled);
        String released = holdOnly(c, base.plusHours(23), 1);
        page.evaluate("async (ref) => { const { api } = await import('/js/api.js'); await api.post(`/api/bookings/${ref}/release-hold`); }", released);

        page.navigate("/customer/bookings.html");
        waitForApp();
        page.locator("#booking-rows tr[data-booking]").first().waitFor();
        assertThat(page.locator("#booking-rows tr[data-booking]").count()).isEqualTo(10);
        assertThat(page.locator("[data-pagination]").textContent()).contains("11 results");
        shotsAtAllWidths("bookings");
        assertAccessible("bookings");

        page.locator("[data-pagination] button[aria-label='Page 2']").click();
        page.waitForFunction("() => document.querySelectorAll('#booking-rows tr[data-booking]').length === 1");
        assertThat(page.url()).endsWith("?page=1");

        page.locator("[data-filter=UPCOMING]").click();
        page.waitForFunction("() => document.querySelector('[data-pagination]').textContent.includes('10 results')");
        assertThat(page.url()).endsWith("?status=UPCOMING");
        assertThat(page.locator("[data-filter=UPCOMING]").getAttribute("aria-pressed")).isEqualTo("true");

        page.locator("[data-filter=CANCELLED]").click();
        page.waitForFunction("r => [...document.querySelectorAll('#booking-rows tr[data-booking]')].map(t => t.dataset.booking).join() === r", cancelled);
        assertThat(page.locator("#booking-rows").textContent()).contains("Cancelled");

        page.locator("[data-filter=ABANDONED]").click();
        page.waitForFunction("r => [...document.querySelectorAll('#booking-rows tr[data-booking]')].map(t => t.dataset.booking).join() === r", released);
        assertThat(page.locator("#booking-rows").textContent()).contains("Released");

        page.locator("[data-filter=NO_SHOW]").click();
        page.locator("#booking-rows .empty-state").waitFor();
        assertThat(page.locator("#booking-rows").textContent()).contains("No missed bookings");

        // The filter survives a reload (kept in the URL).
        page.reload();
        waitForApp();
        page.locator("#booking-rows .empty-state").waitFor();
        assertThat(page.locator("[data-filter=NO_SHOW]").getAttribute("aria-pressed")).isEqualTo("true");
        assertCleanConsoleAndNetwork("history");
    }

    // ------------------------------------------------------------------ details & cancellation

    @Test
    void cancellingAnEligibleBookingRefundsInFull() {
        Customer c = customerWithCar();
        String ref = confirmedBooking(c, dayAt(12), 2);
        page.navigate("/customer/booking.html?ref=" + ref);
        waitForApp();
        page.locator("[data-cancel-policy=open]").waitFor();
        assertThat(page.locator("table[data-payments]").textContent()).contains("Successful").contains("₹80.00");
        assertThat(page.locator("[data-slot]").first().getAttribute("data-slot")).isNotEmpty();
        shotsAtAllWidths("details");
        assertAccessible("details");

        page.locator("[data-cancel]").click();
        Locator dialog = page.locator(".modal.show[role=dialog]");
        dialog.waitFor();
        assertThat(dialog.textContent()).contains("₹80.00 refunded in full");
        page.fill("#cancel-reason", "Plans changed");
        shot("f3-details-cancel-dialog-desktop");
        dialog.locator(".btn-danger").click();

        page.locator("[data-refund-status=SUCCESS]").waitFor();
        assertThat(page.locator("[data-refund-status]").textContent())
                .contains("₹80.00 refund").contains("Refunded in full");
        assertThat(page.locator("h1").textContent()).contains("Cancelled");
        assertThat(page.locator("[data-cancel]").count()).isZero();
        assertThat(status(ref)).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("""
                SELECT r.refund_status || '/' || r.amount::text FROM refunds r JOIN payments p ON p.payment_id = r.payment_id
                JOIN bookings b ON b.booking_id = p.booking_id WHERE b.booking_reference = ?""", String.class, ref))
                .isEqualTo("SUCCESS/80.00");
        assertThat(page.locator("dl").first().textContent()).contains("Plans changed");
        shotsAtAllWidths("details-cancelled");
        assertCleanConsoleAndNetwork("cancellation");
    }

    @Test
    void cancellationIsClosedInsideTwoHoursOfTheStart() {
        Customer c = customerWithCar();
        // The earliest bookable start (>= 30 min ahead) is inside the 2-hour window.
        LocalDateTime now = LocalDateTime.now(IST);
        LocalDateTime start = now.plusMinutes(45).truncatedTo(ChronoUnit.HOURS)
                .plusMinutes(15L * ((now.plusMinutes(45).getMinute() + 14) / 15));
        page.navigate("/customer/book.html");
        waitForApp();
        page.selectOption("#vehicleId", String.valueOf(c.vehicleId()));
        fillTimes(start, start.plusHours(1));
        page.click("#booking-form button[type=submit]");
        page.locator("[data-cancellation]").waitFor();
        assertThat(page.locator("[data-cancellation]").textContent()).contains("cannot be cancelled once paid");

        String ref = confirmedBooking(c, start, 1);
        page.navigate("/customer/booking.html?ref=" + ref);
        waitForApp();
        page.locator("[data-cancel-policy=closed]").waitFor();
        assertThat(page.locator("[data-cancel=closed]").isDisabled()).isTrue();
        assertThat(page.locator("[data-cancel-policy=closed]").textContent()).contains("Cancellation closed at");
        shot("f3-details-cancel-closed-desktop");

        // The server enforces it too.
        Object result = page.evaluate("""
                async (ref) => { const { api } = await import('/js/api.js');
                  try { await api.post(`/api/bookings/${ref}/cancel`); return 'cancelled'; }
                  catch (e) { return e.status + ' ' + e.message; } }""", ref);
        assertThat(result).isEqualTo("422 Bookings can only be cancelled up to 2 hours before the start time.");
        assertThat(status(ref)).isEqualTo("CONFIRMED");
    }

    // ------------------------------------------------------------------ states & protection

    @Test
    void bookingNeedsAnActiveVehicleAndAnOpenHoldIsSurfaced() {
        signInNewCustomer("No Vehicle");
        page.navigate("/customer/book.html");
        waitForApp();
        page.locator("[data-form-host] .empty-state").waitFor();
        assertThat(page.locator("[data-form-host]").textContent()).contains("Add a vehicle first");

        Customer c = customerWithCar();
        String ref = holdOnly(c, dayAt(16), 1);
        page.navigate("/customer/book.html");
        waitForApp();
        page.locator("[data-hold-banner='" + ref + "']").waitFor();
        // A second hold is refused by the server; the page explains it.
        page.selectOption("#vehicleId", String.valueOf(c.vehicleId()));
        LocalDateTime other = dayAt(9);
        fillTimes(other, other.plusHours(1));
        page.click("#booking-form button[type=submit]");
        page.locator("[data-reserve]").click();
        page.locator("[data-reserve-error]").waitFor();
        assertThat(page.locator("[data-reserve-error]").textContent()).contains("An active payment hold already exists");
    }

    @Test
    void bookingPagesAreOwnerOnlyRoleGuardedAndCsrfProtected() {
        Customer owner = customerWithCar();
        String ref = confirmedBooking(owner, dayAt(13), 1);

        // Another customer cannot see it (404, nothing leaked).
        context.clearCookies();
        signInNewCustomer("Someone Else");
        page.navigate("/customer/booking.html?ref=" + ref);
        waitForApp();
        page.locator("[data-detail] .empty-state").waitFor();
        assertThat(page.locator("[data-detail]").textContent()).contains("Booking not found");
        assertThat(context.request().get("/api/bookings/" + ref + "/qr").status()).isEqualTo(404);

        // Writes without the CSRF header are refused.
        assertThat(((Number) page.evaluate("""
                async () => (await fetch('/api/bookings/quote', { method: 'POST', headers: { 'Content-Type': 'application/json' },
                  body: JSON.stringify({ vehicleId: 1, startTime: '2030-01-01T10:00', endTime: '2030-01-01T11:00' }) })).status""")).intValue())
                .isEqualTo(403);

        // Admins are kept out of the customer flow; anonymous visitors must sign in first.
        context.clearCookies();
        signInAdmin();
        page.navigate("/customer/book.html");
        page.waitForURL(Pattern.compile(".*/admin/index\\.html$"));
        clearSession(); // see AbstractUiTest#clearSession: avoids the 401-redirect race
        page.navigate("/customer/pay.html?ref=" + ref);
        page.waitForURL(Pattern.compile(".*/login\\.html\\?next=%2Fcustomer%2Fpay\\.html%3Fref%3D" + Pattern.quote(ref) + "$"));
    }
}
