package com.github.catatafishen.agentbridge.services.web;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebRequestGuardTest {

    @ParameterizedTest
    @ValueSource(strings = {"/pair", "/cert.crt", "/manifest.json", "/sw.js", "/icon.svg", "/assets/app.css"})
    void pairingPageAndItsAssetsArePublic(String path) {
        assertTrue(WebRequestGuard.isPublicPath(path));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", "/app", "/app/chat", "/api/v1/state", "/prompt", "/file", "/pairing", "/assets"})
    void everythingElseNeedsASession(String path) {
        assertFalse(WebRequestGuard.isPublicPath(path));
    }

    @Test
    void cookieIsFoundAmongOthers() {
        assertEquals("abc", WebRequestGuard.cookieValue("theme=dark; ab_session=abc; x=y", "ab_session"));
    }

    @Test
    void cookieWithASimilarNameIsNotMistakenForTheSession() {
        assertNull(WebRequestGuard.cookieValue("xab_session=evil; ab_session_old=1", "ab_session"));
    }

    @Test
    void missingCookieHeaderYieldsNoValue() {
        assertNull(WebRequestGuard.cookieValue(null, "ab_session"));
        assertNull(WebRequestGuard.cookieValue("", "ab_session"));
    }

    @ParameterizedTest
    @CsvSource({
        "https://192.168.1.5:9642, 192.168.1.5:9642",
        "http://localhost:9642, localhost:9642",
        "https://example.test, example.test",
        "https://EXAMPLE.test:9642, example.test:9642",
    })
    void requestFromTheSamePageIsAllowed(String origin, String host) {
        assertTrue(WebRequestGuard.isSameOrigin(origin, host, null));
    }

    @ParameterizedTest
    @CsvSource({
        "https://evil.example, 192.168.1.5:9642",
        "https://192.168.1.5:9999, 192.168.1.5:9642",
        "not a url, 192.168.1.5:9642",
    })
    void requestFromAnotherSiteIsRefused(String origin, String host) {
        assertFalse(WebRequestGuard.isSameOrigin(origin, host, null));
    }

    @Test
    void aMismatchedOriginIsRefusedEvenWhenTheRequestClaimsToBeSameOrigin() {
        assertFalse(WebRequestGuard.isSameOrigin("https://evil.example", "192.168.1.5:9642", "same-origin"));
    }

    @Test
    void aWithheldOriginIsAllowedWhenTheBrowserMarksTheRequestSameOrigin() {
        // A page served with Referrer-Policy: no-referrer posts with Origin: null.
        assertTrue(WebRequestGuard.isSameOrigin("null", "192.168.1.5:9642", "same-origin"));
    }

    @ParameterizedTest
    @CsvSource(value = {"cross-site", "same-site", "none", "NULL"}, nullValues = "NULL")
    void aWithheldOriginIsRefusedUnlessTheBrowserMarksTheRequestSameOrigin(String secFetchSite) {
        // A sandboxed frame on another site also posts with Origin: null.
        assertFalse(WebRequestGuard.isSameOrigin("null", "192.168.1.5:9642", secFetchSite));
    }

    @Test
    void requestWithoutAnOriginHeaderIsLeftToTheSessionCheck() {
        assertTrue(WebRequestGuard.isSameOrigin(null, "192.168.1.5:9642", null));
        assertTrue(WebRequestGuard.isSameOrigin("", "192.168.1.5:9642", null));
    }

    @Test
    void originWithoutAHostHeaderToCompareAgainstIsRefused() {
        assertFalse(WebRequestGuard.isSameOrigin("https://192.168.1.5:9642", null, null));
    }

    @Test
    void onlyAGetThatAcceptsHtmlIsAPageNavigation() {
        assertTrue(WebRequestGuard.isPageNavigation("GET", "text/html,application/xhtml+xml"));
        assertFalse(WebRequestGuard.isPageNavigation("GET", "application/json"));
        assertFalse(WebRequestGuard.isPageNavigation("GET", null));
        assertFalse(WebRequestGuard.isPageNavigation("POST", "text/html"));
    }

    @Test
    void sessionCookieIsHttpOnlyAndLax() {
        String cookie = WebRequestGuard.sessionCookie(9642, "tok", true, 60);
        assertEquals("ab_session_9642=tok; Path=/; Max-Age=60; HttpOnly; SameSite=Lax; Secure", cookie);
    }

    @Test
    void sessionCookieOmitsSecureOverPlainHttp() {
        assertFalse(WebRequestGuard.sessionCookie(9642, "tok", false, 60).contains("Secure"));
    }

    @Test
    void serversOnDifferentPortsUseDifferentCookies() {
        // Browsers share cookies across the ports of one host.
        assertNotEquals(WebRequestGuard.sessionCookieName(9642), WebRequestGuard.sessionCookieName(9712));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void aCookieNameNeedsARealPort(int port) {
        assertThrows(IllegalArgumentException.class, () -> WebRequestGuard.sessionCookieName(port));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36 | Chrome on Android",
        "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 Version/18.0 Mobile/15E148 Safari/604.1 | Safari on iPhone",
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/131.0 Safari/537.36 Edg/131.0 | Edge on Windows",
        "Mozilla/5.0 (X11; Linux x86_64; rv:133.0) Gecko/20100101 Firefox/133.0 | Firefox on Linux",
        "curl/8.5.0 | Browser on unknown platform",
    })
    void deviceLabelNamesBrowserAndPlatform(String userAgent, String expected) {
        assertEquals(expected, WebRequestGuard.deviceLabel(userAgent));
    }

    @Test
    void deviceWithoutAUserAgentIsUnknown() {
        assertEquals("Unknown device", WebRequestGuard.deviceLabel(null));
        assertEquals("Unknown device", WebRequestGuard.deviceLabel("  "));
    }
}
