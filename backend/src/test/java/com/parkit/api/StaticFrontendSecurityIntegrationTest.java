package com.parkit.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;

/**
 * Phase F0: the static frontend (pages and assets under {@code classpath:/static/}) is
 * public, while every {@code /api/**} rule is unchanged. Uses test-only fixture files in
 * {@code src/test/resources/static/}, all prefixed {@code test-}.
 */
class StaticFrontendSecurityIntegrationTest extends AbstractApiIntegrationTest {

    private static final String[] PAGES = {
            "/test-page.html", "/customer/test-page.html", "/admin/test-page.html"};

    @Test
    void anonymousVisitorCanLoadPagesAndAssets() throws Exception {
        for (String page : PAGES) {
            mvc.perform(get(page))
                    .andExpect(status().isOk())
                    .andExpect(content().contentTypeCompatibleWith("text/html"))
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("static-fixture")));
        }
        mvc.perform(get("/css/test-style.css"))
                .andExpect(status().isOk()).andExpect(content().contentTypeCompatibleWith("text/css"));
        mvc.perform(get("/js/test-module.js"))
                .andExpect(status().isOk()).andExpect(content().contentTypeCompatibleWith("text/javascript"));
        mvc.perform(get("/vendor/test-lib.css")).andExpect(status().isOk());
    }

    @Test
    void rootAndMissingPublicFilesAreNotAnAuthenticationChallenge() throws Exception {
        // No index.html exists yet (F1 adds it): the root and missing public files must
        // answer 404, never 401, so the login page will always be reachable.
        int root = mvc.perform(get("/")).andReturn().getResponse().getStatus();
        assertThat(root).isNotIn(401, 403);
        mvc.perform(get("/customer/missing.html")).andExpect(status().isNotFound());
        mvc.perform(get("/css/missing.css")).andExpect(status().isNotFound());
    }

    // The CSRF cookie issued by a page load is verified over real HTTP in
    // CsrfBrowserFlowIntegrationTest: MockMvc's csrf() helper replaces the token
    // repository in the shared context, so MockMvc cannot observe that cookie reliably.

    @Test
    void apiStaysProtectedForAnonymousVisitors() throws Exception {
        mvc.perform(get("/api/auth/me")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/bookings")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/vehicles")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/dashboard")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/slots")).andExpect(status().isUnauthorized());
        // Paths outside the static allow-list still require authentication.
        mvc.perform(get("/internal/anything")).andExpect(status().isUnauthorized());
    }

    @Test
    void publicAccessIsGetOnlyAndCsrfStillApplies() throws Exception {
        // Writes to a page path: CSRF is checked first, then authentication.
        mvc.perform(post("/admin/test-page.html")).andExpect(status().isForbidden());
        mvc.perform(post("/admin/test-page.html").with(csrf())).andExpect(status().isUnauthorized());
    }

    @Test
    void pagePathsDoNotWeakenRoleRulesOnTheApi() throws Exception {
        MockHttpSession customer = newCustomerSession();
        // Page shells are public; data behind them is not.
        mvc.perform(get("/admin/test-page.html").session(customer)).andExpect(status().isOk());
        mvc.perform(get("/api/admin/dashboard").session(customer)).andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/bookings").session(customer)).andExpect(status().isForbidden());

        MockHttpSession admin = adminSession();
        mvc.perform(get("/customer/test-page.html").session(admin)).andExpect(status().isOk());
        mvc.perform(get("/api/bookings").session(admin)).andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/dashboard").session(admin)).andExpect(status().isOk());
    }
}
