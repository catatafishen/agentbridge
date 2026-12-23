package com.github.catatafishen.agentbridge.services.web;

import com.sun.net.httpserver.HttpServer;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exercises the filter and the pairing endpoints over real HTTP, against a loopback server.
 */
class WebAuthTest {

    private HttpServer server;
    private WebAuth auth;
    private HttpClient client;
    private String origin;

    @BeforeEach
    void setUp() throws IOException {
        auth = new WebAuth(new WebSessionStore(new InMemoryPersistence()), new WebPairingCodes(), () -> false);
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/pair", auth::handlePair).getFilters().add(auth.filter());
        server.createContext("/api/v1/auth/logout", auth::handleLogout).getFilters().add(auth.filter());
        server.createContext("/", exchange -> {
            byte[] body = "secret".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        }).getFilters().add(auth.filter());
        server.start();
        origin = "http://127.0.0.1:" + server.getAddress().getPort();
        client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws IOException, InterruptedException {
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder get(String path) {
        return HttpRequest.newBuilder(URI.create(origin + path)).GET();
    }

    private HttpRequest.Builder post(String path, String body) {
        return HttpRequest.newBuilder(URI.create(origin + path))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(body));
    }

    /**
     * Pairs through the QR link and returns the {@code Cookie} header value for the new session.
     */
    private String pair() throws IOException, InterruptedException {
        HttpResponse<String> response = send(get("/pair?code=" + auth.codes().issue()));
        assertEquals(303, response.statusCode());
        String setCookie = response.headers().firstValue("Set-Cookie").orElseThrow();
        return setCookie.substring(0, setCookie.indexOf(';'));
    }

    private String cookieName() {
        return WebRequestGuard.sessionCookieName(server.getAddress().getPort());
    }

    @Test
    void unpairedApiCallIsUnauthorized() throws Exception {
        HttpResponse<String> response = send(get("/state").header("Accept", "application/json"));
        assertEquals(401, response.statusCode());
        assertFalse(response.body().contains("secret"));
    }

    @Test
    void unpairedPageLoadIsSentToThePairingPage() throws Exception {
        HttpResponse<String> response = send(get("/").header("Accept", "text/html"));
        assertEquals(303, response.statusCode());
        assertEquals("/pair", response.headers().firstValue("Location").orElseThrow());
    }

    @Test
    void qrLinkPairsTheDeviceAndTheCookieGrantsAccess() throws Exception {
        String cookie = pair();
        HttpResponse<String> response = send(get("/").header("Cookie", cookie));
        assertEquals(200, response.statusCode());
        assertEquals("secret", response.body());
        assertEquals(1, auth.sessions().list().size());
    }

    @Test
    void typedCodePairsTheDevice() throws Exception {
        String code = auth.codes().issue();
        HttpResponse<String> response = send(post("/pair", "code=" + WebPairingCodes.format(code)));
        assertEquals(303, response.statusCode());
        assertEquals("/app", response.headers().firstValue("Location").orElseThrow());
        assertTrue(response.headers().firstValue("Set-Cookie").orElseThrow().contains("HttpOnly"));
    }

    @Test
    void typedCodePairsTheDeviceWhenTheBrowserWithholdsTheOrigin() throws Exception {
        // What the pairing form sent while the page was served with Referrer-Policy: no-referrer.
        String code = auth.codes().issue();
        HttpResponse<String> response = send(post("/pair", "code=" + code)
            .header("Origin", "null")
            .header("Sec-Fetch-Site", "same-origin"));
        assertEquals(303, response.statusCode());
        assertEquals("/app", response.headers().firstValue("Location").orElseThrow());
    }

    @Test
    void postWithAWithheldOriginFromAnotherSiteIsRefused() throws Exception {
        String cookie = pair();
        HttpResponse<String> response = send(post("/prompt", "{}")
            .header("Cookie", cookie)
            .header("Origin", "null")
            .header("Sec-Fetch-Site", "cross-site"));
        assertEquals(403, response.statusCode());
    }

    @Test
    void wrongCodeDoesNotPair() throws Exception {
        auth.codes().issue();
        HttpResponse<String> response = send(get("/pair?code=WRONGWRONG"));
        assertEquals(303, response.statusCode());
        assertEquals("/pair?error=invalid", response.headers().firstValue("Location").orElseThrow());
        assertTrue(response.headers().firstValue("Set-Cookie").isEmpty());
        assertTrue(auth.sessions().list().isEmpty());
    }

    @Test
    void pairingCodeCannotBeReused() throws Exception {
        String code = auth.codes().issue();
        assertEquals("/app", send(get("/pair?code=" + code)).headers().firstValue("Location").orElseThrow());
        assertEquals("/pair?error=invalid",
            send(get("/pair?code=" + code)).headers().firstValue("Location").orElseThrow());
    }

    @Test
    void madeUpCookieIsRejected() throws Exception {
        HttpResponse<String> response = send(get("/state").header("Cookie", cookieName() + "=forged"));
        assertEquals(401, response.statusCode());
    }

    @Test
    void aSessionOfAnotherProjectOnTheSameHostIsNotUsed() throws Exception {
        // Another project's server on another port; the browser sends its cookie here too.
        WebAuth other = new WebAuth(new WebSessionStore(new InMemoryPersistence()), new WebPairingCodes(), () -> false);
        HttpServer otherServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        otherServer.createContext("/pair", other::handlePair).getFilters().add(other.filter());
        otherServer.start();
        try {
            URI pairOther = URI.create("http://127.0.0.1:" + otherServer.getAddress().getPort()
                + "/pair?code=" + other.codes().issue());
            String otherCookie = send(HttpRequest.newBuilder(pairOther).GET())
                .headers().firstValue("Set-Cookie").orElseThrow();
            String cookie = pair();

            assertNotEquals(cookie.substring(0, cookie.indexOf('=')), otherCookie.substring(0, otherCookie.indexOf('=')));
            HttpResponse<String> both = send(get("/").header("Cookie",
                otherCookie.substring(0, otherCookie.indexOf(';')) + "; " + cookie));
            assertEquals(200, both.statusCode());
        } finally {
            otherServer.stop(0);
        }
    }

    @Test
    void postFromAnotherSiteIsRefusedEvenWithAValidSession() throws Exception {
        String cookie = pair();
        HttpResponse<String> response = send(post("/prompt", "{}")
            .header("Cookie", cookie)
            .header("Origin", "https://evil.example"));
        assertEquals(403, response.statusCode());
    }

    @Test
    void postFromTheSamePageIsAllowed() throws Exception {
        String cookie = pair();
        HttpResponse<String> response = send(post("/prompt", "{}")
            .header("Cookie", cookie)
            .header("Origin", origin));
        assertEquals(200, response.statusCode());
    }

    @Test
    void logoutForgetsTheDevice() throws Exception {
        String cookie = pair();
        assertEquals(204, send(post("/api/v1/auth/logout", "").header("Cookie", cookie)).statusCode());
        assertEquals(401, send(get("/state").header("Cookie", cookie)).statusCode());
        assertTrue(auth.sessions().list().isEmpty());
    }

    @Test
    void formValueDecodesAndFindsTheNamedField() {
        assertEquals("AB CD", WebAuth.formValue("x=1&code=AB%20CD", "code"));
        assertEquals("", WebAuth.formValue("code", "code"));
        assertNull(WebAuth.formValue("other=1", "code"));
        assertNull(WebAuth.formValue(null, "code"));
    }

    @Test
    void malformedEncodingYieldsAValueThatCannotMatchACode() {
        assertEquals("", WebAuth.formValue("code=%ZZ", "code"));
    }

    @Test
    void pairPageShowsTheErrorOnlyAfterAFailedAttempt() {
        String template = "<main><!--PAIR_MESSAGE--></main>";
        assertEquals("<main></main>", WebAuth.renderPairPage(template, false));
        assertTrue(WebAuth.renderPairPage(template, true).contains("role=\"alert\""));
    }

    private static final class InMemoryPersistence implements WebSessionStore.Persistence {
        private List<WebSessionStore.Session> saved = new ArrayList<>();

        @Override
        public @NotNull List<WebSessionStore.Session> load() {
            return saved;
        }

        @Override
        public void save(@NotNull List<WebSessionStore.Session> sessions) {
            saved = sessions;
        }
    }
}
