package com.github.catatafishen.agentbridge.services.web;

import com.github.catatafishen.agentbridge.bridge.EntryData;
import com.github.catatafishen.agentbridge.session.db.ConversationService;
import com.github.catatafishen.agentbridge.session.db.SessionSearch;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.List;

/**
 * The History view's API, over the conversation database the IDE's session picker searches:
 *
 * <ul>
 *   <li>{@code GET /api/v1/history?q=&branch=&offset=}: a page of sessions, most recently active
 *       first, with whether more follow, and the branches to filter by.</li>
 *   <li>{@code GET /api/v1/history/session?id=}: one session with its turns.</li>
 *   <li>{@code GET /api/v1/history/turn?id=}: the transcript of one turn.</li>
 * </ul>
 *
 * <p>History changes only when a turn ends, so it is read on request rather than streamed.</p>
 */
public final class WebHistoryRoutes {

    static final int PAGE_SIZE = 30;

    // S1075 is about locations that differ between deployments; this is a route of this server.
    @SuppressWarnings("java:S1075")
    static final String BASE_PATH = "/api/v1/history";

    private static final String ID = "id";

    /**
     * Where the history comes from; implemented over {@link ConversationService}.
     */
    public interface Source {
        @NotNull List<SessionSearch.SessionSummary> search(@NotNull SessionSearch.Params params);

        @Nullable ConversationService.SessionRecord session(@NotNull String id);

        @NotNull List<SessionSearch.TurnPreview> turns(@NotNull String sessionId);

        /**
         * Empty for an unknown turn.
         */
        @NotNull List<EntryData> turnEntries(@NotNull String turnId);

        /**
         * Every branch a session touched, most recently used first.
         */
        @NotNull List<String> branches();

        /**
         * The session the chat continues, or {@code null} when a fresh one starts.
         */
        @Nullable String currentSessionId();
    }

    private final Source source;

    public WebHistoryRoutes(@NotNull Source source) {
        this.source = source;
    }

    public void register(@NotNull WebAppRoutes.Registrar registrar) {
        registrar.route(BASE_PATH, this::handle);
    }

    void handle(@NotNull HttpExchange exchange) throws IOException {
        // The JDK server matches contexts by prefix, so every path below the base arrives here.
        if (WebHttp.rejectUnlessGet(exchange)) return;
        switch (exchange.getRequestURI().getPath()) {
            case BASE_PATH -> handleSearch(exchange);
            case BASE_PATH + "/session" -> handleSession(exchange);
            case BASE_PATH + "/turn" -> handleTurn(exchange);
            default -> WebHttp.sendStatus(exchange, 404);
        }
    }

    private void handleSearch(HttpExchange exchange) throws IOException {
        int offset = parseOffset(WebHttp.queryParameter(exchange, "offset"));
        if (offset < 0) {
            WebHttp.sendError(exchange, 400, "offset must be a whole number of 0 or more");
            return;
        }
        String text = WebHttp.queryParameter(exchange, "q");
        String branch = WebHttp.queryParameter(exchange, "branch");
        // One more than a page, to tell whether another page follows.
        List<SessionSearch.SessionSummary> found = source.search(new SessionSearch.Params(
            text, null, branch, null, 0, false, PAGE_SIZE + 1, offset));
        String current = source.currentSessionId();
        JsonArray sessions = new JsonArray();
        for (SessionSearch.SessionSummary session : found.subList(0, Math.min(found.size(), PAGE_SIZE))) {
            sessions.add(WebHistorySerializer.session(session, current));
        }
        JsonArray branches = new JsonArray();
        source.branches().forEach(branches::add);
        JsonObject body = new JsonObject();
        body.add("sessions", sessions);
        body.addProperty("hasMore", found.size() > PAGE_SIZE);
        body.add("branches", branches);
        WebHttp.sendJson(exchange, 200, body);
    }

    /**
     * The offset, 0 when absent, or -1 when it is not a whole number of 0 or more.
     */
    static int parseOffset(@Nullable String value) {
        if (value == null || value.isEmpty()) return 0;
        try {
            return Math.max(-1, Integer.parseInt(value));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private void handleSession(HttpExchange exchange) throws IOException {
        String id = WebHttp.queryParameter(exchange, ID);
        ConversationService.SessionRecord session = id == null || id.isEmpty() ? null : source.session(id);
        if (session == null) {
            WebHttp.sendError(exchange, 404, "no session has this id");
            return;
        }
        WebHttp.sendJson(exchange, 200,
            WebHistorySerializer.sessionHead(session, source.turns(session.id()), source.currentSessionId()));
    }

    private void handleTurn(HttpExchange exchange) throws IOException {
        String id = WebHttp.queryParameter(exchange, ID);
        List<EntryData> entries = id == null || id.isEmpty() ? List.of() : source.turnEntries(id);
        if (entries.isEmpty()) {
            WebHttp.sendError(exchange, 404, "no turn has this id");
            return;
        }
        WebHttp.sendJson(exchange, 200, WebHistorySerializer.turnEntries(entries));
    }
}
