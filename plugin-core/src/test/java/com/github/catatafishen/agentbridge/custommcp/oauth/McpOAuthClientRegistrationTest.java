package com.github.catatafishen.agentbridge.custommcp.oauth;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class McpOAuthClientRegistrationTest {

    private static final String REDIRECT = "http://localhost:4242/callback";

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    @Test
    void buildRequest_registersPublicClientForCodeAndRefreshGrants() {
        JsonObject request = McpOAuthClientRegistration.buildRequest(REDIRECT);
        assertEquals("AgentBridge", request.get("client_name").getAsString());
        assertEquals(REDIRECT, request.getAsJsonArray("redirect_uris").get(0).getAsString());
        assertEquals("[\"authorization_code\",\"refresh_token\"]", request.get("grant_types").toString());
        assertEquals("[\"code\"]", request.get("response_types").toString());
        assertEquals("none", request.get("token_endpoint_auth_method").getAsString());
    }

    @Test
    void parseResponse_publicClient_hasNoSecret() throws IOException {
        McpOAuthClient client = McpOAuthClientRegistration.parseResponse(
            "{\"client_id\":\"abc\",\"client_id_issued_at\":1}", "https://a/token", "https://m/mcp");
        assertEquals("abc", client.clientId());
        assertNull(client.clientSecret());
        assertEquals("https://a/token", client.tokenEndpoint());
        assertEquals("https://m/mcp", client.resource());
    }

    @Test
    void parseResponse_confidentialClient_keepsSecret() throws IOException {
        McpOAuthClient client = McpOAuthClientRegistration.parseResponse(
            "{\"client_id\":\"abc\",\"client_secret\":\"s3cret\"}", "https://a/token", null);
        assertEquals("s3cret", client.clientSecret());
    }

    @Test
    void parseResponse_missingClientId_throwsIOException() {
        assertThrows(IOException.class,
            () -> McpOAuthClientRegistration.parseResponse("{\"client_secret\":\"x\"}", "https://a/token", null));
    }

    @Test
    void obtain_noRegistrationEndpoint_usesFallbackClientId() throws IOException {
        McpOAuthDiscovery.Result discovery = new McpOAuthDiscovery.Result(
            new McpOAuthMetadata("i", "https://a/authorize", "https://a/token", null, null), null, null);
        McpOAuthClient client = McpOAuthClientRegistration.obtain(discovery, REDIRECT);
        assertEquals(McpOAuthClientRegistration.FALLBACK_CLIENT_ID, client.clientId());
        assertEquals("https://a/token", client.tokenEndpoint());
    }

    @Test
    void obtain_withRegistrationEndpoint_postsRequestAndUsesIssuedClient() throws IOException {
        AtomicReference<String> body = new AtomicReference<>();
        String endpoint = startRegistrationEndpoint(201, "{\"client_id\":\"issued-123\"}", body);
        McpOAuthDiscovery.Result discovery = new McpOAuthDiscovery.Result(
            new McpOAuthMetadata("i", "https://a/authorize", "https://a/token", endpoint, null), "https://m/mcp", null);

        McpOAuthClient client = McpOAuthClientRegistration.obtain(discovery, REDIRECT);

        assertEquals("issued-123", client.clientId());
        assertEquals("https://m/mcp", client.resource());
        JsonObject sent = JsonParser.parseString(body.get()).getAsJsonObject();
        assertEquals(REDIRECT, sent.getAsJsonArray("redirect_uris").get(0).getAsString());
    }

    @Test
    void obtain_registrationRejected_errorIncludesStatusAndBody() throws IOException {
        String endpoint = startRegistrationEndpoint(400, "{\"error\":\"invalid_redirect_uri\"}", new AtomicReference<>());
        McpOAuthDiscovery.Result discovery = new McpOAuthDiscovery.Result(
            new McpOAuthMetadata("i", "https://a/authorize", "https://a/token", endpoint, null), null, null);

        IOException e = assertThrows(IOException.class, () -> McpOAuthClientRegistration.obtain(discovery, REDIRECT));
        assertTrue(e.getMessage().contains("HTTP 400"), e.getMessage());
        assertTrue(e.getMessage().contains("invalid_redirect_uri"), e.getMessage());
    }

    private String startRegistrationEndpoint(int status, String response, AtomicReference<String> body) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/register", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/register";
    }
}
