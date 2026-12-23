package com.github.catatafishen.agentbridge.services.web;

import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * The routes of the redesigned web UI: pairing, the app shell and its assets, and the versioned
 * JSON API ({@code /api/v1}).
 *
 * <p>While the redesign is being built the shell is served under {@code /app}, next to the
 * existing UI at {@code /}.</p>
 */
public final class WebAppRoutes {

    /**
     * Registers one route; the caller attaches the authentication filter.
     */
    public interface Registrar {
        void route(@NotNull String path, @NotNull com.sun.net.httpserver.HttpHandler handler);
    }

    public static final String STATE_EVENT = "state";

    static final String APP_PATH = "/app";
    private static final String ASSETS_PATH = "/assets/";
    private static final String RESOURCE_ROOT = "/chat/";
    private static final String APP_PAGE = "app.html";
    private static final String HTML = "text/html; charset=utf-8";
    private static final String HDR_CONTENT_TYPE = "Content-Type";
    private static final String HDR_CACHE_CONTROL = "Cache-Control";
    private static final String NO_CACHE = "no-cache";

    /**
     * The only files served under {@code /assets/}, with their content types. An allow-list means
     * a request path never selects a classpath resource directly.
     */
    private static final Map<String, String> ASSETS = Map.of(
        "app.js", "text/javascript; charset=utf-8",
        "app.css", "text/css; charset=utf-8",
        "theme-init.js", "text/javascript; charset=utf-8");

    /**
     * Scripts and styles may only come from this server, so injected markup cannot run code or
     * send data elsewhere.
     */
    static final String CONTENT_SECURITY_POLICY =
        "default-src 'self'; img-src 'self' data:; object-src 'none'; base-uri 'self'; "
            + "form-action 'self'; frame-ancestors 'none'";

    private final WebAuth auth;
    private final WebEventBus events;
    private final WebEventStream eventStream;
    private final Supplier<JsonObject> stateSnapshot;
    private final Supplier<JsonObject> chatSnapshot;

    /**
     * @param stateSnapshot the current app state (project, connection, running turn), as served by
     *                      {@code GET /api/v1/state} and published as {@value #STATE_EVENT} events
     * @param chatSnapshot  the transcript and what waits for the user, as served by
     *                      {@code GET /api/v1/chat}
     */
    public WebAppRoutes(@NotNull WebAuth auth, @NotNull WebEventBus events,
                        @NotNull BooleanSupplier serverRunning, @NotNull Supplier<JsonObject> stateSnapshot,
                        @NotNull Supplier<JsonObject> chatSnapshot) {
        this.auth = auth;
        this.events = events;
        this.eventStream = new WebEventStream(events, serverRunning);
        this.stateSnapshot = stateSnapshot;
        this.chatSnapshot = chatSnapshot;
    }

    public void register(@NotNull Registrar registrar) {
        registrar.route(WebAuth.PAIR_PATH, auth::handlePair);
        registrar.route("/api/v1/auth/logout", auth::handleLogout);
        registrar.route("/api/v1/state", exchange -> handleSnapshot(exchange, stateSnapshot));
        registrar.route("/api/v1/chat", exchange -> handleSnapshot(exchange, chatSnapshot));
        registrar.route("/api/v1/events", eventStream::handle);
        registrar.route(APP_PATH, this::handleApp);
        registrar.route(ASSETS_PATH, this::handleAsset);
    }

    /**
     * Publishes the current state to every connected browser. Call after anything in the
     * snapshot changes.
     */
    public void publishState() {
        events.publish(STATE_EVENT, stateSnapshot.get());
    }

    /**
     * A snapshot plus the stream position it corresponds to, so the browser can apply exactly the
     * events that follow it.
     */
    private void handleSnapshot(HttpExchange exchange, Supplier<JsonObject> snapshot) throws IOException {
        if (rejectUnlessGet(exchange)) return;
        // Position first: a change published while the snapshot is built is then delivered again
        // as an event, which is harmless, rather than being skipped.
        long seq = events.lastSeq();
        JsonObject body = snapshot.get();
        body.addProperty("seq", seq);
        sendOk(exchange, "application/json; charset=utf-8", body.toString().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Serves the shell for {@code /app} and every client-side route below it.
     */
    private void handleApp(HttpExchange exchange) throws IOException {
        if (rejectUnlessGet(exchange)) return;
        if (!isAppRoute(exchange.getRequestURI().getPath())) {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
            return;
        }
        byte[] html = readResource(APP_PAGE);
        if (html == null) throw new IOException("Missing bundled resource " + RESOURCE_ROOT + APP_PAGE);
        sendOk(exchange, HTML, html);
    }

    private void handleAsset(HttpExchange exchange) throws IOException {
        if (rejectUnlessGet(exchange)) return;
        String name = assetName(exchange.getRequestURI().getPath());
        byte[] bytes = name != null ? readResource(name) : null;
        if (bytes == null) {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
            return;
        }
        sendOk(exchange, ASSETS.get(name), bytes);
    }

    /**
     * The JDK server matches contexts by prefix, so {@code /app} also receives {@code /apple}.
     */
    static boolean isAppRoute(@NotNull String path) {
        return path.equals(APP_PATH) || path.startsWith(APP_PATH + "/");
    }

    /**
     * Maps a request path to an allow-listed asset name, or {@code null}.
     */
    static @Nullable String assetName(@NotNull String path) {
        if (!path.startsWith(ASSETS_PATH)) return null;
        String name = path.substring(ASSETS_PATH.length());
        return ASSETS.containsKey(name) ? name : null;
    }

    private static byte @Nullable [] readResource(String name) throws IOException {
        try (InputStream is = WebAppRoutes.class.getResourceAsStream(RESOURCE_ROOT + name)) {
            return is != null ? is.readAllBytes() : null;
        }
    }

    private static boolean rejectUnlessGet(HttpExchange exchange) throws IOException {
        if ("GET".equals(exchange.getRequestMethod())) return false;
        exchange.sendResponseHeaders(405, -1);
        exchange.close();
        return true;
    }

    private static void sendOk(HttpExchange exchange, String contentType, byte[] body) throws IOException {
        exchange.getResponseHeaders().set(HDR_CONTENT_TYPE, contentType);
        exchange.getResponseHeaders().set(HDR_CACHE_CONTROL, NO_CACHE);
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.getResponseHeaders().set("Referrer-Policy", WebRequestGuard.REFERRER_POLICY);
        if (HTML.equals(contentType)) {
            exchange.getResponseHeaders().set("Content-Security-Policy", CONTENT_SECURITY_POLICY);
        }
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }
}
