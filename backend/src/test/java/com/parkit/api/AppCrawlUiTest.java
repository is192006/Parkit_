package com.parkit.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.microsoft.playwright.APIResponse;
import com.microsoft.playwright.options.LoadState;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * F7 final sweep: every page of every portal, at mobile, tablet and desktop widths, loads with no
 * console errors, no failed requests, no horizontal overflow and no accessibility-audit problems,
 * and every local link and asset it references resolves.
 */
class AppCrawlUiTest extends AbstractUiTest {

    private static final List<String> PUBLIC = List.of("/", "/index.html", "/login.html", "/register.html");
    private static final List<String> CUSTOMER = List.of("/customer/index.html", "/customer/book.html", "/customer/bookings.html",
            "/customer/booking.html", "/customer/confirmation.html", "/customer/pay.html", "/customer/vehicles.html",
            "/customer/profile.html");
    private static final List<String> ADMIN = List.of("/admin/index.html", "/admin/desk.html", "/admin/bookings.html",
            "/admin/booking.html", "/admin/slots.html", "/admin/customers.html", "/admin/settings.html",
            "/admin/reports.html", "/admin/audit.html");

    private final Set<String> links = new LinkedHashSet<>();

    private void sweep(String role, List<String> pages) {
        List<String> problems = new ArrayList<>();
        for (String path : pages) {
            for (int i = 0; i < VIEWPORTS.length; i++) {
                consoleErrors.clear();
                failedResponses.clear();
                page.setViewportSize(VIEWPORTS[i][0], VIEWPORTS[i][1]);
                page.navigate(path);
                page.waitForLoadState(LoadState.NETWORKIDLE);
                page.waitForFunction("() => !document.body.classList.contains('app-booting')");
                page.evaluate("() => document.fonts.ready");
                String where = role + " " + path + " " + VIEWPORT_NAMES[i];
                forgiveFailures("/api/auth/me"); // public pages check for a session (401 when signed out)
                if (!consoleErrors.isEmpty() || !failedResponses.isEmpty()) {
                    problems.add(where + " console=" + consoleErrors + " network=" + failedResponses);
                }
                Object overflow = page.evaluate("() => document.documentElement.scrollWidth - window.innerWidth");
                if (((Number) overflow).intValue() > 0) {
                    problems.add(where + " overflows by " + overflow + "px");
                }
                @SuppressWarnings("unchecked")
                List<String> a11y = (List<String>) page.evaluate(A11Y_AUDIT);
                if (!a11y.isEmpty()) {
                    problems.add(where + " a11y " + a11y);
                }
                @SuppressWarnings("unchecked")
                List<String> refs = (List<String>) page.evaluate("""
                        () => [...document.querySelectorAll('a[href], link[href], script[src], img[src]')]
                          .map((e) => e.getAttribute('href') || e.getAttribute('src'))
                          .filter((u) => u && !u.startsWith('#') && !u.startsWith('mailto:') && !/^https?:/.test(u))
                          .map((u) => new URL(u, location.href).pathname)""");
                links.addAll(refs);
                if (i == VIEWPORTS.length - 1) {
                    shot("crawl-" + role + path.replace('/', '-').replace(".html", ""));
                }
            }
        }
        assertThat(problems).as(role + " pages").isEmpty();
    }

    private void assertLinksResolve() {
        List<String> broken = new ArrayList<>();
        for (String link : links) {
            APIResponse r = page.request().get(link);
            if (r.status() != 200) {
                broken.add(r.status() + " " + link);
            }
        }
        assertThat(broken).as("broken local links/assets (of %d checked)", links.size()).isEmpty();
    }

    @Test
    void everyPublicAndCustomerPageIsCleanAtEveryWidthAndAllLinksResolve() {
        sweep("public", PUBLIC);
        signInNewCustomer("Crawl Customer");
        sweep("customer", CUSTOMER);
        assertLinksResolve();
    }

    @Test
    void everyAdminPageIsCleanAtEveryWidthAndAllLinksResolve() {
        signInAdmin();
        sweep("admin", ADMIN);
        assertLinksResolve();
        assertThat(links).contains("/admin/reports.html", "/admin/audit.html", "/admin/desk.html");
    }

    @Test
    void unknownPagesAreNotFoundAndProtectedDataStaysBehindTheApi() {
        assertThat(page.request().get("/admin/does-not-exist.html").status()).isEqualTo(404);
        assertThat(page.request().get("/api/admin/reports/occupancy").status()).as("signed out").isEqualTo(401);
        signInNewCustomer("Nosy Customer");
        for (String api : List.of("/api/admin/reports/occupancy", "/api/admin/reports/revenue?from=2026-01-01&to=2026-01-02",
                "/api/admin/audit-logs", "/api/admin/refunds?status=FAILED", "/api/admin/bookings")) {
            assertThat(page.request().get(api).status()).as("customer -> " + api).isEqualTo(403);
        }
    }
}
