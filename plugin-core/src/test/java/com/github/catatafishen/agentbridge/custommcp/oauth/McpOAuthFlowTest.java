package com.github.catatafishen.agentbridge.custommcp.oauth;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class McpOAuthFlowTest {

    private static final McpOAuthClient PUBLIC_CLIENT =
        new McpOAuthClient("https://auth.example.com/token", "registered-id", null, "https://mcp.example.com/mcp");

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    // ── parseTokenResponse ────────────────────────────────────────────────────

    @Test
    void parseTokenResponse_fullResponse_parsesAllFieldsAndKeepsClient() throws IOException {
        String json = """
            {
              "access_token": "eyJhbGciOi...",
              "refresh_token": "rt-abc123",
              "token_type": "Bearer",
              "expires_in": 3600
            }
            """;
        McpOAuthTokens tokens = McpOAuthFlow.parseTokenResponse(json, PUBLIC_CLIENT, null);
        assertEquals("eyJhbGciOi...", tokens.accessToken());
        assertEquals("rt-abc123", tokens.refreshToken());
        assertSame(PUBLIC_CLIENT, tokens.client());
        // expiresAtEpochMs should be roughly now + 3600s; allow 5s clock drift.
        long expected = System.currentTimeMillis() + 3_600_000;
        assertTrue(Math.abs(tokens.expiresAtEpochMs() - expected) < 5_000, "expiry should be ~now + 1h");
        assertFalse(tokens.isExpired());
    }

    @Test
    void parseTokenResponse_noRefreshToken_returnsNullRefreshToken() throws IOException {
        String json = """
            {"access_token": "at-only", "token_type": "Bearer", "expires_in": 60}
            """;
        McpOAuthTokens tokens = McpOAuthFlow.parseTokenResponse(json, null, null);
        assertEquals("at-only", tokens.accessToken());
        assertNull(tokens.refreshToken());
    }

    @Test
    void parseTokenResponse_refreshResponseWithoutRefreshToken_keepsPreviousOne() throws IOException {
        String json = """
            {"access_token": "at-new", "expires_in": 60}
            """;
        McpOAuthTokens tokens = McpOAuthFlow.parseTokenResponse(json, PUBLIC_CLIENT, "rt-old");
        assertEquals("rt-old", tokens.refreshToken());
    }

    @Test
    void parseTokenResponse_rotatedRefreshToken_replacesPreviousOne() throws IOException {
        String json = """
            {"access_token": "at-new", "refresh_token": "rt-rotated"}
            """;
        McpOAuthTokens tokens = McpOAuthFlow.parseTokenResponse(json, PUBLIC_CLIENT, "rt-old");
        assertEquals("rt-rotated", tokens.refreshToken());
    }

    @Test
    void parseTokenResponse_noExpiresIn_setsZeroExpiry() throws IOException {
        String json = """
            {"access_token": "at-no-expiry", "token_type": "Bearer"}
            """;
        McpOAuthTokens tokens = McpOAuthFlow.parseTokenResponse(json, null, null);
        assertEquals(0, tokens.expiresAtEpochMs());
        assertFalse(tokens.isExpired());
    }

    @Test
    void parseTokenResponse_missingAccessToken_throwsIOException() {
        String json = """
            {"token_type": "Bearer", "expires_in": 3600}
            """;
        assertThrows(IOException.class, () -> McpOAuthFlow.parseTokenResponse(json, null, null));
    }

    @Test
    void parseTokenResponse_nullAccessToken_throwsIOException() {
        String json = """
            {"access_token": null, "token_type": "Bearer"}
            """;
        assertThrows(IOException.class, () -> McpOAuthFlow.parseTokenResponse(json, null, null));
    }

    @Test
    void parseTokenResponse_invalidJson_throwsIOException() {
        assertThrows(IOException.class, () -> McpOAuthFlow.parseTokenResponse("not json", null, null));
    }

    // ── buildAuthUrl ─────────────────────────────────────────────────────────

    @Test
    void buildAuthUrl_containsAllRequiredParams() {
        String authEndpoint = "https://auth.example.com/authorize";
        String url = McpOAuthFlow.buildAuthUrl(authEndpoint, PUBLIC_CLIENT, "http://localhost:54321/callback",
            McpOAuthPkce.generate().challenge(), McpOAuthPkce.generateState(), null);

        assertTrue(url.startsWith(authEndpoint + "?"), "should start with auth endpoint");
        assertTrue(url.contains("response_type=code"), "should contain response_type=code");
        assertTrue(url.contains("client_id=registered-id"), "should use the registered client id");
        assertTrue(url.contains("code_challenge_method=S256"), "should contain code_challenge_method=S256");
        assertTrue(url.contains("code_challenge="), "should contain code_challenge");
        assertTrue(url.contains("redirect_uri=http%3A%2F%2Flocalhost%3A54321%2Fcallback"), "should contain redirect_uri");
        assertTrue(url.contains("state="), "should contain state");
    }

    @Test
    void buildAuthUrl_includesResourceIndicator() {
        String url = McpOAuthFlow.buildAuthUrl("https://auth.example.com/authorize", PUBLIC_CLIENT,
            "http://localhost:1/callback", "c", "s", null);
        assertTrue(url.contains("resource=https%3A%2F%2Fmcp.example.com%2Fmcp"), url);
    }

    @Test
    void buildAuthUrl_legacyClientWithoutResource_omitsResource() {
        McpOAuthClient legacy = new McpOAuthClient("https://a/token", "agentbridge", null, null);
        String url = McpOAuthFlow.buildAuthUrl("https://a/authorize", legacy, "http://localhost:1/callback", "c", "s", null);
        assertFalse(url.contains("resource="), url);
    }

    @Test
    void buildAuthUrl_includesScopeWhenProvided() {
        String url = McpOAuthFlow.buildAuthUrl("https://auth.example.com/authorize", PUBLIC_CLIENT,
            "http://localhost:1/callback", "c", "s", "read write");
        assertTrue(url.contains("scope=read+write"), "should contain scope parameter");
    }

    @Test
    void buildAuthUrl_omitsScopeWhenNull() {
        String url = McpOAuthFlow.buildAuthUrl("https://auth.example.com/authorize", PUBLIC_CLIENT,
            "http://localhost:1/callback", "c", "s", null);
        assertFalse(url.contains("scope="), "should not contain scope param when null");
    }

    @Test
    void buildAuthUrl_endpointWithQuery_appendsWithAmpersand() {
        String url = McpOAuthFlow.buildAuthUrl("https://auth.example.com/authorize?tenant=x", PUBLIC_CLIENT,
            "http://localhost:1/callback", "c", "s", null);
        assertTrue(url.startsWith("https://auth.example.com/authorize?tenant=x&response_type=code"), url);
    }

    // ── refresh ──────────────────────────────────────────────────────────────

    @Test
    void refresh_postsToStoredTokenEndpointWithStoredClient() throws IOException {
        AtomicReference<String> requestBody = new AtomicReference<>();
        String tokenEndpoint = startTokenEndpoint(requestBody, """
            {"access_token": "at-refreshed", "expires_in": 3600}
            """);
        McpOAuthClient client = new McpOAuthClient(tokenEndpoint, "dyn-client", "dyn-secret", "https://mcp.example.com/mcp");
        McpOAuthTokens stored = new McpOAuthTokens("at-old", "rt-1", 1, client);

        McpOAuthTokens refreshed = McpOAuthFlow.refresh("https://mcp.example.com/mcp", stored);

        assertNotNull(refreshed);
        assertEquals("at-refreshed", refreshed.accessToken());
        assertEquals("rt-1", refreshed.refreshToken(), "a refresh response without refresh_token keeps the old one");
        assertSame(client, refreshed.client());
        String body = requestBody.get();
        assertTrue(body.contains("grant_type=refresh_token"), body);
        assertTrue(body.contains("refresh_token=rt-1"), body);
        assertTrue(body.contains("client_id=dyn-client"), body);
        assertTrue(body.contains("client_secret=dyn-secret"), body);
        assertTrue(body.contains("resource=https%3A%2F%2Fmcp.example.com%2Fmcp"), body);
    }

    @Test
    void refresh_withoutRefreshToken_returnsNull() {
        McpOAuthTokens stored = new McpOAuthTokens("at", null, 1, PUBLIC_CLIENT);
        assertNull(McpOAuthFlow.refresh("https://mcp.example.com/mcp", stored));
    }

    @Test
    void refresh_rejectedByServer_returnsNull() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            byte[] bytes = "{\"error\":\"invalid_grant\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(400, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        String tokenEndpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/token";
        McpOAuthTokens stored = new McpOAuthTokens("at", "rt", 1, new McpOAuthClient(tokenEndpoint, "c", null, null));

        assertNull(McpOAuthFlow.refresh("https://mcp.example.com/mcp", stored));
    }

    private String startTokenEndpoint(AtomicReference<String> requestBody, String response) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/token";
    }
}
