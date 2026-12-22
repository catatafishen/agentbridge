package com.github.copilot.mcp;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Keeps the Streamable HTTP server-to-client stream ({@code GET /mcp}) open for the proxy's
 * session and writes every message the server sends on it to the agent, such as
 * {@code notifications/tools/list_changed} after a custom MCP server is switched on or off.
 *
 * <p>Without it the agent would only ever see responses to its own requests: the stdin loop
 * forwards one POST per message and has no way to receive anything the server starts.</p>
 *
 * <p>The stream is reopened when it drops, with a growing delay. When the server rejects the
 * session (404 or 400) the listener waits for the stdin loop to initialize a new one. When the
 * server does not offer the stream at all (405, from a plugin version without it), the listener
 * stops.</p>
 */
final class McpNotificationListener implements Runnable {

    private static final Logger LOG = Logger.getLogger(McpNotificationListener.class.getName());
    private static final String SESSION_ID_HEADER = "Mcp-Session-Id";
    private static final int CONNECT_TIMEOUT_MS = 2_000;
    /**
     * The server sends a keep-alive comment every 30 seconds, so three missed ones mean the
     * connection is dead even if no error reached this end.
     */
    private static final int READ_TIMEOUT_MS = 90_000;
    static final long INITIAL_BACKOFF_MS = 1_000;
    static final long MAX_BACKOFF_MS = 30_000;

    /**
     * How one attempt to hold the stream open ended.
     */
    enum Outcome {
        /**
         * The stream was open and then ended; reconnect.
         */
        ENDED,
        /**
         * Could not connect, or the server refused for a reason that may pass; retry later.
         */
        FAILED,
        /**
         * The server does not know the session; wait for a new one.
         */
        SESSION_REJECTED,
        /**
         * The server does not offer the stream; stop.
         */
        UNSUPPORTED
    }

    private final String mcpUrl;
    private final ProxySession session;
    private final Consumer<String> sink;

    /**
     * @param mcpUrl  the endpoint the proxy posts to
     * @param session the proxy's current session id
     * @param sink    writes a message to the agent
     */
    McpNotificationListener(String mcpUrl, ProxySession session, Consumer<String> sink) {
        this.mcpUrl = mcpUrl;
        this.session = session;
        this.sink = sink;
    }

    /**
     * Starts the listener on a daemon thread, so it never keeps the proxy process alive.
     */
    static void start(String mcpUrl, ProxySession session, Consumer<String> sink) {
        Thread thread = new Thread(new McpNotificationListener(mcpUrl, session, sink), "mcp-notifications");
        thread.setDaemon(true);
        thread.start();
    }

    @Override
    public void run() {
        try {
            listen();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void listen() throws InterruptedException {
        String rejected = null;
        long backoff = INITIAL_BACKOFF_MS;
        while (!Thread.currentThread().isInterrupted()) {
            String sessionId = session.awaitOtherThan(rejected, 0);
            Outcome outcome = openStream(sessionId);
            switch (outcome) {
                case UNSUPPORTED -> {
                    LOG.log(Level.INFO, "Server offers no MCP notification stream; tool list changes will not reach the agent");
                    return;
                }
                case SESSION_REJECTED -> {
                    rejected = sessionId;
                    backoff = INITIAL_BACKOFF_MS;
                }
                case ENDED, FAILED -> {
                    rejected = null;
                    if (outcome == Outcome.ENDED) backoff = INITIAL_BACKOFF_MS;
                    // Wakes early when the stdin loop starts a new session.
                    session.awaitOtherThan(sessionId, backoff);
                    backoff = nextBackoff(backoff);
                }
            }
        }
    }

    static long nextBackoff(long current) {
        return Math.min(current * 2, MAX_BACKOFF_MS);
    }

    /**
     * Opens the stream for {@code sessionId} and forwards its messages until it ends.
     */
    Outcome openStream(String sessionId) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) URI.create(mcpUrl).toURL().openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestProperty("Accept", "text/event-stream");
            conn.setRequestProperty(SESSION_ID_HEADER, sessionId);
            int status = conn.getResponseCode();
            Outcome refused = classify(status);
            if (refused != null) return refused;
            try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                SseEventReader.readEvents(reader, sink);
            }
            return Outcome.ENDED;
        } catch (IOException e) {
            LOG.log(Level.FINE, "MCP notification stream dropped", e);
            return Outcome.FAILED;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * What a response status means for the stream, or null when the stream is open (200).
     */
    static Outcome classify(int status) {
        return switch (status) {
            case 200 -> null;
            case 400, 404 -> Outcome.SESSION_REJECTED;
            case 405, 406, 501 -> Outcome.UNSUPPORTED;
            default -> Outcome.FAILED;
        };
    }
}
