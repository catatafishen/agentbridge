package com.github.copilot.mcp;

import com.github.copilot.mcp.McpNotificationListener.Outcome;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@DisplayName("McpNotificationListener")
class McpNotificationListenerTest {

    private static final String NOTIFICATION =
        "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}";

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    private String serve(int status, String body, AtomicReference<HttpExchange> seen) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            seen.set(exchange);
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            }
            exchange.close();
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
    }

    @Test
    @DisplayName("forwards each message on the stream, then reports that it ended")
    void forwardsMessages() throws IOException {
        AtomicReference<HttpExchange> seen = new AtomicReference<>();
        String url = serve(200, ": keepalive\n\nevent: message\ndata: " + NOTIFICATION + "\n\n", seen);
        List<String> forwarded = new ArrayList<>();

        Outcome outcome = new McpNotificationListener(url, new ProxySession(), forwarded::add).openStream("s1");

        assertEquals(Outcome.ENDED, outcome);
        assertEquals(List.of(NOTIFICATION), forwarded);
        assertEquals("GET", seen.get().getRequestMethod());
        assertEquals("s1", seen.get().getRequestHeaders().getFirst("Mcp-Session-Id"));
        assertEquals("text/event-stream", seen.get().getRequestHeaders().getFirst("Accept"));
    }

    @Test
    @DisplayName("an unknown session is reported as rejected")
    void unknownSession() throws IOException {
        String url = serve(404, "", new AtomicReference<>());
        assertEquals(Outcome.SESSION_REJECTED,
            new McpNotificationListener(url, new ProxySession(), m -> {
            }).openStream("gone"));
    }

    @Test
    @DisplayName("a server without the stream is reported as unsupported")
    void serverWithoutStream() throws IOException {
        String url = serve(405, "", new AtomicReference<>());
        assertEquals(Outcome.UNSUPPORTED,
            new McpNotificationListener(url, new ProxySession(), m -> {
            }).openStream("s1"));
    }

    @Test
    @DisplayName("a server that cannot be reached is reported as failed")
    void unreachable() throws IOException {
        String url = serve(200, "", new AtomicReference<>());
        server.stop(0);
        server = null;
        assertEquals(Outcome.FAILED,
            new McpNotificationListener(url, new ProxySession(), m -> {
            }).openStream("s1"));
    }

    @Test
    @DisplayName("status codes map to outcomes")
    void classify() {
        assertNull(McpNotificationListener.classify(200));
        assertEquals(Outcome.SESSION_REJECTED, McpNotificationListener.classify(400));
        assertEquals(Outcome.SESSION_REJECTED, McpNotificationListener.classify(404));
        assertEquals(Outcome.UNSUPPORTED, McpNotificationListener.classify(405));
        assertEquals(Outcome.UNSUPPORTED, McpNotificationListener.classify(406));
        assertEquals(Outcome.FAILED, McpNotificationListener.classify(503));
        assertEquals(Outcome.FAILED, McpNotificationListener.classify(500));
    }

    @Test
    @DisplayName("the retry delay doubles up to its maximum")
    void backoff() {
        assertEquals(2_000, McpNotificationListener.nextBackoff(McpNotificationListener.INITIAL_BACKOFF_MS));
        assertEquals(McpNotificationListener.MAX_BACKOFF_MS, McpNotificationListener.nextBackoff(20_000));
        assertEquals(McpNotificationListener.MAX_BACKOFF_MS,
            McpNotificationListener.nextBackoff(McpNotificationListener.MAX_BACKOFF_MS));
    }
}
