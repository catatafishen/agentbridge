package com.github.catatafishen.agentbridge.services.web;

import com.github.catatafishen.agentbridge.psi.review.AgentEditSession.RevertGateAction;
import com.github.catatafishen.agentbridge.psi.review.ReviewItem;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

/**
 * The Changes view's API: the files the agent changed ({@code GET /api/v1/review}, then
 * {@value #REVIEW_EVENT} events), the diff of one, and approving or reverting them.
 *
 * <p>Actions only accept a file that is currently tracked, named by its project-relative path, so
 * the browser cannot reach any other file through them. They run on {@code ui}, as the IDE's own
 * review controls do, and answer 204 once queued; the result arrives as an event.</p>
 */
public final class WebReviewRoutes {

    public static final String REVIEW_EVENT = "review";

    // S1075 is about locations that differ between deployments; this is a route of this server.
    @SuppressWarnings("java:S1075")
    static final String BASE_PATH = "/api/v1/review";
    static final int MAX_REASON_LENGTH = 2000;

    private static final String FIELD_PATH = "path";

    /** What the browser's revert choices map to; they mirror the IDE's revert dialog. */
    private static final Map<String, RevertGateAction> REVERT_MODES = Map.of(
        "revert", RevertGateAction.DEFAULT,
        "continue", RevertGateAction.CONTINUE_REVIEWING,
        "send-now", RevertGateAction.SEND_NOW);

    /** The review session as these routes use it; implemented over {@code AgentEditSession}. */
    public interface Review {
        @NotNull List<ReviewItem> items();

        boolean gateActive();

        /** The current text of a tracked file; see {@code AgentEditSession#currentContent}. */
        @Nullable String currentContent(@NotNull String absolutePath);

        void approve(@NotNull String absolutePath);

        void unapprove(@NotNull String absolutePath);

        void approveAll();

        void revert(@NotNull String absolutePath, @Nullable String reason, @NotNull RevertGateAction action);
    }

    private final WebEventBus events;
    private final BooleanSupplier active;
    private final Review review;
    private final Executor ui;

    /**
     * @param active whether anything can be listening, i.e. the web server is running
     * @param ui     where actions run; the IDE's event dispatch thread
     */
    public WebReviewRoutes(@NotNull WebEventBus events, @NotNull BooleanSupplier active,
                           @NotNull Review review, @NotNull Executor ui) {
        this.events = events;
        this.active = active;
        this.review = review;
        this.ui = ui;
    }

    public void register(@NotNull WebAppRoutes.Registrar registrar) {
        registrar.route(BASE_PATH, this::handle);
    }

    /** Publishes the review list to every connected browser. Call whenever it changes. */
    public void publish() {
        if (!active.getAsBoolean()) return;
        events.publish(REVIEW_EVENT, snapshot());
    }

    @NotNull JsonObject snapshot() {
        return WebReviewSerializer.review(review.items(), review.gateActive());
    }

    void handle(@NotNull HttpExchange exchange) throws IOException {
        // The JDK server matches contexts by prefix, so every path below the base arrives here.
        String path = exchange.getRequestURI().getPath();
        switch (path) {
            case BASE_PATH -> handleSnapshot(exchange);
            case BASE_PATH + "/diff" -> handleDiff(exchange);
            case BASE_PATH + "/approve" -> handleFileAction(exchange, review::approve);
            case BASE_PATH + "/unapprove" -> handleFileAction(exchange, review::unapprove);
            case BASE_PATH + "/approve-all" -> handleApproveAll(exchange);
            case BASE_PATH + "/revert" -> handleRevert(exchange);
            default -> WebHttp.sendStatus(exchange, 404);
        }
    }

    private void handleSnapshot(HttpExchange exchange) throws IOException {
        if (WebHttp.rejectUnlessGet(exchange)) return;
        WebHttp.sendSnapshot(exchange, events, this::snapshot);
    }

    private void handleDiff(HttpExchange exchange) throws IOException {
        if (WebHttp.rejectUnlessGet(exchange)) return;
        ReviewItem item = find(queryParameter(exchange.getRequestURI().getRawQuery(), FIELD_PATH));
        if (item == null) {
            sendNotTracked(exchange);
            return;
        }
        String after = item.status() == ReviewItem.Status.DELETED ? null : review.currentContent(item.path());
        WebHttp.sendJson(exchange, 200, WebReviewSerializer.diff(item, WebDiffBuilder.build(item.beforeContent(), after)));
    }

    private interface FileAction {
        void run(@NotNull String absolutePath);
    }

    private void handleFileAction(HttpExchange exchange, FileAction action) throws IOException {
        if (WebHttp.rejectUnlessPost(exchange)) return;
        JsonObject body = WebHttp.readJsonObject(exchange);
        ReviewItem item = body != null ? find(WebHttp.stringField(body, FIELD_PATH)) : null;
        if (item == null) {
            sendNotTracked(exchange);
            return;
        }
        String absolutePath = item.path();
        ui.execute(() -> action.run(absolutePath));
        WebHttp.sendStatus(exchange, 204);
    }

    private void handleApproveAll(HttpExchange exchange) throws IOException {
        if (WebHttp.rejectUnlessPost(exchange)) return;
        ui.execute(review::approveAll);
        WebHttp.sendStatus(exchange, 204);
    }

    private void handleRevert(HttpExchange exchange) throws IOException {
        if (WebHttp.rejectUnlessPost(exchange)) return;
        JsonObject body = WebHttp.readJsonObject(exchange);
        if (body == null) {
            WebHttp.sendError(exchange, 400, "expected a JSON object");
            return;
        }
        String modeName = WebHttp.stringField(body, "mode");
        RevertGateAction mode = modeName != null ? REVERT_MODES.get(modeName) : null;
        if (mode == null) {
            WebHttp.sendError(exchange, 400, "mode must be one of " + String.join(", ", REVERT_MODES.keySet()));
            return;
        }
        String reason = WebHttp.stringField(body, "reason");
        if (reason != null && reason.length() > MAX_REASON_LENGTH) {
            WebHttp.sendError(exchange, 400, "reason is longer than " + MAX_REASON_LENGTH + " characters");
            return;
        }
        ReviewItem item = find(WebHttp.stringField(body, FIELD_PATH));
        if (item == null) {
            sendNotTracked(exchange);
            return;
        }
        String absolutePath = item.path();
        ui.execute(() -> review.revert(absolutePath, reason, mode));
        WebHttp.sendStatus(exchange, 204);
    }

    /** The tracked file with this project-relative path, or {@code null}. */
    private @Nullable ReviewItem find(@Nullable String relativePath) {
        if (relativePath == null) return null;
        for (ReviewItem item : review.items()) {
            if (item.relativePath().equals(relativePath)) return item;
        }
        return null;
    }

    private static void sendNotTracked(HttpExchange exchange) throws IOException {
        WebHttp.sendError(exchange, 404, "not a file the agent changed");
    }

    /** One decoded query parameter, or {@code null}. */
    static @Nullable String queryParameter(@Nullable String rawQuery, @NotNull String name) {
        if (rawQuery == null) return null;
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            String key = eq < 0 ? pair : pair.substring(0, eq);
            if (!key.equals(name)) continue;
            String value = eq < 0 ? "" : pair.substring(eq + 1);
            try {
                return URLDecoder.decode(value, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                // Malformed percent-encoding; no tracked file has such a name.
                return null;
            }
        }
        return null;
    }
}
