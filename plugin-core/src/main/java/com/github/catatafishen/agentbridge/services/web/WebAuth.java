package com.github.catatafishen.agentbridge.services.web;

import com.sun.net.httpserver.Filter;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Authentication for the web UI: every request must come from a paired browser.
 *
 * <p>A browser pairs once by presenting the code shown in the IDE ({@code /pair}), and from then
 * on is recognised by a session cookie. {@link #filter()} enforces this on every route.</p>
 */
public final class WebAuth {

    /**
     * Exchange attribute holding the authenticated {@link WebSessionStore.Session}.
     */
    public static final String SESSION_ATTRIBUTE = "agentbridge.web.session";

    static final String PAIR_PATH = "/pair";
    private static final String PAIR_PAGE_RESOURCE = "/chat/pair.html";
    private static final String MESSAGE_MARKER = "<!--PAIR_MESSAGE-->";
    private static final String INVALID_CODE_MESSAGE =
        "<p class=\"pair-error\" role=\"alert\">That code is not valid or has expired. "
            + "Open the Web Access settings in the IDE to get a new one.</p>";
    private static final String UNAUTHORIZED_JSON = "{\"error\":\"unauthorized\"}";
    private static final String FORBIDDEN_JSON = "{\"error\":\"cross-origin request refused\"}";
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");
    private static final String HDR_LOCATION = "Location";
    private static final String HDR_SET_COOKIE = "Set-Cookie";
    private static final String HDR_CONTENT_TYPE = "Content-Type";
    private static final String HDR_CACHE_CONTROL = "Cache-Control";
    private static final String NO_STORE = "no-store";
    private static final String GET = "GET";
    private static final String POST = "POST";
    private static final int MAX_FORM_BYTES = 1024;

    private final WebSessionStore sessions;
    private final WebPairingCodes codes;
    private final BooleanSupplier secureTransport;

    /**
     * @param secureTransport whether the server is HTTPS, which decides the cookie's {@code Secure} flag
     */
    public WebAuth(@NotNull WebSessionStore sessions, @NotNull WebPairingCodes codes,
                   @NotNull BooleanSupplier secureTransport) {
        this.sessions = sessions;
        this.codes = codes;
        this.secureTransport = secureTransport;
    }

    public @NotNull WebSessionStore sessions() {
        return sessions;
    }

    public @NotNull WebPairingCodes codes() {
        return codes;
    }

    public @NotNull Filter filter() {
        return new Filter() {
            @Override
            public void doFilter(HttpExchange exchange, Chain chain) throws IOException {
                if (authorize(exchange)) chain.doFilter(exchange);
            }

            @Override
            public String description() {
                return "AgentBridge web UI authentication";
            }
        };
    }

    /**
     * Decides whether the request may reach its handler. When it may not, the response has
     * already been sent.
     */
    private boolean authorize(HttpExchange exchange) throws IOException {
        Headers request = exchange.getRequestHeaders();
        String method = exchange.getRequestMethod();
        if (!SAFE_METHODS.contains(method)
            && !WebRequestGuard.isSameOrigin(
            request.getFirst("Origin"), request.getFirst("Host"), request.getFirst("Sec-Fetch-Site"))) {
            sendJson(exchange, 403, FORBIDDEN_JSON);
            return false;
        }
        String path = exchange.getRequestURI().getPath();
        if (WebRequestGuard.isPublicPath(path)) return true;

        WebSessionStore.Session session = sessions.authenticate(sessionToken(exchange));
        if (session != null) {
            exchange.setAttribute(SESSION_ATTRIBUTE, session);
            return true;
        }
        if (WebRequestGuard.isPageNavigation(method, request.getFirst("Accept"))) {
            redirect(exchange, PAIR_PATH);
        } else {
            sendJson(exchange, 401, UNAUTHORIZED_JSON);
        }
        return false;
    }

    /**
     * {@code GET /pair} shows the pairing page; {@code GET /pair?code=…} (the QR link) and
     * {@code POST /pair} (the form) redeem a code and start a session.
     */
    public void handlePair(@NotNull HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String code;
        if (GET.equals(method)) {
            String query = exchange.getRequestURI().getRawQuery();
            code = formValue(query, "code");
            if (code == null) {
                sendPairPage(exchange, formValue(query, "error") != null);
                return;
            }
        } else if (POST.equals(method)) {
            byte[] body = exchange.getRequestBody().readNBytes(MAX_FORM_BYTES);
            code = formValue(new String(body, StandardCharsets.UTF_8), "code");
        } else {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return;
        }

        if (!codes.redeem(code)) {
            redirect(exchange, PAIR_PATH + "?error=invalid");
            return;
        }
        String label = WebRequestGuard.deviceLabel(exchange.getRequestHeaders().getFirst("User-Agent"));
        String token = sessions.create(label);
        exchange.getResponseHeaders().add(HDR_SET_COOKIE, WebRequestGuard.sessionCookie(
            serverPort(exchange), token, secureTransport.getAsBoolean(), WebSessionStore.IDLE_EXPIRY.toSeconds()));
        // The new UI; the classic one stays reachable at "/" and is linked from the Settings view.
        redirect(exchange, WebAppRoutes.APP_PATH);
    }

    /**
     * {@code POST /api/v1/auth/logout}: forgets the calling device.
     */
    public void handleLogout(@NotNull HttpExchange exchange) throws IOException {
        if (!POST.equals(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return;
        }
        if (exchange.getAttribute(SESSION_ATTRIBUTE) instanceof WebSessionStore.Session session) {
            sessions.revoke(session.id());
        }
        exchange.getResponseHeaders().add(HDR_SET_COOKIE,
            WebRequestGuard.sessionCookie(serverPort(exchange), "", secureTransport.getAsBoolean(), 0));
        exchange.sendResponseHeaders(204, -1);
        exchange.close();
    }

    /**
     * The port this server listens on, which names its session cookie.
     */
    private static int serverPort(HttpExchange exchange) {
        return exchange.getLocalAddress().getPort();
    }

    private static @Nullable String sessionToken(HttpExchange exchange) {
        String name = WebRequestGuard.sessionCookieName(serverPort(exchange));
        for (String header : exchange.getRequestHeaders().getOrDefault("Cookie", java.util.List.of())) {
            String value = WebRequestGuard.cookieValue(header, name);
            if (value != null) return value;
        }
        return null;
    }

    /**
     * Reads one value from a URL-encoded query string or form body.
     */
    static @Nullable String formValue(@Nullable String encoded, @NotNull String name) {
        if (encoded == null) return null;
        for (String pair : encoded.split("&")) {
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? pair.substring(0, eq) : pair;
            if (!key.equals(name)) continue;
            String raw = eq >= 0 ? pair.substring(eq + 1) : "";
            try {
                return URLDecoder.decode(raw, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                // Malformed percent-encoding cannot be a code we issued.
                return "";
            }
        }
        return null;
    }

    private void sendPairPage(HttpExchange exchange, boolean invalidCode) throws IOException {
        String template;
        try (InputStream is = WebAuth.class.getResourceAsStream(PAIR_PAGE_RESOURCE)) {
            if (is == null) throw new IOException("Missing bundled resource " + PAIR_PAGE_RESOURCE);
            template = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
        byte[] html = renderPairPage(template, invalidCode).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set(HDR_CONTENT_TYPE, "text/html; charset=utf-8");
        exchange.getResponseHeaders().set(HDR_CACHE_CONTROL, NO_STORE);
        exchange.getResponseHeaders().set("Content-Security-Policy", WebAppRoutes.CONTENT_SECURITY_POLICY);
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.getResponseHeaders().set("Referrer-Policy", WebRequestGuard.REFERRER_POLICY);
        exchange.sendResponseHeaders(200, html.length);
        exchange.getResponseBody().write(html);
        exchange.close();
    }

    static @NotNull String renderPairPage(@NotNull String template, boolean invalidCode) {
        return template.replace(MESSAGE_MARKER, invalidCode ? INVALID_CODE_MESSAGE : "");
    }

    private static void redirect(HttpExchange exchange, String location) throws IOException {
        exchange.getResponseHeaders().set(HDR_LOCATION, location);
        exchange.getResponseHeaders().set(HDR_CACHE_CONTROL, NO_STORE);
        exchange.sendResponseHeaders(303, -1);
        exchange.close();
    }

    private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set(HDR_CONTENT_TYPE, "application/json; charset=utf-8");
        exchange.getResponseHeaders().set(HDR_CACHE_CONTROL, NO_STORE);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
