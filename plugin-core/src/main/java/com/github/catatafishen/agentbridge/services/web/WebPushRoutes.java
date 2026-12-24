package com.github.catatafishen.agentbridge.services.web;

import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;

/**
 * The web UI's push notification API, for a device that wants to be told when the agent needs it
 * while the page is closed.
 *
 * <ul>
 *   <li>{@code GET /api/v1/push}: {@code {publicKey}}, the server's VAPID key a browser subscribes
 *       with; 503 when no key could be made.</li>
 *   <li>{@code POST /api/v1/push/subscribe}: the browser's {@code PushSubscription} as JSON
 *       ({@code {endpoint, keys: {p256dh, auth}}}).</li>
 *   <li>{@code POST /api/v1/push/unsubscribe {endpoint}}: forgets a subscription.</li>
 * </ul>
 */
public final class WebPushRoutes {

    // S1075 is about locations that differ between deployments; this is a route of this server.
    @SuppressWarnings("java:S1075")
    static final String PUSH_PATH = "/api/v1/push";
    static final String SUBSCRIBE_PATH = PUSH_PATH + "/subscribe";
    static final String UNSUBSCRIBE_PATH = PUSH_PATH + "/unsubscribe";
    private static final String ENDPOINT = "endpoint";

    /**
     * Where subscriptions are kept and notifications sent from.
     */
    public interface Subscriptions {
        /**
         * The VAPID public key, base64url-encoded, or {@code null} when none could be made.
         */
        @Nullable String publicKey();

        void add(@NotNull String endpoint, @NotNull String p256dh, @NotNull String auth);

        void remove(@NotNull String endpoint);
    }

    private final Subscriptions subscriptions;

    public WebPushRoutes(@NotNull Subscriptions subscriptions) {
        this.subscriptions = subscriptions;
    }

    public void register(@NotNull WebAppRoutes.Registrar registrar) {
        registrar.route(PUSH_PATH, this::handle);
    }

    void handle(@NotNull HttpExchange exchange) throws IOException {
        // The JDK server matches contexts by prefix, so every path below /api/v1/push arrives here.
        switch (exchange.getRequestURI().getPath()) {
            case PUSH_PATH -> handleKey(exchange);
            case SUBSCRIBE_PATH -> handleSubscribe(exchange);
            case UNSUBSCRIBE_PATH -> handleUnsubscribe(exchange);
            default -> WebHttp.sendStatus(exchange, 404);
        }
    }

    private void handleKey(HttpExchange exchange) throws IOException {
        if (WebHttp.rejectUnlessGet(exchange)) return;
        String key = subscriptions.publicKey();
        if (key == null) {
            WebHttp.sendError(exchange, 503, "The IDE could not create push keys. See the IDE log.");
            return;
        }
        JsonObject body = new JsonObject();
        body.addProperty("publicKey", key);
        WebHttp.sendJson(exchange, 200, body);
    }

    private void handleSubscribe(HttpExchange exchange) throws IOException {
        if (WebHttp.rejectUnlessPost(exchange)) return;
        JsonObject body = WebHttp.readJsonObject(exchange);
        String endpoint = body == null ? null : WebHttp.stringField(body, ENDPOINT);
        JsonObject keys = body != null && body.get("keys") instanceof JsonObject k ? k : null;
        String p256dh = keys == null ? null : WebHttp.stringField(keys, "p256dh");
        String auth = keys == null ? null : WebHttp.stringField(keys, "auth");
        if (endpoint == null || p256dh == null || auth == null) {
            WebHttp.sendError(exchange, 400, "A subscription needs endpoint, keys.p256dh and keys.auth");
            return;
        }
        if (!endpoint.startsWith("https://")) {
            WebHttp.sendError(exchange, 400, "A push endpoint must be an https URL");
            return;
        }
        subscriptions.add(endpoint, p256dh, auth);
        WebHttp.sendStatus(exchange, 204);
    }

    private void handleUnsubscribe(HttpExchange exchange) throws IOException {
        if (WebHttp.rejectUnlessPost(exchange)) return;
        JsonObject body = WebHttp.readJsonObject(exchange);
        String endpoint = body == null ? null : WebHttp.stringField(body, ENDPOINT);
        if (endpoint == null) {
            WebHttp.sendError(exchange, 400, "endpoint is required");
            return;
        }
        subscriptions.remove(endpoint);
        WebHttp.sendStatus(exchange, 204);
    }
}
