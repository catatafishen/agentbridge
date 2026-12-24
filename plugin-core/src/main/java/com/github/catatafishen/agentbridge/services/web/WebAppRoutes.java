package com.github.catatafishen.agentbridge.services.web;

import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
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

    public static final String APP_PATH = "/app";
    // S1075 is about locations that differ between deployments; this is a route of this server.
    @SuppressWarnings("java:S1075")
    private static final String ASSETS_PATH = "/assets/";
    private static final String RESOURCE_ROOT = "/chat/";
    private static final String APP_PAGE = "app.html";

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

    private void handleSnapshot(HttpExchange exchange, Supplier<JsonObject> snapshot) throws IOException {
        if (WebHttp.rejectUnlessGet(exchange)) return;
        WebHttp.sendSnapshot(exchange, events, snapshot);
    }

    /**
     * Serves the shell for {@code /app} and every client-side route below it.
     */
    private void handleApp(HttpExchange exchange) throws IOException {
        if (WebHttp.rejectUnlessGet(exchange)) return;
        if (!isAppRoute(exchange.getRequestURI().getPath())) {
            WebHttp.sendStatus(exchange, 404);
            return;
        }
        byte[] html = readResource(APP_PAGE);
        if (html == null) throw new IOException("Missing bundled resource " + RESOURCE_ROOT + APP_PAGE);
        WebHttp.send(exchange, 200, WebHttp.HTML, html);
    }

    private void handleAsset(HttpExchange exchange) throws IOException {
        if (WebHttp.rejectUnlessGet(exchange)) return;
        String name = assetName(exchange.getRequestURI().getPath());
        byte[] bytes = name != null ? readResource(name) : null;
        if (bytes == null) {
            WebHttp.sendStatus(exchange, 404);
            return;
        }
        WebHttp.send(exchange, 200, ASSETS.get(name), bytes);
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

}
