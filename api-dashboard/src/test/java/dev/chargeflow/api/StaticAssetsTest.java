package dev.chargeflow.api;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The static dashboard is served under {@code default-src 'self'}, so it must not rely on inline
 * script, style or event handlers; and its token handling must stay in sessionStorage.
 */
class StaticAssetsTest {

    private static String read(String name) throws IOException {
        try (InputStream in = StaticAssetsTest.class.getResourceAsStream("/static/" + name)) {
            assertNotNull(in, name + " must be on the classpath");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static boolean find(String regex, String text) {
        return Pattern.compile(regex, Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(text).find();
    }

    @Test
    void indexHtmlIsCspCompliant() throws IOException {
        String html = read("index.html");
        assertFalse(find("<script(?![^>]*\\bsrc=)[^>]*>", html), "no inline script");
        assertFalse(find("<script[^>]*\\bsrc=[^>]*>\\s*[^<\\s]", html), "script elements with src must be empty");
        assertFalse(find("<style\\b", html), "no style element");
        assertFalse(find("\\sstyle\\s*=", html), "no style attribute");
        assertFalse(find("\\son[a-z]+\\s*=", html), "no inline event handler attributes");
    }

    @Test
    void indexHtmlHasTheTokenGateElements() throws IOException {
        String html = read("index.html");
        for (String id : new String[] {"token-gate", "token-form", "token-input", "token-error", "sign-out", "docs-link"}) {
            assertTrue(find("\\sid=\"" + id + "\"", html), "missing element with id " + id);
        }
        assertTrue(html.contains("<title>ChargeFlow</title>"));
    }

    @Test
    void appJsKeepsTokensInSessionStorageOnly() throws IOException {
        String js = read("app.js");
        assertFalse(js.contains("innerHTML"), "textContent only");
        assertFalse(js.contains("localStorage"), "token must not outlive the tab");
        assertFalse(js.contains("document.cookie"), "no cookies");
        assertTrue(js.contains("sessionStorage"));
    }
}
