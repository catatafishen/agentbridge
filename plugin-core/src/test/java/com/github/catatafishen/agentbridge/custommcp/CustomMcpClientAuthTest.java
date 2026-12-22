package com.github.catatafishen.agentbridge.custommcp;

import com.github.catatafishen.agentbridge.custommcp.oauth.McpOAuthRequiredException;
import com.github.catatafishen.agentbridge.psi.ToolResult;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link CustomMcpClient}'s handling of HTTP 401: challenge parsing, one silent token refresh
 * and retry, and the error a tool call returns when the user must sign in again.
 */
class CustomMcpClientAuthTest {

    private static final String PRM_URL = "https://mcp.example.com/.well-known/oauth-protected-resource";
    private static final String CHALLENGE = "Bearer resource_metadata=\"" + PRM_URL + "\", scope=\"mcp\"";
    private static final String INITIALIZE_RESULT = """
        {"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-03-26","capabilities":{},"serverInfo":{"name":"t","version":"1"}}}""";

    private HttpServer server;
    private String serverUrl;
    /**
     * Authorization header of every request the stub received, in order ({@code ""} when absent).
     */
    private final List<String> authHeaders = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void unauthorized_withoutRefresher_throwsWithParsedChallenge() {
        acceptOnlyToken("good");

        CustomMcpClient client = new CustomMcpClient(serverUrl, "stale", Map.of());
        McpOAuthRequiredException e = assertThrows(McpOAuthRequiredException.class, client::initialize);

        assertEquals(PRM_URL, e.getChallenge().resourceMetadataUrl());
        assertEquals("mcp", e.getChallenge().scope());
    }

    @Test
    void unauthorized_refresherSuppliesNewToken_retriesOnceWithIt() {
        acceptOnlyToken("fresh");
        AtomicInteger refreshes = new AtomicInteger();

        CustomMcpClient client = new CustomMcpClient(serverUrl, "expired", Map.of(), () -> {
            refreshes.incrementAndGet();
            return "fresh";
        });

        assertDoesNotThrow(client::initialize);
        assertEquals(1, refreshes.get());
        assertEquals(List.of("Bearer expired", "Bearer fresh"), authHeaders);
    }

    @Test
    void unauthorized_refreshedTokenAlsoRejected_givesUpAfterOneRetry() {
        acceptOnlyToken("never");
        AtomicInteger refreshes = new AtomicInteger();

        CustomMcpClient client = new CustomMcpClient(serverUrl, "a", Map.of(), () -> "b" + refreshes.incrementAndGet());

        assertThrows(McpOAuthRequiredException.class, client::initialize);
        assertEquals(1, refreshes.get(), "a rejected refreshed token must not loop");
        assertEquals(2, authHeaders.size());
    }

    @Test
    void unauthorized_refresherReturnsNull_throws() {
        acceptOnlyToken("good");

        CustomMcpClient client = new CustomMcpClient(serverUrl, "stale", Map.of(), () -> null);

        assertThrows(McpOAuthRequiredException.class, client::initialize);
        assertEquals(1, authHeaders.size(), "no retry without a new token");
    }

    @Test
    void unauthorized_refresherReturnsSameToken_doesNotRetry() {
        acceptOnlyToken("good");

        CustomMcpClient client = new CustomMcpClient(serverUrl, "stale", Map.of(), () -> "stale");

        assertThrows(McpOAuthRequiredException.class, client::initialize);
        assertEquals(1, authHeaders.size());
    }

    @Test
    void toolCall_needsNewSignIn_returnsErrorResultSayingSo() {
        acceptOnlyToken("good");

        CustomMcpClient client = new CustomMcpClient(serverUrl, "stale", Map.of(), () -> null);
        ToolResult result = client.callTool("echo", new JsonObject());

        assertTrue(result.isError());
        assertNotNull(result.content());
        assertTrue(result.content().startsWith("Error: "), result.content());
        assertTrue(result.content().contains("sign in again"), result.content());
    }

    /**
     * Answers {@code initialize} for {@code Bearer <token>} and 401 with {@link #CHALLENGE} otherwise.
     */
    private void acceptOnlyToken(String token) {
        server.createContext("/mcp", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                String auth = exchange.getRequestHeaders().getFirst("Authorization");
                authHeaders.add(auth == null ? "" : auth);
                if (("Bearer " + token).equals(auth)) {
                    respond(exchange, 200, INITIALIZE_RESULT);
                } else {
                    exchange.getResponseHeaders().add("WWW-Authenticate", CHALLENGE);
                    respond(exchange, 401, "");
                }
            } finally {
                exchange.close();
            }
        });
        server.start();
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        }
    }
}
