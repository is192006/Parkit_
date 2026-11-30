package com.parkit.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Phases F1-F3: the real frontend files are served to anonymous visitors with the right
 * content types (pages and assets are public; data stays behind /api/**).
 */
class FrontendAssetsIntegrationTest extends AbstractApiIntegrationTest {

    private static final Map<String, String> ASSETS = Map.ofEntries(
            Map.entry("/style-guide.html", "text/html"),
            Map.entry("/index.html", "text/html"),
            Map.entry("/login.html", "text/html"),
            Map.entry("/register.html", "text/html"),
            Map.entry("/customer/profile.html", "text/html"),
            Map.entry("/customer/vehicles.html", "text/html"),
            Map.entry("/js/validation.js", "text/javascript"),
            Map.entry("/js/booking-common.js", "text/javascript"),
            Map.entry("/customer/book.html", "text/html"),
            Map.entry("/customer/pay.html", "text/html"),
            Map.entry("/customer/confirmation.html", "text/html"),
            Map.entry("/customer/bookings.html", "text/html"),
            Map.entry("/customer/booking.html", "text/html"),
            Map.entry("/js/pages/book.js", "text/javascript"),
            Map.entry("/js/pages/pay.js", "text/javascript"),
            Map.entry("/js/pages/confirmation.js", "text/javascript"),
            Map.entry("/js/pages/bookings.js", "text/javascript"),
            Map.entry("/js/pages/booking-details.js", "text/javascript"),
            Map.entry("/js/pages/landing.js", "text/javascript"),
            Map.entry("/js/pages/login.js", "text/javascript"),
            Map.entry("/js/pages/register.js", "text/javascript"),
            Map.entry("/js/pages/customer-dashboard.js", "text/javascript"),
            Map.entry("/js/pages/profile.js", "text/javascript"),
            Map.entry("/js/pages/vehicles.js", "text/javascript"),
            Map.entry("/customer/index.html", "text/html"),
            Map.entry("/admin/index.html", "text/html"),
            Map.entry("/css/parkit.css", "text/css"),
            Map.entry("/js/api.js", "text/javascript"),
            Map.entry("/js/auth.js", "text/javascript"),
            Map.entry("/js/ui.js", "text/javascript"),
            Map.entry("/js/format.js", "text/javascript"),
            Map.entry("/js/shell.js", "text/javascript"),
            Map.entry("/js/pages/admin-dashboard.js", "text/javascript"),
            Map.entry("/admin/slots.html", "text/html"),
            Map.entry("/admin/settings.html", "text/html"),
            Map.entry("/admin/bookings.html", "text/html"),
            Map.entry("/admin/booking.html", "text/html"),
            Map.entry("/admin/customers.html", "text/html"),
            Map.entry("/js/admin-common.js", "text/javascript"),
            Map.entry("/js/pages/admin-slots.js", "text/javascript"),
            Map.entry("/js/pages/admin-settings.js", "text/javascript"),
            Map.entry("/js/pages/admin-bookings.js", "text/javascript"),
            Map.entry("/js/pages/admin-booking.js", "text/javascript"),
            Map.entry("/js/pages/admin-customers.js", "text/javascript"),
            Map.entry("/admin/desk.html", "text/html"),
            Map.entry("/admin/reports.html", "text/html"),
            Map.entry("/admin/audit.html", "text/html"),
            Map.entry("/js/pages/admin-reports.js", "text/javascript"),
            Map.entry("/js/pages/admin-audit.js", "text/javascript"),
            Map.entry("/js/pages/admin-desk.js", "text/javascript"),
            Map.entry("/js/qr-scanner.js", "text/javascript"),
            Map.entry("/vendor/jsqr/jsQR.js", "text/javascript"),
            Map.entry("/js/pages/style-guide.js", "text/javascript"),
            Map.entry("/vendor/bootstrap/bootstrap.min.css", "text/css"),
            Map.entry("/vendor/bootstrap/bootstrap.bundle.min.js", "text/javascript"),
            Map.entry("/vendor/bootstrap-icons/bootstrap-icons.min.css", "text/css"),
            Map.entry("/vendor/bootstrap-icons/fonts/bootstrap-icons.woff2", "font/woff2"),
            Map.entry("/vendor/inter/inter.css", "text/css"),
            Map.entry("/vendor/inter/inter-latin-400-normal.woff2", "font/woff2"),
            Map.entry("/images/favicon.svg", "image/svg+xml"));

    @Test
    void frontendFilesAreServedAnonymouslyWithCorrectTypes() throws Exception {
        for (Map.Entry<String, String> e : ASSETS.entrySet()) {
            mvc.perform(get(e.getKey()))
                    .andExpect(status().isOk())
                    .andExpect(content().contentTypeCompatibleWith(e.getValue()));
        }
    }

    @Test
    void rootServesTheLandingPage() throws Exception {
        // Spring Boot's welcome page: "/" forwards to index.html (MockMvc does not follow
        // forwards; the browser tests load "/" for real).
        mvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.forwardedUrl("index.html"));
    }

    @Test
    void portalPagesAreShellsWithoutData() throws Exception {
        // The page itself is public; it fetches the user from the protected API, which
        // still answers 401 to an anonymous visitor (the page then redirects to sign in).
        mvc.perform(get("/admin/index.html")).andExpect(status().isOk());
        mvc.perform(get("/api/auth/me")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/dashboard")).andExpect(status().isUnauthorized());
    }
}
