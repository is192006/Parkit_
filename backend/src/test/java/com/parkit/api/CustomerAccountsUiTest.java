package com.parkit.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.options.WaitForSelectorState;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Phase F2 browser tests: landing, registration, sign-in/out, customer dashboard,
 * profile and password, and vehicles — against the real API (Edge, Testcontainers).
 */
class CustomerAccountsUiTest extends AbstractUiTest {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    // ------------------------------------------------------------------ helpers

    private void waitForApp() {
        page.waitForFunction("() => !document.body.classList.contains('app-booting')");
    }

    private void fillRegistration(String name, String email, String phone, String password, String confirm) {
        page.fill("#name", name);
        page.fill("#email", email);
        page.fill("#phone", phone);
        page.fill("#password", password);
        page.fill("#confirmPassword", confirm);
    }

    private void submitLogin(String email, String password) {
        page.fill("#email", email);
        page.fill("#password", password);
        page.click("#login-form button[type=submit]");
    }

    private String fieldError(String field) {
        Locator error = page.locator("#" + field + "-error");
        error.waitFor();
        return error.textContent();
    }

    private String registerCustomerViaUi(String name) {
        String email = uniqueEmail();
        page.navigate("/register.html");
        fillRegistration(name, email, "98765 43210", PASSWORD, PASSWORD);
        page.click("#register-form button[type=submit]");
        page.waitForURL(Pattern.compile(".*/customer/index\\.html$"));
        waitForApp();
        forgiveFailures("/api/auth/me"); // the register page's signed-out check
        return email;
    }

    private int apiStatus(String js) {
        return ((Number) page.evaluate(js)).intValue();
    }

    // ------------------------------------------------------------------ landing

    @Test
    void landingShowsLiveFacilityRatesAndAccountActions() {
        for (int i = 0; i < VIEWPORTS.length; i++) {
            page.setViewportSize(VIEWPORTS[i][0], VIEWPORTS[i][1]);
            page.navigate("/");
            page.locator("[data-pricing] .price-card").first().waitFor();
            page.evaluate("() => document.fonts.ready");
            assertNoHorizontalOverflow("landing " + VIEWPORT_NAMES[i]);
            shot("f2-landing-" + VIEWPORT_NAMES[i]);
        }
        // Rates come from GET /api/facility (CAR and BIKE seed rates).
        assertThat(page.locator("[data-pricing] .price-card").count()).isEqualTo(2);
        assertThat(page.locator("[data-pricing]").textContent()).contains("₹").contains("/ hour");
        assertThat(page.locator("[data-facility-hours]").textContent()).isNotEqualTo("—");
        assertThat(page.locator("a[href='/register.html']").first().isVisible()).isTrue();

        forgiveFailures("/api/auth/me"); // signed-out visitor: expected 401
        assertCleanConsoleAndNetwork("landing");
        assertAccessible("landing");

        // Signed in: calls to action lead to the customer's own portal.
        signInNewCustomer("Landing Visitor");
        page.navigate("/");
        page.locator("[data-signed-in]:visible").first().waitFor();
        assertThat(page.locator("[data-signed-in]").first().getAttribute("href")).isEqualTo("/customer/index.html");
    }

    // ------------------------------------------------------------------ registration

    @Test
    void registrationCreatesACustomerAndSignsIn() {
        page.navigate("/register.html");
        page.evaluate("() => document.fonts.ready");
        for (int i = 0; i < VIEWPORTS.length; i++) {
            page.setViewportSize(VIEWPORTS[i][0], VIEWPORTS[i][1]);
            assertNoHorizontalOverflow("register " + VIEWPORT_NAMES[i]);
            shot("f2-register-" + VIEWPORT_NAMES[i]);
        }
        forgiveFailures("/api/auth/me");
        assertAccessible("register");

        String email = registerCustomerViaUi("Neha Gupta");
        assertThat(page.locator("h1").textContent()).isEqualTo("Welcome, Neha");
        // Always a CUSTOMER: the request has no role field.
        assertThat(jdbc.queryForObject("SELECT role FROM users WHERE lower(email) = lower(?)", String.class, email))
                .isEqualTo("CUSTOMER");
        forgiveFailures("/api/auth/me");
        assertCleanConsoleAndNetwork("registration");
    }

    @Test
    void registrationValidatesOnTheClientAndShowsServerErrors() {
        page.navigate("/register.html");
        page.click("#register-form button[type=submit]");
        assertThat(fieldError("name")).isEqualTo("Full name is required.");
        assertThat(fieldError("email")).isEqualTo("Email is required.");
        assertThat(fieldError("phone")).isEqualTo("Phone is required.");
        assertThat(fieldError("password")).isEqualTo("Password is required.");
        assertThat(page.evaluate("() => document.activeElement.id")).isEqualTo("name");
        assertThat(page.locator("#name").getAttribute("aria-invalid")).isEqualTo("true");

        fillRegistration("Asha Rao", "not-an-email", "12", "short", "different");
        page.click("#register-form button[type=submit]");
        assertThat(fieldError("email")).isEqualTo("Enter a valid email address.");
        assertThat(fieldError("phone")).startsWith("Enter a valid phone number");
        assertThat(fieldError("password")).startsWith("Use at least 8 characters");
        assertThat(fieldError("confirmPassword")).isEqualTo("Passwords do not match.");

        // Server-side: a taken email (409) is shown on the email field.
        String taken = uniqueEmail();
        page.evaluate("""
                async ([email, pw]) => { const { api } = await import('/js/api.js');
                  await api.post('/api/auth/register', { name: 'X', email, password: pw, phone: '9876543210' }); }""",
                List.of(taken, PASSWORD));
        fillRegistration("Asha Rao", taken, "9876543210", PASSWORD, PASSWORD);
        page.click("#register-form button[type=submit]");
        assertThat(fieldError("email")).isEqualTo("An account with this email already exists.");
        assertThat(page.url()).endsWith("/register.html");

        // The server's class-level password rule is reported as "passwordValid"; the page maps it.
        Object problem = page.evaluate("""
                async () => { const r = await fetch('/api/auth/register', { method: 'POST',
                  headers: { 'Content-Type': 'application/json', 'X-XSRF-TOKEN': decodeURIComponent(
                    document.cookie.split('; ').find((c) => c.startsWith('XSRF-TOKEN=')).split('=')[1]) },
                  body: JSON.stringify({ name: 'X', email: 'p' + Date.now() + '@example.com', password: 'short', phone: '9876543210' }) });
                  return { status: r.status, body: await r.json() }; }""");
        @SuppressWarnings("unchecked")
        Map<String, Object> p = (Map<String, Object>) problem;
        assertThat(((Number) p.get("status")).intValue()).isEqualTo(400);
        assertThat(p.get("body").toString()).contains("passwordValid");
    }

    // ------------------------------------------------------------------ sign in / out

    @Test
    void signInRejectsBadCredentialsThenRoutesEachRole() {
        String email = uniqueEmail();
        page.navigate("/login.html");
        page.evaluate("() => document.fonts.ready");
        for (int i = 0; i < VIEWPORTS.length; i++) {
            page.setViewportSize(VIEWPORTS[i][0], VIEWPORTS[i][1]);
            assertNoHorizontalOverflow("login " + VIEWPORT_NAMES[i]);
            shot("f2-login-" + VIEWPORT_NAMES[i]);
        }
        forgiveFailures("/api/auth/me");
        assertAccessible("login");

        // Empty form: client-side errors.
        page.click("#login-form button[type=submit]");
        assertThat(fieldError("email")).isEqualTo("Email is required.");

        // Wrong password: form-level alert, stays on the page, password cleared.
        page.evaluate("""
                async ([email, pw]) => { const { api } = await import('/js/api.js');
                  await api.post('/api/auth/register', { name: 'Ravi Kumar', email, password: pw, phone: '9876543210' }); }""",
                List.of(email, PASSWORD));
        submitLogin(email, "Wrong-password-1");
        Locator alert = page.locator("#login-form [data-form-alert]");
        alert.waitFor();
        assertThat(alert.getAttribute("role")).isEqualTo("alert");
        assertThat(alert.textContent()).contains("Invalid email or password.");
        assertThat(page.locator("#password").inputValue()).isEmpty();
        assertThat(page.url()).contains("/login.html");
        shot("f2-login-invalid-desktop");

        // Correct: customer lands in the customer portal.
        submitLogin(email, PASSWORD);
        page.waitForURL(Pattern.compile(".*/customer/index\\.html$"));
        waitForApp();

        // Signed in: visiting the login page goes straight back to the portal.
        page.navigate("/login.html");
        page.waitForURL(Pattern.compile(".*/customer/index\\.html$"));

        // Admin credentials land in the admin portal, even with a customer ?next= link.
        clearSession(); // see AbstractUiTest#clearSession: avoids the 401-redirect race
        page.navigate("/login.html?next=%2Fcustomer%2Fvehicles.html");
        submitLogin(ADMIN_EMAIL, ADMIN_PASSWORD);
        page.waitForURL(Pattern.compile(".*/admin/index\\.html$"));
    }

    @Test
    void signInReturnsToTheRequestedCustomerPageAndSignOutConfirms() {
        signInNewCustomer("Kiran Das");
        String email = (String) page.evaluate("async () => (await (await fetch('/api/auth/me')).json()).email");
        context.clearCookies();

        page.navigate("/customer/vehicles.html");
        page.waitForURL(Pattern.compile(".*/login\\.html\\?next=%2Fcustomer%2Fvehicles\\.html$"));
        assertThat(page.locator("[data-page-notice]").textContent()).contains("Please sign in to continue.");
        submitLogin(email, PASSWORD);
        page.waitForURL(Pattern.compile(".*/customer/vehicles\\.html$"));
        waitForApp();

        page.locator(".user-menu-toggle").click();
        page.locator("[data-action=logout]").click();
        page.waitForURL(Pattern.compile(".*/login\\.html\\?signedOut=1$"));
        assertThat(page.locator("[data-page-notice]").textContent()).contains("You have been signed out.");
        assertThat(apiStatus("async () => (await fetch('/api/auth/me')).status")).isEqualTo(401);
    }

    @Test
    void customerPagesAreGuardedAndRoleSeparated() {
        for (String path : List.of("/customer/index.html", "/customer/profile.html", "/customer/vehicles.html")) {
            page.navigate(path);
            page.waitForURL(Pattern.compile(".*/login\\.html\\?next=" + Pattern.quote(path.replace("/", "%2F")) + "$"));
        }
        signInAdmin();
        page.navigate("/customer/profile.html");
        page.waitForURL(Pattern.compile(".*/admin/index\\.html$"));
        assertThat(apiStatus("async () => (await fetch('/api/vehicles')).status")).isEqualTo(403);
    }

    // ------------------------------------------------------------------ dashboard

    @Test
    void dashboardShowsVehiclePromptThenAHoldWithCountdown() {
        registerCustomerViaUi("Meera Shah");
        page.locator("[data-dashboard] .alert-info").waitFor();
        assertThat(page.locator("[data-dashboard] .alert-info").textContent()).contains("Add your vehicle");
        assertThat(page.locator("[data-stat=Vehicles]").textContent()).isEqualTo("0");
        assertThat(page.locator("[data-dashboard]").textContent()).contains("No upcoming bookings");
        assertAccessible("dashboard (new customer)");
        shot("f2-dashboard-new-desktop");

        // A real payment hold, created through the existing API (the booking UI is F3).
        int sort = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order), 0) + 1 FROM parking_slots", Integer.class);
        jdbc.update("INSERT INTO parking_slots (slot_number, sort_order, vehicle_type) VALUES (?, ?, 'CAR')",
                "U-" + UUID.randomUUID().toString().substring(0, 6), sort);
        LocalDateTime start = LocalDateTime.now(IST).truncatedTo(ChronoUnit.HOURS).plusDays(1).withHour(10);
        page.evaluate("""
                async ([start, end]) => { const { api } = await import('/js/api.js');
                  const v = await api.post('/api/vehicles', { registrationNumber: 'KA01HOLD' + Math.floor(Math.random()*9000+1000),
                    vehicleType: 'CAR', electric: false, description: null });
                  await api.post('/api/bookings', { vehicleId: v.id, startTime: start, endTime: end }); }""",
                List.of(start.toString(), start.plusHours(2).toString()));

        for (int i = 0; i < VIEWPORTS.length; i++) {
            page.setViewportSize(VIEWPORTS[i][0], VIEWPORTS[i][1]);
            page.reload();
            waitForApp();
            page.locator("[data-hold]").waitFor();
            page.evaluate("() => document.fonts.ready");
            assertNoHorizontalOverflow("dashboard " + VIEWPORT_NAMES[i]);
            shot("f2-dashboard-hold-" + VIEWPORT_NAMES[i]);
        }
        String first = page.locator(".hold-countdown").textContent();
        assertThat(first).matches("0[0-5]:[0-5]\\d");
        page.waitForFunction("t => document.querySelector('.hold-countdown').textContent !== t", first);
        assertThat(page.locator("[data-stat=Vehicles]").textContent()).isEqualTo("1");
        assertThat(page.locator("[data-dashboard] .alert-info").count()).isZero();
        assertCleanConsoleAndNetwork("dashboard");
        assertAccessible("dashboard (hold)");
    }

    // ------------------------------------------------------------------ profile

    @Test
    void profileUpdatesNameAndPhoneAndRefreshesTheShell() {
        registerCustomerViaUi("Priya Nair");
        page.navigate("/customer/profile.html");
        waitForApp();
        page.locator("#name").waitFor();
        page.waitForFunction("() => document.getElementById('name').value === 'Priya Nair'");
        assertThat(page.locator("#email").getAttribute("readonly")).isNotNull();
        for (int i = 0; i < VIEWPORTS.length; i++) {
            page.setViewportSize(VIEWPORTS[i][0], VIEWPORTS[i][1]);
            page.evaluate("() => document.fonts.ready");
            assertNoHorizontalOverflow("profile " + VIEWPORT_NAMES[i]);
            shot("f2-profile-" + VIEWPORT_NAMES[i]);
        }
        assertAccessible("profile");

        page.fill("#phone", "12");
        page.click("#profile-form button[type=submit]");
        assertThat(fieldError("phone")).startsWith("Enter a valid phone number");

        page.fill("#name", "Priya N. Menon");
        page.fill("#phone", "+91 98450-12345");
        page.click("#profile-form button[type=submit]");
        page.locator(".toast.tone-success").waitFor();
        page.waitForFunction("() => document.querySelector('.user-menu-toggle').getAttribute('aria-label') === 'Account menu for Priya N. Menon'");

        page.reload();
        waitForApp();
        page.waitForFunction("() => document.getElementById('phone').value === '+91 98450-12345'");
        assertThat(page.locator("#name").inputValue()).isEqualTo("Priya N. Menon");
        assertCleanConsoleAndNetwork("profile");
    }

    @Test
    void passwordChangeValidatesAndTakesEffect() {
        String email = registerCustomerViaUi("Arjun Rao");
        page.navigate("/customer/profile.html");
        waitForApp();
        page.waitForFunction("() => document.getElementById('name').value !== ''");

        page.fill("#currentPassword", "Wrong-current-1");
        page.fill("#newPassword", "Brand-new-pass-1");
        page.fill("#confirmNewPassword", "Brand-new-pass-1");
        page.click("#password-form button[type=submit]");
        assertThat(fieldError("currentPassword")).isEqualTo("The current password is incorrect.");

        page.fill("#currentPassword", PASSWORD);
        page.fill("#newPassword", "short");
        page.fill("#confirmNewPassword", "other");
        page.click("#password-form button[type=submit]");
        assertThat(fieldError("newPassword")).startsWith("Use at least 8 characters");
        assertThat(fieldError("confirmNewPassword")).isEqualTo("Passwords do not match.");
        shot("f2-profile-password-errors-desktop");

        page.fill("#newPassword", "Brand-new-pass-1");
        page.fill("#confirmNewPassword", "Brand-new-pass-1");
        page.click("#password-form button[type=submit]");
        page.locator(".toast.tone-success").waitFor();
        assertThat(page.locator("#currentPassword").inputValue()).isEmpty();

        // The old password no longer works; the new one does.
        page.locator(".user-menu-toggle").click();
        page.locator("[data-action=logout]").click();
        page.waitForURL(Pattern.compile(".*/login\\.html\\?signedOut=1$"));
        submitLogin(email, PASSWORD);
        page.locator("#login-form [data-form-alert]").waitFor();
        submitLogin(email, "Brand-new-pass-1");
        page.waitForURL(Pattern.compile(".*/customer/index\\.html$"));
    }

    // ------------------------------------------------------------------ vehicles

    @Test
    void vehiclesCanBeAddedEditedAndDeactivated() {
        registerCustomerViaUi("Imran Khan");
        page.navigate("/customer/vehicles.html");
        waitForApp();
        page.locator("#vehicle-rows .empty-state").waitFor();
        assertThat(page.locator("#vehicle-rows").textContent()).contains("No vehicles yet");

        String plate = "KA05" + (1000 + (int) (Math.random() * 8999));
        // Add with spaces/hyphens: the server normalises the registration.
        page.click("[data-add-vehicle]");
        page.locator("#vehicle-modal.show").waitFor();
        page.waitForFunction("() => document.activeElement.id === 'registrationNumber'");
        page.fill("#registrationNumber", plate.substring(0, 4) + " - " + plate.substring(4));
        page.selectOption("#vehicleType", "CAR");
        page.check("#electric");
        page.fill("#description", "White hatchback");
        shot("f2-vehicles-add-modal-desktop");
        page.click("#vehicle-form button[type=submit]");
        page.locator("#vehicle-modal.show").waitFor(new Locator.WaitForOptions().setState(WaitForSelectorState.DETACHED));
        page.locator(".toast.tone-success").first().waitFor();
        Locator row = page.locator("#vehicle-rows tr", new com.microsoft.playwright.Page.LocatorOptions().setHasText(plate));
        row.waitFor();
        assertThat(row.textContent()).contains("EV").contains("White hatchback").contains("Active");

        // Duplicate registration: 409 shown on the field.
        page.click("[data-add-vehicle]");
        page.locator("#vehicle-modal.show").waitFor();
        page.fill("#registrationNumber", plate);
        page.click("#vehicle-form button[type=submit]");
        assertThat(fieldError("registrationNumber")).isEqualTo("A vehicle with this registration number is already registered.");
        // A bike cannot be electric: the switch is disabled for bikes.
        page.selectOption("#vehicleType", "BIKE");
        assertThat(page.locator("#electric").isDisabled()).isTrue();
        page.keyboard().press("Escape");
        page.locator("#vehicle-modal.show").waitFor(new Locator.WaitForOptions().setState(WaitForSelectorState.DETACHED));

        // Edit: registration is read-only; type and description change.
        row.locator("[data-edit]").click();
        page.locator("#vehicle-modal.show").waitFor();
        assertThat(page.locator("#registrationNumber").getAttribute("readonly")).isNotNull();
        page.selectOption("#vehicleType", "BIKE");
        page.fill("#description", "Blue scooter");
        page.click("#vehicle-form button[type=submit]");
        page.locator("#vehicle-modal.show").waitFor(new Locator.WaitForOptions().setState(WaitForSelectorState.DETACHED));
        page.waitForFunction("p => [...document.querySelectorAll('#vehicle-rows tr')].some(r => r.textContent.includes(p) && r.textContent.includes('Blue scooter') && r.textContent.includes('Bike'))", plate);
        page.locator(".modal-backdrop").waitFor(new Locator.WaitForOptions().setState(WaitForSelectorState.DETACHED));
        page.evaluate("() => document.querySelectorAll('.toast').forEach((t) => t.remove())");
        assertThat(row.textContent()).doesNotContain("EV");

        for (int i = 0; i < VIEWPORTS.length; i++) {
            page.setViewportSize(VIEWPORTS[i][0], VIEWPORTS[i][1]);
            assertNoHorizontalOverflow("vehicles " + VIEWPORT_NAMES[i]);
            shot("f2-vehicles-" + VIEWPORT_NAMES[i]);
        }
        page.setViewportSize(1280, 800);
        assertAccessible("vehicles");

        // Deactivate: confirmation, then hidden unless "Show deactivated".
        row.locator("[data-deactivate]").click();
        page.locator(".modal.show[role=dialog] .btn-danger").click();
        page.locator("#vehicle-rows .empty-state").waitFor();
        assertThat(page.locator("#vehicle-rows").textContent()).contains("1 deactivated vehicle");
        page.check("#show-inactive");
        row.waitFor();
        assertThat(row.textContent()).contains("Deactivated").contains("Read-only");
        assertThat(row.locator("[data-edit]").count()).isZero();
        forgiveFailures(409, "/api/vehicles"); // the deliberate duplicate registration
        assertCleanConsoleAndNetwork("vehicles");
    }

    // ------------------------------------------------------------------ session & CSRF

    @Test
    void expiredSessionOnAFormRedirectsAndWritesNeedTheCsrfHeader() {
        registerCustomerViaUi("Sana Iqbal");
        // A write without X-XSRF-TOKEN is refused even with a valid session.
        assertThat(apiStatus("""
                async () => (await fetch('/api/users/me', { method: 'PUT', headers: { 'Content-Type': 'application/json' },
                  body: JSON.stringify({ name: 'Hacked', phone: '9876543210' }) })).status""")).isEqualTo(403);
        assertThat(apiStatus("async () => (await (await fetch('/api/users/me')).json()).name === 'Sana Iqbal' ? 1 : 0"))
                .isEqualTo(1);

        page.navigate("/customer/profile.html");
        waitForApp();
        page.waitForFunction("() => document.getElementById('name').value !== ''");
        context.clearCookies(new com.microsoft.playwright.BrowserContext.ClearCookiesOptions().setName("JSESSIONID"));
        page.fill("#name", "Sana I.");
        page.click("#profile-form button[type=submit]");
        page.waitForURL(Pattern.compile(".*/login\\.html\\?next=%2Fcustomer%2Fprofile\\.html$"));
    }
}
