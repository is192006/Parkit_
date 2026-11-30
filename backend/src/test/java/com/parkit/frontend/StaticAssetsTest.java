package com.parkit.frontend;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Phase F1: file-level checks of the static frontend in src/main/resources/static
 * (no Spring context, no database).
 * <ul>
 *   <li>Works offline: no page, stylesheet or script of ours loads anything from another host.</li>
 *   <li>Every local reference in our HTML, CSS and JS modules points to a file that exists.</li>
 *   <li>Vendor assets are present with their licences.</li>
 * </ul>
 */
class StaticAssetsTest {

    private static final Path STATIC = Path.of("src", "main", "resources", "static");

    /** src/href in HTML, url(...) in CSS, import ... from '...' / import('...') in JS. */
    private static final Pattern HTML_REF = Pattern.compile("\\b(?:src|href)\\s*=\\s*\"([^\"]+)\"");
    private static final Pattern CSS_URL = Pattern.compile("url\\(\\s*[\"']?([^\"')]+)[\"']?\\s*\\)");
    /**
     * Module specifiers of static imports/re-exports ({@code import ... from '...'}, possibly spanning
     * lines), bare {@code import '...'} and dynamic {@code import('...')}. Anchored on the statement,
     * so ordinary code such as {@code params.get('from')} is not mistaken for an import.
     */
    private static final Pattern JS_IMPORT = Pattern.compile(
            "(?:^\\s*(?:import|export)\\b[^;'\"]*?\\bfrom\\s*|\\bimport\\s*\\(\\s*|^\\s*import\\s+)[\"']([^\"']+)[\"']",
            Pattern.MULTILINE);

    private static List<Path> files(String glob) throws IOException {
        var matcher = STATIC.getFileSystem().getPathMatcher("glob:" + glob);
        try (Stream<Path> s = Files.walk(STATIC)) {
            return s.filter(Files::isRegularFile).filter(p -> matcher.matches(STATIC.relativize(p))).toList();
        }
    }

    private static String read(Path p) throws IOException {
        return Files.readString(p, StandardCharsets.UTF_8);
    }

    private static List<String> refs(Pattern pattern, String text) {
        List<String> out = new ArrayList<>();
        Matcher m = pattern.matcher(text);
        while (m.find()) {
            out.add(m.group(1).trim());
        }
        return out;
    }

    private static boolean isExternal(String ref) {
        return ref.startsWith("//") || ref.matches("(?i)^[a-z][a-z0-9+.-]*://.*");
    }

    private static boolean isIgnorable(String ref) {
        return ref.startsWith("#") || ref.startsWith("data:") || ref.startsWith("mailto:") || ref.startsWith("tel:")
                || ref.startsWith("javascript:") || ref.isEmpty();
    }

    /** Resolves a reference against the referring file; absolute paths are site-root relative. */
    private static Path resolve(Path from, String ref) {
        String clean = ref.replaceAll("[?#].*$", "");
        return clean.startsWith("/") ? STATIC.resolve(clean.substring(1)) : from.getParent().resolve(clean).normalize();
    }

    @Test
    void ourPagesStylesAndScriptsNeverLoadFromAnotherHost() throws IOException {
        List<String> problems = new ArrayList<>();
        for (Path p : files("**.html")) {
            refs(HTML_REF, read(p)).stream().filter(StaticAssetsTest::isExternal).forEach(r -> problems.add(p + " -> " + r));
        }
        for (Path p : files("**.css")) {
            refs(CSS_URL, read(p)).stream().filter(StaticAssetsTest::isExternal).forEach(r -> problems.add(p + " -> " + r));
            if (read(p).contains("@import")) {
                problems.add(p + " uses @import");
            }
        }
        for (Path p : files("js/**.js")) {
            refs(JS_IMPORT, read(p)).stream().filter(StaticAssetsTest::isExternal).forEach(r -> problems.add(p + " -> " + r));
            if (read(p).matches("(?s).*fetch\\(\\s*['\"`]https?:.*")) {
                problems.add(p + " fetches an absolute URL");
            }
        }
        assertThat(problems).as("external (CDN) references").isEmpty();
    }

    @Test
    void everyLocalReferenceResolvesToAFile() throws IOException {
        List<String> missing = new ArrayList<>();
        for (Path p : files("**.html")) {
            for (String r : refs(HTML_REF, read(p))) {
                // Navigation targets of later phases (e.g. /customer/book.html) are links, not assets;
                // only stylesheet/script/icon assets must exist now.
                if (isIgnorable(r) || isExternal(r) || r.endsWith(".html") || r.equals("/")) {
                    continue;
                }
                if (!Files.isRegularFile(resolve(p, r))) {
                    missing.add(p + " -> " + r);
                }
            }
        }
        for (Path p : files("**.css")) {
            for (String r : refs(CSS_URL, read(p))) {
                if (!isIgnorable(r) && !isExternal(r) && !Files.isRegularFile(resolve(p, r))) {
                    missing.add(p + " -> " + r);
                }
            }
        }
        for (Path p : files("js/**.js")) {
            for (String r : refs(JS_IMPORT, read(p))) {
                if (!Files.isRegularFile(resolve(p, r))) {
                    missing.add(p + " -> " + r);
                }
            }
        }
        assertThat(missing).as("unresolved local references").isEmpty();
    }

    @Test
    void vendorAssetsArePresentWithLicences() {
        for (String f : List.of(
                "vendor/bootstrap/bootstrap.min.css", "vendor/bootstrap/bootstrap.bundle.min.js", "vendor/bootstrap/LICENSE.txt",
                "vendor/bootstrap-icons/bootstrap-icons.min.css", "vendor/bootstrap-icons/fonts/bootstrap-icons.woff2",
                "vendor/bootstrap-icons/LICENSE.txt",
                "vendor/inter/inter.css", "vendor/inter/inter-latin-400-normal.woff2", "vendor/inter/inter-latin-600-normal.woff2",
                "vendor/inter/LICENSE.txt")) {
            assertThat(STATIC.resolve(f)).as(f).isRegularFile();
        }
    }

    @Test
    void everyPageIsAccessibleByConstruction() throws IOException {
        for (Path p : files("**.html")) {
            String html = read(p);
            assertThat(html).as(p + " doctype").startsWith("<!DOCTYPE html>");
            assertThat(html).as(p + " lang").contains("<html lang=\"en\">");
            assertThat(html).as(p + " viewport").contains("name=\"viewport\"");
            assertThat(html).as(p + " main landmark").contains("<main id=\"main\"");
            assertThat(Pattern.compile("<h1[\\s>]").matcher(html).results().count()).as(p + " single h1").isEqualTo(1);
            assertThat(html).as(p + " title").containsPattern("<title>[^<]+· ParkIt</title>");
        }
    }

    @Test
    void ourScriptsNeverAssignInnerHtml() throws IOException {
        // UI is built with DOM APIs / textContent so API data can never become markup.
        for (Path p : files("js/**.js")) {
            assertThat(read(p)).as(p.toString()).doesNotContain(".innerHTML", "insertAdjacentHTML", "document.write");
        }
    }
}
