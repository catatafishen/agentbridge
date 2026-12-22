package com.github.catatafishen.agentbridge.services;

import com.intellij.openapi.diagnostic.Logger;
import com.sun.net.httpserver.HttpExchange;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The Streamable HTTP server-to-client streams: one {@code GET /mcp} event stream per MCP session,
 * over which the server sends messages it starts itself, such as {@code notifications/tools/list_changed}.
 *
 * <p>The stdio proxy opens one for its session after {@code initialize}. Requests and responses
 * still go over short-lived POSTs; this stream only ever carries server-initiated notifications,
 * plus keep-alive comments so a dead peer is noticed.</p>
 *
 * <p>Each stream holds one HTTP server thread for as long as it is open, which is why the number
 * of streams is capped below the server's thread pool size.</p>
 */
final class McpNotificationStreams {

    private static final Logger LOG = Logger.getInstance(McpNotificationStreams.class);
    private static final String MESSAGE_EVENT = "message";

    private final int maxStreams;
    private final Map<String, SseSession> streams = new ConcurrentHashMap<>();

    McpNotificationStreams(int maxStreams) {
        this.maxStreams = maxStreams;
    }

    /**
     * Opens a stream for {@code sessionId} and blocks until it is closed, either by the client
     * disconnecting or by {@link #close}. A second stream for the same session replaces the first.
     *
     * @return {@code false} without touching the exchange when the stream limit is reached
     */
    boolean serve(@NotNull HttpExchange exchange, @NotNull String sessionId) throws IOException {
        if (!streams.containsKey(sessionId) && streams.size() >= maxStreams) {
            return false;
        }
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        exchange.sendResponseHeaders(200, 0);

        SseSession stream = new SseSession(exchange);
        SseSession replaced = streams.put(sessionId, stream);
        if (replaced != null) replaced.close();
        LOG.info("MCP notification stream opened for session " + sessionId);
        try {
            stream.awaitClose();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            streams.remove(sessionId, stream);
            stream.close();
            LOG.info("MCP notification stream closed for session " + sessionId);
        }
        return true;
    }

    /**
     * Sends a JSON-RPC message to every open stream, dropping the ones whose client has gone.
     */
    void broadcast(@NotNull String jsonRpcMessage) {
        for (Map.Entry<String, SseSession> entry : streams.entrySet()) {
            try {
                entry.getValue().sendEvent(MESSAGE_EVENT, jsonRpcMessage);
            } catch (IOException e) {
                LOG.info("MCP notification stream for session " + entry.getKey() + " is gone: " + e.getMessage());
                close(entry.getKey());
            }
        }
    }

    /**
     * Sends a keep-alive comment on every stream, so proxies and clients do not time it out.
     */
    void sendKeepAlive() {
        for (Map.Entry<String, SseSession> entry : streams.entrySet()) {
            try {
                entry.getValue().sendKeepAlive();
            } catch (IOException e) {
                close(entry.getKey());
            }
        }
    }

    /**
     * Closes the stream of a session that has ended; a no-op when it has none.
     */
    void close(@NotNull String sessionId) {
        SseSession stream = streams.remove(sessionId);
        if (stream != null) stream.close();
    }

    void closeAll() {
        for (String sessionId : List.copyOf(streams.keySet())) {
            close(sessionId);
        }
    }

    int size() {
        return streams.size();
    }
}
