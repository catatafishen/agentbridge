package com.github.catatafishen.agentbridge.services.web;

import com.github.catatafishen.agentbridge.services.LiveToolCallEntry;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * The Activity view's API: the agent's recent MCP tool calls ({@code GET /api/v1/activity}, then
 * {@value #TOOLS_EVENT} events), one call in full, and the agent's session directory.
 *
 * <p>Tool calls change several times a second while the agent works. Changes are gathered for
 * {@value #BATCH_MILLIS} ms and only the calls that changed are sent, so a phone is not sent the
 * whole list each time. When the list was cleared the event says {@code replace}, and carries the
 * whole list.</p>
 */
public final class WebActivityRoutes {

    public static final String TOOLS_EVENT = "activity.tools";
    static final long BATCH_MILLIS = 250;

    // S1075 is about locations that differ between deployments; this is a route of this server.
    @SuppressWarnings("java:S1075")
    static final String BASE_PATH = "/api/v1/activity";

    /**
     * Where the activity comes from; implemented over the IDE's services.
     */
    public interface Source {
        /**
         * The recent tool calls, oldest first.
         */
        @NotNull List<LiveToolCallEntry> toolCalls();

        /**
         * The active agent's session directory, or {@code null} while there is none.
         */
        @Nullable Path sessionDirectory();
    }

    private final WebEventBus events;
    private final BooleanSupplier active;
    private final Source source;
    private final WebChatFeed.Scheduler scheduler;

    /**
     * The summaries last published, by call id, to tell which calls changed since.
     */
    private Map<Long, JsonObject> published = new HashMap<>();
    private long newestPublished = -1;
    private boolean flushScheduled;

    /**
     * @param active whether anything can be listening, i.e. the web server is running
     */
    public WebActivityRoutes(@NotNull WebEventBus events, @NotNull BooleanSupplier active,
                             @NotNull Source source, @NotNull WebChatFeed.Scheduler scheduler) {
        this.events = events;
        this.active = active;
        this.source = source;
        this.scheduler = scheduler;
    }

    public void register(@NotNull WebAppRoutes.Registrar registrar) {
        registrar.route(BASE_PATH, this::handle);
    }

    /**
     * Call whenever the tool calls change; the change is published after a short wait.
     */
    public synchronized void toolCallsChanged() {
        if (flushScheduled || !active.getAsBoolean()) return;
        flushScheduled = true;
        scheduler.schedule(this::flush, BATCH_MILLIS);
    }

    synchronized void flush() {
        flushScheduled = false;
        if (!active.getAsBoolean()) return;
        List<LiveToolCallEntry> entries = source.toolCalls();
        // Old calls are dropped one at a time from the start, so the newest one published is only
        // missing when the list was cleared.
        boolean cleared = newestPublished >= 0
            && entries.stream().noneMatch(entry -> entry.callId() == newestPublished);
        JsonArray all = WebActivitySerializer.toolCalls(entries);
        JsonArray changed = new JsonArray();
        Map<Long, JsonObject> current = new HashMap<>();
        for (JsonElement element : all) {
            JsonObject summary = element.getAsJsonObject();
            long id = summary.get("id").getAsLong();
            current.put(id, summary);
            if (!summary.equals(published.get(id))) changed.add(summary);
        }
        published = current;
        newestPublished = entries.isEmpty() ? -1 : entries.getLast().callId();
        if (!cleared && changed.isEmpty()) return;
        JsonObject data = new JsonObject();
        data.add("tools", cleared ? all : changed);
        data.addProperty("replace", cleared);
        events.publish(TOOLS_EVENT, data);
    }

    @NotNull JsonObject snapshot() {
        JsonObject json = new JsonObject();
        json.add("tools", WebActivitySerializer.toolCalls(source.toolCalls()));
        return json;
    }

    void handle(@NotNull HttpExchange exchange) throws IOException {
        // The JDK server matches contexts by prefix, so every path below the base arrives here.
        if (WebHttp.rejectUnlessGet(exchange)) return;
        switch (exchange.getRequestURI().getPath()) {
            case BASE_PATH -> WebHttp.sendSnapshot(exchange, events, this::snapshot);
            case BASE_PATH + "/tool" -> handleToolCall(exchange);
            case BASE_PATH + "/session" -> WebHttp.sendJson(exchange, 200, WebActivitySerializer.session(
                WebSessionContent.read(source.sessionDirectory())));
            default -> WebHttp.sendStatus(exchange, 404);
        }
    }

    private void handleToolCall(HttpExchange exchange) throws IOException {
        LiveToolCallEntry entry = findToolCall(WebHttp.queryParameter(exchange, "id"));
        if (entry == null) {
            WebHttp.sendError(exchange, 404, "no recent tool call has this id");
            return;
        }
        WebHttp.sendJson(exchange, 200, WebActivitySerializer.toolCallDetail(entry));
    }

    private @Nullable LiveToolCallEntry findToolCall(@Nullable String id) {
        if (id == null) return null;
        long callId;
        try {
            callId = Long.parseLong(id);
        } catch (NumberFormatException e) {
            return null;
        }
        for (LiveToolCallEntry entry : source.toolCalls()) {
            if (entry.callId() == callId) return entry;
        }
        return null;
    }
}
