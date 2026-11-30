package com.parkit.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.options.WaitForSelectorState;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

/**
 * Phase F1 browser tests of the design system and application shells, in Microsoft
 * Edge (Playwright, channel msedge) against the real application on a random port
 * and a disposable Testcontainers database. Run with {@code ./mvnw verify -Pui}.
 * Screenshots are written to {@code target/ui-screenshots/}.
 */
class FrontendShellUiTest extends AbstractUiTest {

    // ------------------------------------------------------------------ style guide

    @Test
    void styleGuideRendersCleanlyAtEveryWidthWithLocalAssetsAndInter() {
        for (int i = 0; i < VIEWPORTS.length; i++) {
            page.setViewportSize(VIEWPORTS[i][0], VIEWPORTS[i][1]);
            open("/style-guide.html");
            assertThat((Boolean) page.evaluate("() => document.fonts.check('16px Inter')")).as("Inter loaded").isTrue();
            assertThat((Boolean) page.evaluate("() => typeof window.bootstrap?.Modal === 'function'")).isTrue();
            assertThat(page.locator("#sg-badges .status-badge").count()).isGreaterThanOrEqualTo(17);
            assertThat(page.locator("#sg-table-body tr").count()).isEqualTo(5);
            assertNoHorizontalOverflow("style guide " + VIEWPORT_NAMES[i]);
            assertSidebarIsNavy("style guide " + VIEWPORT_NAMES[i]);
            shot("style-guide-" + VIEWPORT_NAMES[i]);
        }
        // Every request stayed on this origin (offline-capable).
        assertCleanConsoleAndNetwork("style guide");
        assertAccessible("style guide");
    }

    @Test
    void styleGuideComponentsBehave() {
        open("/style-guide.html");
        // Validation errors are attached to the right fields and announced.
        page.locator("#sg-form button[type=submit]").click();
        assertThat(page.locator("#sg-name").getAttribute("aria-invalid")).isEqualTo("true");
        assertThat(page.locator("#sg-name-error").textContent()).isEqualTo("Name is required.");
        // Field errors only: no form-level alert; focus moves to the first invalid field,
        // whose description now includes its error (read out by screen readers).
        assertThat(page.locator("#sg-form [data-form-alert]").count()).isZero();
        assertThat(page.evaluate("() => document.activeElement.id")).isEqualTo("sg-name");
        assertThat(page.locator("#sg-name").getAttribute("aria-describedby")).contains("sg-name-error");
        page.locator("#sg-form-reset").click();
        assertThat(page.locator("#sg-form .is-invalid").count()).isZero();

        // Toast appears with role=status; error toast uses role=alert.
        page.locator("[data-sg-toast=success]").click();
        page.locator(".toast.tone-success[role=status]").waitFor();
        page.locator("[data-sg-toast=danger]").click();
        page.locator(".toast.tone-danger[role=alert]").waitFor();

        // Confirmation dialog: focus moves in, Escape cancels, focus returns to the opener.
        Locator opener = page.locator("#sg-confirm");
        opener.focus();
        page.keyboard().press("Enter");
        Locator dialog = page.locator(".modal.show[role=dialog]");
        dialog.waitFor();
        page.waitForFunction("() => document.activeElement.textContent.trim() === 'Cancel booking'");
        shot("style-guide-dialog");
        page.keyboard().press("Escape");
        dialog.waitFor(new Locator.WaitForOptions().setState(WaitForSelectorState.DETACHED));
        page.waitForFunction("() => document.activeElement.id === 'sg-confirm'");

        // Loading button shows a spinner, is disabled, then restores.
        Locator load = page.locator("#sg-loading-btn");
        load.click();
        assertThat(load.isDisabled()).isTrue();
        assertThat(load.getAttribute("aria-busy")).isEqualTo("true");
        page.waitForFunction("() => !document.getElementById('sg-loading-btn').disabled");
        assertThat(load.textContent().trim()).isEqualTo("Click to load");

        // Portal switch swaps the navigation.
        page.locator("label[for=sg-portal-admin]").click();
        assertThat(sidebar().getByText("Audit log").count()).isEqualTo(1);
        assertThat(sidebar().getByText("My bookings").count()).isZero();
        shot("style-guide-admin-shell-desktop");
        assertCleanConsoleAndNetwork("style guide interactions");
    }

    @Test
    void skipLinkAndKeyboardNavigationWork() {
        open("/style-guide.html");
        page.keyboard().press("Tab");
        assertThat(page.evaluate("() => document.activeElement.className")).isEqualTo("skip-link");
        page.waitForFunction("() => document.querySelector('.skip-link').getBoundingClientRect().top >= 0");
        page.keyboard().press("Enter");
        page.keyboard().press("Tab");
        assertThat((Boolean) page.evaluate("() => document.getElementById('main').contains(document.activeElement)"))
                .as("focus continues inside main after skip link").isTrue();

        // From the top, the sidebar links are reachable by Tab and show a visible focus ring.
        page.evaluate("() => document.activeElement.blur()");
        open("/style-guide.html");
        boolean reached = false;
        for (int i = 0; i < 12 && !reached; i++) {
            page.keyboard().press("Tab");
            reached = "bookings".equals(page.evaluate("() => document.activeElement.dataset?.nav"));
        }
        assertThat(reached).as("sidebar link reachable by keyboard").isTrue();
        String ring = (String) page.evaluate("() => getComputedStyle(document.activeElement).boxShadow");
        assertThat(ring).as("focus ring").isNotEqualTo("none");

        // User menu opens from the keyboard and closes with Escape, returning focus.
        page.locator(".user-menu-toggle").focus();
        page.keyboard().press("Enter");
        page.locator(".dropdown-menu.show").waitFor();
        assertThat(page.locator(".dropdown-menu.show [data-action=logout]").isVisible()).isTrue();
        page.keyboard().press("Escape");
        page.locator(".dropdown-menu.show").waitFor(new Locator.WaitForOptions().setState(WaitForSelectorState.DETACHED));
        assertThat(page.evaluate("() => document.activeElement.classList.contains('user-menu-toggle')")).isEqualTo(true);
    }

    @Test
    void mobileNavigationIsAnAccessibleDrawer() {
        page.setViewportSize(375, 812);
        open("/style-guide.html");
        assertThat(sidebar().isVisible()).as("sidebar hidden on mobile").isFalse();
        assertThat(menuToggle().isVisible()).isTrue();
        assertThat(menuToggle().getAttribute("aria-controls")).isEqualTo("app-sidebar");

        menuToggle().click();
        page.locator("#app-sidebar.show").waitFor();
        page.waitForFunction("() => document.getElementById('app-sidebar').contains(document.activeElement)");
        shot("style-guide-mobile-drawer-open");
        page.keyboard().press("Escape");
        page.locator("#app-sidebar.show").waitFor(new Locator.WaitForOptions().setState(WaitForSelectorState.DETACHED));
        page.waitForFunction("() => document.activeElement?.getAttribute('aria-controls') === 'app-sidebar'");

        // Desktop: the sidebar is a permanent column and the toggle disappears.
        page.setViewportSize(1280, 800);
        assertThat(sidebar().isVisible()).isTrue();
        assertThat(menuToggle().isVisible()).isFalse();
        assertCleanConsoleAndNetwork("mobile drawer");
    }

    // ------------------------------------------------------------------ portal shells

    @Test
    void customerShellShowsCustomerNavigationOnlyAtEveryWidth() {
        signInNewCustomer("Asha Rao");
        for (int i = 0; i < VIEWPORTS.length; i++) {
            page.setViewportSize(VIEWPORTS[i][0], VIEWPORTS[i][1]);
            open("/customer/index.html");
            assertThat(page.locator("h1").textContent()).isEqualTo("Welcome, Asha");
            assertNoHorizontalOverflow("customer shell " + VIEWPORT_NAMES[i]);
            assertSidebarIsNavy("customer shell " + VIEWPORT_NAMES[i]);
            shot("customer-shell-" + VIEWPORT_NAMES[i]);
        }
        assertThat(sidebar().locator(".sidebar-link").allTextContents())
                .containsExactly("Dashboard", "Book parking", "My bookings", "Vehicles", "Profile");
        assertThat(sidebar().locator("[aria-current=page]").textContent()).isEqualTo("Dashboard");
        assertThat(page.locator(".user-menu-toggle").getAttribute("aria-label")).isEqualTo("Account menu for Asha Rao");
        assertThat(page.locator(".app-topbar .btn-accent").textContent()).contains("Book parking");
        assertCleanConsoleAndNetwork("customer shell");
        assertAccessible("customer shell");
    }

    @Test
    void adminShellShowsAdminNavigationOnlyAtEveryWidth() {
        signInAdmin();
        for (int i = 0; i < VIEWPORTS.length; i++) {
            page.setViewportSize(VIEWPORTS[i][0], VIEWPORTS[i][1]);
            open("/admin/index.html");
            assertThat(page.locator("h1").textContent()).isEqualTo("Operations dashboard");
            assertNoHorizontalOverflow("admin shell " + VIEWPORT_NAMES[i]);
            assertSidebarIsNavy("admin shell " + VIEWPORT_NAMES[i]);
            shot("admin-shell-" + VIEWPORT_NAMES[i]);
        }
        assertThat(sidebar().locator("a.sidebar-link").allTextContents()).containsExactly(
                "Dashboard", "Arrival desk", "Bookings", "Slots", "Customers", "Rates & settings", "Reports", "Audit log");
        assertThat(sidebar().locator("a.sidebar-link").first().getAttribute("href")).isEqualTo("/admin/index.html");
        assertThat(sidebar().locator(".sidebar-link:not(a)").count()).as("every admin page is built").isZero();
        assertThat(page.locator(".app-topbar .btn-accent").count()).as("no customer CTA for admins").isZero();
        assertCleanConsoleAndNetwork("admin shell");
        assertAccessible("admin shell");
    }

    @Test
    void anonymousVisitorIsSentToSignInWithASafeReturnPath() {
        page.navigate("/customer/index.html");
        page.waitForURL(Pattern.compile(".*/login\\.html\\?next=%2Fcustomer%2Findex\\.html$"));
        page.navigate("/admin/index.html?tab=x");
        page.waitForURL(Pattern.compile(".*/login\\.html\\?next=%2Fadmin%2Findex\\.html%3Ftab%3Dx$"));
    }

    @Test
    void eachRoleIsKeptInItsOwnPortal() {
        signInNewCustomer("Ravi Kumar");
        page.navigate("/admin/index.html");
        page.waitForURL(Pattern.compile(".*/customer/index\\.html$"));
        // The admin API itself is still forbidden to the customer.
        Object status = page.evaluate("async () => (await fetch('/api/admin/dashboard')).status");
        assertThat(((Number) status).intValue()).isEqualTo(403);

        clearSession(); // see AbstractUiTest#clearSession: avoids the 401-redirect race
        signInAdmin();
        page.navigate("/customer/index.html");
        page.waitForURL(Pattern.compile(".*/admin/index\\.html$"));
    }

    @Test
    void signOutEndsTheSessionAndExpiredSessionsRedirect() {
        signInNewCustomer("Meera Shah");
        open("/customer/index.html");
        page.locator(".user-menu-toggle").click();
        page.locator("[data-action=logout]").click();
        page.waitForURL(Pattern.compile(".*/login\\.html\\?signedOut=1$"));
        Object me = page.evaluate("async () => (await fetch('/api/auth/me')).status");
        assertThat(((Number) me).intValue()).isEqualTo(401);

        // A session that ends mid-use (cookie gone) sends the next API call's page to sign in.
        signInNewCustomer("Kiran Das");
        open("/customer/index.html");
        context.clearCookies(new BrowserContext.ClearCookiesOptions().setName("JSESSIONID"));
        page.evaluate("async () => { const { api } = await import('/js/api.js'); try { await api.get('/api/bookings'); } catch (e) {} }");
        page.waitForURL(Pattern.compile(".*/login\\.html\\?next=%2Fcustomer%2Findex\\.html$"));
    }

    @Test
    void stateChangingRequestsWithoutTheCsrfHeaderAreRejected() {
        page.navigate("/style-guide.html");
        Object status = page.evaluate("""
                async () => (await fetch('/api/auth/login', { method: 'POST', headers: { 'Content-Type': 'application/json' },
                  body: JSON.stringify({ email: 'x@example.com', password: 'nope-nope' }) })).status""");
        assertThat(((Number) status).intValue()).as("raw fetch without X-XSRF-TOKEN").isEqualTo(403);
        Object viaApi = page.evaluate("""
                async () => { const { api } = await import('/js/api.js');
                  try { await api.post('/api/auth/login', { email: 'x@example.com', password: 'nope-nope' },
                                       { notifyUnauthorized: false }); return 0; }
                  catch (e) { return e.status; } }""");
        assertThat(((Number) viaApi).intValue()).as("api.js sends the token; bad credentials are 401").isEqualTo(401);
    }
}
