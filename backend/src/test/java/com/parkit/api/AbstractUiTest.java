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
 * Shared base for browser UI tests (JUnit tag "ui", run with {@code ./mvnw verify -Pui}):
 * Microsoft Edge via Playwright (channel msedge) against the real application on a
 * random port and the shared disposable Testcontainers database. Screenshots go to
 * {@code target/ui-screenshots/}.
 */
@Tag("ui")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "parkit.admin.email=" + AbstractApiIntegrationTest.ADMIN_EMAIL,
        "parkit.admin.password=" + AbstractApiIntegrationTest.ADMIN_PASSWORD,
        "parkit.admin.phone=9000000000",
        "parkit.scheduler.enabled=false"
})
abstract class AbstractUiTest extends AbstractApiIntegrationTest {

    protected static final Path SHOTS = Path.of("target", "ui-screenshots");
    protected static final int[][] VIEWPORTS = {{375, 812}, {768, 1024}, {1280, 800}};
    protected static final String[] VIEWPORT_NAMES = {"mobile", "tablet", "desktop"};

    /** Basic in-page accessibility audit; returns a list of problems. */
    protected static final String A11Y_AUDIT = """
            () => {
              const problems = [];
              const visible = (e) => !e.closest('[aria-hidden="true"]');
              const accName = (e) => (e.getAttribute('aria-label') || e.getAttribute('title') || e.textContent || '').trim()
                  || (e.getAttribute('aria-labelledby') && document.getElementById(e.getAttribute('aria-labelledby'))?.textContent.trim());
              document.querySelectorAll('button, a[href]').forEach((e) => {
                if (visible(e) && !accName(e)) problems.push('no accessible name: ' + e.outerHTML.slice(0, 90));
              });
              document.querySelectorAll('input:not([type=hidden]), select, textarea').forEach((e) => {
                const labelled = (e.id && document.querySelector(`label[for="${e.id}"]`)) || e.closest('label')
                    || e.getAttribute('aria-label') || e.getAttribute('aria-labelledby');
                if (!labelled) problems.push('unlabelled control: ' + (e.id || e.name));
              });
              document.querySelectorAll('img').forEach((i) => { if (!i.hasAttribute('alt')) problems.push('img without alt'); });
              const ids = {};
              document.querySelectorAll('[id]').forEach((e) => { ids[e.id] = (ids[e.id] || 0) + 1; });
              Object.entries(ids).filter(([, n]) => n > 1).forEach(([id]) => problems.push('duplicate id: ' + id));
              const h1 = document.querySelectorAll('h1').length;
              if (h1 !== 1) problems.push('h1 count ' + h1);
              if (!document.documentElement.lang) problems.push('missing lang');
              if (document.querySelectorAll('main').length !== 1) problems.push('main landmark count');
              let last = 1;
              document.querySelectorAll('main h1, main h2, main h3, main h4, main h5, main h6').forEach((h) => {
                const level = Number(h.tagName[1]);
                if (level > last + 1) problems.push('heading level skipped: ' + h.tagName + ' ' + h.textContent.trim().slice(0, 40));
                last = level;
              });
              return problems;
            }
            """;

    @LocalServerPort
    protected int port;

    protected Playwright playwright;
    protected Browser browser;
    protected BrowserContext context;
    protected Page page;
    protected final List<String> consoleErrors = new ArrayList<>();
    protected final List<String> failedResponses = new ArrayList<>();

    @BeforeAll
    void launchBrowser() throws Exception {
        Files.createDirectories(SHOTS);
        playwright = Playwright.create();
        browser = playwright.chromium().launch(new BrowserType.LaunchOptions().setChannel("msedge").setHeadless(true));
    }

    @AfterAll
    void closeBrowser() {
        if (browser != null) {
            browser.close();
        }
        if (playwright != null) {
            playwright.close();
        }
    }

    @BeforeEach
    void newContext() {
        consoleErrors.clear();
        failedResponses.clear();
        context = browser.newContext(new Browser.NewContextOptions()
                .setBaseURL("http://localhost:" + port).setViewportSize(1280, 800).setLocale("en-IN"));
        page = context.newPage();
        page.onConsoleMessage(m -> {
            if ("error".equals(m.type())) {
                consoleErrors.add(m.text());
            }
        });
        page.onPageError(e -> consoleErrors.add("pageerror: " + e));
        page.onResponse(r -> {
            if (r.status() >= 400) {
                failedResponses.add(r.status() + " " + r.url());
            }
        });
    }

    @AfterEach
    void closeContext() {
        context.close();
    }

    // ------------------------------------------------------------------ helpers

    protected void open(String path) {
        page.navigate(path);
        page.waitForFunction("() => !document.body.classList.contains('app-booting')");
        page.evaluate("() => document.fonts.ready");
    }

    /** Registers and signs in through our own api.js (exercises the real CSRF cookie/header flow). */
    protected String signInNewCustomer(String name) {
        String email = uniqueEmail();
        page.navigate("/style-guide.html");
        page.evaluate("""
                async ([name, email, password]) => {
                  const { api } = await import('/js/api.js');
                  await api.post('/api/auth/register', { name, email, password, phone: '9876543210' });
                  await api.post('/api/auth/login', { email, password });
                }""", List.of(name, email, PASSWORD));
        return email;
    }

    protected void signInAdmin() {
        page.navigate("/style-guide.html");
        page.evaluate("""
                async ([email, password]) => {
                  const { api } = await import('/js/api.js');
                  await api.post('/api/auth/login', { email, password });
                }""", List.of(ADMIN_EMAIL, ADMIN_PASSWORD));
    }

    /**
     * Ends the session from a quiet page. Clearing cookies while a portal page still has API calls in
     * flight turns them into 401s, and auth.js then (correctly) redirects to sign-in, which can abort
     * the test's next navigation. Leaving the page first removes that race.
     */
    protected void clearSession() {
        page.navigate("about:blank");
        context.clearCookies();
    }

    /** The navy sidebar must stay navy at every width (white nav text depends on it). */
    protected void assertSidebarIsNavy(String what) {
        Object bg = page.evaluate("() => getComputedStyle(document.getElementById('app-sidebar')).backgroundColor");
        assertThat(bg).as(what + " sidebar background").isEqualTo("rgb(23, 37, 84)");
    }

    protected void assertNoHorizontalOverflow(String what) {
        Object overflow = page.evaluate("() => document.documentElement.scrollWidth - window.innerWidth");
        assertThat(((Number) overflow).intValue()).as(what + " horizontal overflow (px)").isLessThanOrEqualTo(0);
    }

    @SuppressWarnings("unchecked")
    protected void assertAccessible(String what) {
        List<String> problems = (List<String>) page.evaluate(A11Y_AUDIT);
        assertThat(problems).as(what + " accessibility problems").isEmpty();
    }

    protected void assertCleanConsoleAndNetwork(String what) {
        assertThat(consoleErrors).as(what + " console errors").isEmpty();
        assertThat(failedResponses).as(what + " failed requests").isEmpty();
    }

    protected void shot(String name) {
        page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve(name + ".png")).setFullPage(true));
    }

    protected Locator sidebar() {
        return page.locator("#app-sidebar");
    }

    protected Locator menuToggle() {
        return page.getByRole(com.microsoft.playwright.options.AriaRole.BUTTON,
                new Page.GetByRoleOptions().setName("Open navigation"));
    }

    /** Ignores the expected 401 from /api/auth/me when a public page checks for a session. */
    protected void forgiveFailures(String urlFragment) {
        forgiveFailures(401, urlFragment);
    }

    /** Ignores one expected failure status for one URL (and the browser's matching console line). */
    protected void forgiveFailures(int status, String urlFragment) {
        failedResponses.removeIf(r -> r.startsWith(status + " ") && r.contains(urlFragment));
        consoleErrors.removeIf(m -> m.contains("Failed to load resource") && m.contains("status of " + status));
    }
}
