package com.parkit.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.options.FilePayload;
import com.microsoft.playwright.options.WaitForSelectorState;
import com.parkit.service.CameraImages;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * F5 arrival desk in a real browser (Edge) against the real application and a disposable database.
 * Bookings are inserted at times relative to the real clock (on the 15-minute grid) so that the
 * server's own rules decide every state. QR scanning uses Chromium's fake camera playing a Y4M video
 * of the server's QR code, distorted like a tablet camera sees a phone screen; photo upload uses a
 * distorted JPEG. Neither uses a pure-barcode shortcut: the page decodes with the vendored jsQR.
 */
class AdminDeskUiTest extends AbstractUiTest {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final Path CAMERA = Path.of("target", "fake-camera.y4m").toAbsolutePath();

    private final List<Long> deactivatedBikeSlots = new ArrayList<>();
    private String scanRef;

    /** Launches Edge with a fake camera; the video shows a booking created first, before launch. */
    @Override
    @BeforeAll
    void launchBrowser() throws Exception {
        Files.createDirectories(SHOTS);
        scanRef = booking(newSlot("CAR"), "CAR", "CONFIRMED", grid(15), grid(135));
        Random rnd = new Random(5);
        BufferedImage qr = CameraImages.serverQr(scanRef);
        List<BufferedImage> frames = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            frames.add(emptyDesk());       // the camera starts on an empty desk for 3 s
        }
        for (int i = 0; i < 16; i++) {
            frames.add(CameraImages.frame(qr, rnd, 640, 480));
        }
        Files.write(CAMERA, CameraImages.y4m(frames, 10));
        Files.write(SHOTS.resolve("desk-camera-frame.jpg"), CameraImages.jpeg(frames.get(32), 0.9f));
        playwright = Playwright.create();
        browser = playwright.chromium().launch(new BrowserType.LaunchOptions().setChannel("msedge").setHeadless(true)
                .setArgs(List.of("--use-fake-ui-for-media-stream", "--use-fake-device-for-media-stream",
                        "--use-file-for-fake-video-capture=" + CAMERA)));
    }

    @AfterEach
    void restore() {
        jdbc.update("""
                UPDATE facility_settings SET facility_name = 'ParkIt', opening_time = TIME '00:00',
                       closing_time = TIME '00:00', open_24_hours = TRUE WHERE setting_id = 1""");
        for (long id : deactivatedBikeSlots) {
            jdbc.update("UPDATE parking_slots SET operational_status = 'ACTIVE' WHERE slot_id = ?", id);
        }
        deactivatedBikeSlots.clear();
    }

    // ------------------------------------------------------------------ data

    private static BufferedImage emptyDesk() {
        BufferedImage img = new BufferedImage(640, 480, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(new Color(120, 118, 112));
        g.fillRect(0, 0, 640, 480);
        g.dispose();
        return img;
    }

    /** Now rounded down to the 15-minute grid, plus {@code minutes}. */
    private static Instant grid(long minutes) {
        long now = Instant.now().getEpochSecond();
        return Instant.ofEpochSecond(now / 900 * 900).plus(Duration.ofMinutes(minutes));
    }

    private long newSlot(String type) {
        int sort = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order), 0) + 1 FROM parking_slots", Integer.class);
        return jdbc.queryForObject("""
                INSERT INTO parking_slots (slot_number, sort_order, vehicle_type) VALUES (?, ?, ?) RETURNING slot_id""",
                Long.class, "K-" + UUID.randomUUID().toString().substring(0, 5).toUpperCase(), sort, type);
    }

    /** A booking row in {@code status} (constraint-consistent), with a successful booking payment once paid. */
    private String booking(long slotId, String type, String status, Instant start, Instant end) {
        long customer = jdbc.queryForObject("""
                INSERT INTO users (name, email, password_hash, phone) VALUES ('Desk Customer', ?, 'x', '9876543210')
                RETURNING user_id""", Long.class, uniqueEmail());
        long vehicle = jdbc.queryForObject("""
                INSERT INTO vehicles (user_id, registration_number, vehicle_type) VALUES (?, ?, ?) RETURNING vehicle_id""",
                Long.class, customer, uniqueRegistration(), type);
        boolean paid = List.of("CONFIRMED", "CHECKED_IN", "COMPLETED", "NO_SHOW").contains(status);
        String ref = "D" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        long id = jdbc.queryForObject("""
                INSERT INTO bookings (booking_reference, user_id, vehicle_id, slot_id, created_by_user_id,
                    scheduled_start, scheduled_end, hold_expires_at, confirmed_at, actual_check_in,
                    hourly_rate_snapshot, daily_rate_snapshot, booking_amount, booking_status)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 40, 200, 80, ?) RETURNING booking_id""", Long.class,
                ref, customer, vehicle, slotId, customer, ts(start), ts(end), ts(start.minus(Duration.ofHours(2))),
                paid ? ts(start.minus(Duration.ofHours(1))) : null, status.equals("CHECKED_IN") ? ts(start) : null, status);
        if (paid) {
            jdbc.update("""
                    INSERT INTO payments (booking_id, payment_type, payment_method, amount, payment_status, idempotency_key,
                                          transaction_reference, completed_at)
                    VALUES (?, 'BOOKING', 'ONLINE_SIMULATED', 80, 'SUCCESS', ?, ?, ?)""",
                    id, UUID.randomUUID().toString(), "TX-" + UUID.randomUUID(), ts(start.minus(Duration.ofHours(1))));
        }
        return ref;
    }

    private static Timestamp ts(Instant i) {
        return Timestamp.from(i);
    }

    private String status(String ref) {
        return jdbc.queryForObject("SELECT booking_status FROM bookings WHERE booking_reference = ?", String.class, ref);
    }

    private boolean startsToday(Instant start) {
        return start.atZone(IST).toLocalDate().equals(LocalDate.now(IST));
    }

    // ------------------------------------------------------------------ page helpers

    private void openDesk() {
        signInAdmin();
        open("/admin/desk.html");
        page.locator("[data-today] [data-tab=arrivals]").waitFor();
    }

    private Locator resultCard(String ref) {
        return page.locator("[data-result] [data-booking='" + ref + "']");
    }

    private void verify(String ref) {
        page.locator("#desk-ref").fill(ref);
        page.locator("[data-action=verify]").click();
        resultCard(ref).waitFor();
        page.locator("[data-result][aria-busy=false]").waitFor();
    }

    private void waitStatus(String ref, String status) {
        page.locator("[data-result] [data-booking='" + ref + "'][data-status=" + status + "]").waitFor();
    }

    private void confirm() {
        page.locator(".modal.show .modal-footer .btn:not([data-bs-dismiss])").click();
        page.locator(".modal").waitFor(new Locator.WaitForOptions().setState(WaitForSelectorState.DETACHED));
    }

    private void shotsAtTabletWidths(String name) {
        int[][] sizes = {{768, 1024}, {1024, 768}, {375, 812}, {1280, 800}};
        String[] names = {"tablet-portrait", "tablet-landscape", "mobile", "desktop"};
        for (int i = 0; i < sizes.length; i++) {
            page.setViewportSize(sizes[i][0], sizes[i][1]);
            assertNoHorizontalOverflow(name + " " + names[i]);
            shot(name + "-" + names[i]);
        }
        page.setViewportSize(1280, 800);
        assertThat(page.locator("main").innerText()).as(name + " raw values")
                .doesNotContain("undefined").doesNotContain("NaN").doesNotContainPattern("\\bnull\\b");
    }

    // ------------------------------------------------------------------ check-in and check-out

    @Test
    void manualReferenceCheckInThenCheckOutWithoutOverstay() {
        Instant start = grid(15);
        String ref = booking(newSlot("CAR"), "CAR", "CONFIRMED", start, grid(135));
        openDesk();
        if (startsToday(start)) {
            page.locator("[data-today] [data-row='" + ref + "']").waitFor(new Locator.WaitForOptions().setState(WaitForSelectorState.ATTACHED));
        }
        verify(ref);
        assertThat(page.locator("[data-verdict=can-check-in]").isVisible()).isTrue();
        assertThat(resultCard(ref).textContent()).contains("Desk Customer").contains("Paid").contains("Check-in window");
        shotsAtTabletWidths("desk-verified");
        assertAccessible("desk verified");

        // Double tap: the button is disabled while the request runs, so only one check-in is sent.
        AtomicInteger posts = new AtomicInteger();
        page.onRequest(r -> {
            if (r.method().equals("POST") && r.url().endsWith("/check-in")) {
                posts.incrementAndGet();
            }
        });
        page.locator("[data-action=check-in]").dblclick();
        waitStatus(ref, "CHECKED_IN");
        assertThat(posts.get()).as("check-in requests").isEqualTo(1);
        page.locator(".toast:has-text('Checked in')").first().waitFor();
        assertThat(status(ref)).isEqualTo("CHECKED_IN");
        page.locator("[data-today] [data-tab=parked]").click();
        page.locator("[data-today] #today-parked [data-row='" + ref + "']").waitFor();

        page.locator("[data-action=check-out]").click();
        shot("desk-check-out-confirm");
        confirm();
        waitStatus(ref, "COMPLETED");
        page.locator(".toast:has-text('No overstay')").waitFor();
        assertThat(page.locator("[data-action=collect-overstay]").count()).isZero();
        assertThat(status(ref)).isEqualTo("COMPLETED");
        assertCleanConsoleAndNetwork("check-in and check-out");
    }

    @Test
    void earlyNotYetOpenNoShowExpiredAndUnknownReferencesAreExplained() {
        String early = booking(newSlot("CAR"), "CAR", "CONFIRMED", grid(75), grid(195));
        String noShow = booking(newSlot("CAR"), "CAR", "CONFIRMED", grid(-30), grid(90));
        String expired = booking(newSlot("CAR"), "CAR", "PAYMENT_EXPIRED", grid(60), grid(120));
        openDesk();

        verify(early);
        assertThat(page.locator("[data-verdict=CONFIRMED]").textContent()).contains("Check-in has not opened yet");
        assertThat(resultCard(early).textContent()).contains("Check-in window");
        assertThat(page.locator("[data-action=check-in]").count()).isZero();

        verify(noShow);
        assertThat(page.locator("[data-verdict=CONFIRMED]").textContent()).contains("no-show");
        assertThat(page.locator("[data-action=check-in]").count()).isZero();
        shot("desk-no-show");

        verify(expired);
        assertThat(page.locator("[data-verdict=PAYMENT_EXPIRED]").isVisible()).isTrue();
        assertThat(resultCard(expired).textContent()).contains("Payment expired");
        assertThat(page.locator("[data-desk-actions]").count()).isZero();

        page.locator("#desk-ref").fill("NO-SUCH-REF");
        page.locator("[data-action=verify]").click();
        page.locator("[data-verify-error=not-found]").waitFor();
        forgiveFailures(404, "/api/admin/bookings/NO-SUCH-REF");

        // Empty input is caught before any request.
        page.locator("#desk-ref").fill("");
        page.locator("[data-action=verify]").click();
        assertThat(page.locator("#desk-ref").getAttribute("class")).contains("is-invalid");
        assertAccessible("desk explanations");
        assertCleanConsoleAndNetwork("explanations");
    }

    @Test
    void lateCheckInAttemptIsCommittedAsNoShowByTheServer() {
        Instant start = grid(15);
        String ref = booking(newSlot("CAR"), "CAR", "CONFIRMED", start, grid(135));
        openDesk();
        verify(ref);
        page.locator("[data-action=check-in]").waitFor();
        // Time passes at the desk: the customer is now past the late-arrival deadline.
        jdbc.update("""
                UPDATE bookings SET scheduled_start = ?, scheduled_end = ?, confirmed_at = ? WHERE booking_reference = ?""",
                ts(grid(-30)), ts(grid(90)), ts(grid(-90)), ref);
        page.locator("[data-action=check-in]").click();
        page.locator(".toast:has-text('no-show')").waitFor();
        waitStatus(ref, "NO_SHOW");
        assertThat(status(ref)).isEqualTo("NO_SHOW");
        page.locator("[data-today] [data-tab=no-shows]").click();
        if (startsToday(grid(-30))) {
            page.locator("#today-no-shows [data-row='" + ref + "']").waitFor();
        }
        forgiveFailures(422, "/check-in");
        assertCleanConsoleAndNetwork("late check-in");
    }

    @Test
    void facilityClosedIsShownAndBlocksCheckIn() {
        String ref = booking(newSlot("CAR"), "CAR", "CONFIRMED", grid(15), grid(135));
        int hour = ZonedDateTime.now(IST).getHour();
        int open = hour <= 19 ? hour + 2 : 1;
        jdbc.update("""
                UPDATE facility_settings SET opening_time = make_time(?, 0, 0), closing_time = make_time(?, 0, 0),
                       open_24_hours = FALSE WHERE setting_id = 1""", open, open + 1);
        openDesk();
        verify(ref);
        assertThat(page.locator("[data-verdict=CONFIRMED]").textContent()).contains("The facility is closed");
        assertThat(resultCard(ref).textContent()).contains("Closed now");
        assertThat(page.locator("[data-action=check-in]").count()).isZero();
        assertCleanConsoleAndNetwork("facility closed");
    }

    // ------------------------------------------------------------------ overstay

    @Test
    void overstayingVehicleIsCheckedOutAndThePenaltyCollectedOnce() {
        String ref = booking(newSlot("CAR"), "CAR", "CHECKED_IN", grid(-180), grid(-60));
        openDesk();
        page.locator("[data-today] [data-tab=parked]").click();
        Locator row = page.locator("#today-parked [data-row='" + ref + "']");
        row.waitFor();
        assertThat(row.locator("[data-overdue]").isVisible()).isTrue();
        row.locator("[data-open]").click();
        waitStatus(ref, "CHECKED_IN");

        page.locator("[data-action=check-out]").click();
        confirm();
        waitStatus(ref, "COMPLETED");
        page.locator(".toast:has-text('overstay')").first().waitFor();
        assertThat(page.locator("[data-overstay=PENDING]").isVisible()).isTrue();
        assertThat(page.locator("[data-action=collect-overstay]").textContent()).contains("₹100.00");
        shotsAtTabletWidths("desk-overstay-due");

        page.locator("[data-action=collect-overstay]").click();
        confirm();
        page.locator("[data-overstay=SUCCESS]").waitFor();
        assertThat(page.locator("[data-action=collect-overstay]").count()).isZero();
        // Repeating the collection (e.g. a second desk) does not charge again.
        Object again = page.evaluate("""
                async (ref) => { const { api } = await import('/js/api.js');
                  return (await api.post(`/api/admin/bookings/${ref}/overstay-payment`, undefined, { as: 'response' })).status; }""", ref);
        assertThat(((Number) again).intValue()).isEqualTo(200);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM payments p JOIN bookings b ON b.booking_id = p.booking_id
                 WHERE b.booking_reference = ? AND p.payment_type = 'OVERSTAY' AND p.payment_status = 'SUCCESS'""",
                Integer.class, ref)).isEqualTo(1);
        assertAccessible("overstay");
        assertCleanConsoleAndNetwork("overstay");
    }

    // ------------------------------------------------------------------ reassignment

    @Test
    void overstayerInTheSlotMeansAutomaticReassignmentWhenAnotherSlotIsFree() {
        long slot = newSlot("CAR");
        newSlot("CAR"); // a free compatible slot
        booking(slot, "CAR", "CHECKED_IN", grid(-180), grid(-60));
        String ref = booking(slot, "CAR", "CONFIRMED", grid(15), grid(135));
        String original = jdbc.queryForObject("SELECT slot_number FROM parking_slots WHERE slot_id = ?", String.class, slot);
        openDesk();
        verify(ref);
        assertThat(page.locator("[data-verdict=can-check-in]").textContent()).contains("overstaying vehicle");
        page.locator("[data-action=check-in]").click();
        waitStatus(ref, "CHECKED_IN");
        page.locator(".toast:has-text('Reassigned from slot " + original + "')").waitFor();
        assertThat(page.locator("[data-result] [data-slot]").getAttribute("data-slot")).isNotEqualTo(original);
        assertCleanConsoleAndNetwork("automatic reassignment");
    }

    @Test
    void noFreeSlotLeadsToAReassignmentWaitThenCheckInAfterTheOverstayerLeaves() {
        long slot = newSlot("BIKE");
        deactivatedBikeSlots.addAll(jdbc.queryForList("""
                UPDATE parking_slots SET operational_status = 'INACTIVE'
                 WHERE vehicle_type = 'BIKE' AND operational_status = 'ACTIVE' AND slot_id <> ? RETURNING slot_id""",
                Long.class, slot));
        String overstayer = booking(slot, "BIKE", "CHECKED_IN", grid(-180), grid(-60));
        Instant start = grid(15);
        String ref = booking(slot, "BIKE", "CONFIRMED", start, grid(135));
        openDesk();
        verify(ref);

        page.locator("[data-action=check-in]").click();
        page.locator(".toast:has-text('Not done')").first().waitFor();
        forgiveFailures(409, "/check-in");
        page.locator("[data-action=start-wait]").waitFor();
        page.locator("[data-action=start-wait]").click();
        shot("desk-wait-confirm");
        confirm();
        page.locator("[data-wait-active]").waitFor();
        assertThat(page.locator("[data-wait-active] [role=timer]").textContent()).matches("1[0-5]:[0-5][0-9]|0[0-9]:[0-5][0-9]");
        assertThat(page.locator("[data-action=start-wait]").count()).as("only one wait").isZero();
        if (startsToday(start)) {
            page.locator("[data-today] [data-tab=waits]").click();
            page.locator("#today-waits [data-row='" + ref + "']").waitFor();
        }
        shotsAtTabletWidths("desk-wait");
        assertAccessible("reassignment wait");

        // The overstayer leaves; the waiting customer is then checked in.
        verify(overstayer);
        page.locator("[data-action=check-out]").click();
        confirm();
        waitStatus(overstayer, "COMPLETED");
        verify(ref);
        page.locator("[data-action=check-in]").click();
        waitStatus(ref, "CHECKED_IN");
        assertThat(status(ref)).isEqualTo("CHECKED_IN");
        assertCleanConsoleAndNetwork("reassignment wait");
    }

    // ------------------------------------------------------------------ QR

    @Test
    void cameraScanReadsADistortedQrCodeFromALiveVideo() {
        context.grantPermissions(List.of("camera"));
        openDesk();
        page.locator("[data-action=scan]").click();
        page.locator("[data-scanner]").waitFor();
        resultCard(scanRef).waitFor(new Locator.WaitForOptions().setTimeout(20_000));
        assertThat(page.locator("#desk-ref").inputValue()).isEqualTo(scanRef);
        assertThat(page.locator("[data-scanner]").isHidden()).as("camera stops after a read").isTrue();
        assertThat((Boolean) page.evaluate("() => document.querySelector('[data-scanner] video').srcObject === null")).isTrue();
        assertThat(page.locator("[data-scan-status]").textContent()).isEqualTo("QR code read.");
        shot("desk-scanned");
        assertCleanConsoleAndNetwork("camera scan");
    }

    @Test
    void photoUploadReadsADistortedQrCodeAndExplainsAPhotoWithoutOne() {
        String ref = booking(newSlot("CAR"), "CAR", "CONFIRMED", grid(15), grid(135));
        byte[] photo = CameraImages.jpeg(CameraImages.frame(CameraImages.serverQr(ref), new Random(11), 1280, 960), 0.8f);
        openDesk();
        page.locator("#desk-photo").setInputFiles(new FilePayload("qr-photo.jpg", "image/jpeg", photo));
        resultCard(ref).waitFor();
        assertThat(page.locator("#desk-ref").inputValue()).isEqualTo(ref);

        page.locator("#desk-photo").setInputFiles(new FilePayload("desk.jpg", "image/jpeg", CameraImages.jpeg(emptyDesk(), 0.8f)));
        page.locator("[data-scan-status]:has-text('No QR code was found')").waitFor();
        assertCleanConsoleAndNetwork("photo upload");
    }

    @Test
    void stoppingTheCameraReleasesIt() {
        context.grantPermissions(List.of("camera"));
        openDesk();
        // Stop before the QR frames arrive (the video starts on an empty desk).
        page.locator("[data-action=scan]").click();
        page.locator("[data-scan-status]:has-text('Scanning…')").waitFor();
        page.locator("[data-action=stop-scan]").click();
        assertThat(page.locator("[data-scanner]").isHidden()).isTrue();
        assertThat(page.locator("[data-scan-status]").textContent()).isEqualTo("Scanning stopped.");
        assertThat((Boolean) page.evaluate("() => document.querySelector('[data-scanner] video').srcObject === null")).isTrue();
        assertCleanConsoleAndNetwork("stop camera");
    }
}
