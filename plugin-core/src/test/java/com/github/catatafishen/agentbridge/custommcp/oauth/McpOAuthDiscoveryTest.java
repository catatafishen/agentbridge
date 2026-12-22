package com.github.catatafishen.agentbridge.custommcp.oauth;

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
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class McpOAuthDiscoveryTest {

    private HttpServer server;
    private String base;
    /**
     * Path → JSON body; any other path answers 404.
     */
    private final Map<String, String> documents = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String body = documents.get(exchange.getRequestURI().getPath());
            byte[] bytes = (body == null ? "not found" : body).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(body == null ? 404 : 200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    // ── Well-known URL construction ──────────────────────────────────────────

    @Test
    void protectedResourceUrls_insertWellKnownBeforePath_thenRoot() throws IOException {
        assertEquals(
            List.of(
                "https://mcp.example.com/.well-known/oauth-protected-resource/api/v1/mcp",
                "https://mcp.example.com/.well-known/oauth-protected-resource"
            ),
            McpOAuthDiscovery.protectedResourceMetadataUrls("https://mcp.example.com/api/v1/mcp?x=1")
        );
    }

    @Test
    void protectedResourceUrls_rootServer_onlyRootForm() throws IOException {
        assertEquals(
            List.of("http://localhost:8080/.well-known/oauth-protected-resource"),
            McpOAuthDiscovery.protectedResourceMetadataUrls("http://localhost:8080/")
        );
    }

    @Test
    void authorizationServerUrls_issuerWithPath_followsMcpSpecOrder() throws IOException {
        assertEquals(
            List.of(
                "https://auth.example.com/.well-known/oauth-authorization-server/tenant1",
                "https://auth.example.com/.well-known/openid-configuration/tenant1",
                "https://auth.example.com/tenant1/.well-known/openid-configuration"
            ),
            McpOAuthDiscovery.authorizationServerMetadataUrls("https://auth.example.com/tenant1/")
        );
    }

    @Test
    void authorizationServerUrls_issuerWithoutPath_rootForms() throws IOException {
        assertEquals(
            List.of(
                "https://auth.example.com/.well-known/oauth-authorization-server",
                "https://auth.example.com/.well-known/openid-configuration"
            ),
            McpOAuthDiscovery.authorizationServerMetadataUrls("https://auth.example.com")
        );
    }

    @Test
    void wellKnownUrls_malformedUrl_throwsIOException() {
        assertThrows(IOException.class, () -> McpOAuthDiscovery.protectedResourceMetadataUrls("not a url!!!"));
        assertThrows(IOException.class, () -> McpOAuthDiscovery.authorizationServerMetadataUrls("/relative/only"));
    }

    @Test
    void canonicalResource_dropsFragmentOnly() {
        assertEquals("https://mcp.example.com/mcp?a=1", McpOAuthDiscovery.canonicalResource("https://mcp.example.com/mcp?a=1#frag"));
    }

    // ── Document parsing ─────────────────────────────────────────────────────

    @Test
    void parseAuthorizationServer_fullJson_parsesAllFields() throws IOException {
        McpOAuthMetadata meta = McpOAuthDiscovery.parseAuthorizationServer("""
            {
              "issuer": "https://auth.example.com",
              "authorization_endpoint": "https://auth.example.com/oauth/authorize",
              "token_endpoint": "https://auth.example.com/oauth/token",
              "registration_endpoint": "https://auth.example.com/oauth/register",
              "scopes_supported": ["read", "write"]
            }
            """);
        assertEquals("https://auth.example.com/oauth/authorize", meta.authorizationEndpoint());
        assertEquals("https://auth.example.com/oauth/token", meta.tokenEndpoint());
        assertEquals("https://auth.example.com/oauth/register", meta.registrationEndpoint());
        assertEquals("read write", meta.scope());
    }

    @Test
    void parseAuthorizationServer_minimalJson_optionalFieldsNull() throws IOException {
        McpOAuthMetadata meta = McpOAuthDiscovery.parseAuthorizationServer("""
            {"issuer": "i", "authorization_endpoint": "a", "token_endpoint": "t"}
            """);
        assertNull(meta.registrationEndpoint());
        assertNull(meta.scope());
    }

    @Test
    void parseAuthorizationServer_missingTokenEndpoint_throwsIOException() {
        assertThrows(IOException.class, () -> McpOAuthDiscovery.parseAuthorizationServer("""
            {"issuer": "i", "authorization_endpoint": "a"}
            """));
    }

    @Test
    void parseAuthorizationServer_invalidJson_throwsIOException() {
        assertThrows(IOException.class, () -> McpOAuthDiscovery.parseAuthorizationServer("not json"));
    }

    @Test
    void parseProtectedResource_usesFirstAuthorizationServer() throws IOException {
        McpOAuthDiscovery.ProtectedResource prm = McpOAuthDiscovery.parseProtectedResource("""
            {"resource": "https://mcp.example.com/mcp",
             "authorization_servers": ["https://a.example.com", "https://b.example.com"],
             "scopes_supported": ["mcp:read"]}
            """);
        assertEquals("https://mcp.example.com/mcp", prm.resource());
        assertEquals("https://a.example.com", prm.authorizationServer());
        assertEquals("mcp:read", prm.scope());
    }

    @Test
    void parseProtectedResource_noAuthorizationServers_throwsIOException() {
        IOException e = assertThrows(IOException.class, () -> McpOAuthDiscovery.parseProtectedResource("""
            {"resource": "https://mcp.example.com/mcp", "authorization_servers": []}
            """));
        assertTrue(e.getMessage().contains("authorization_servers"), e.getMessage());
    }

    // ── discover() against a stub server ─────────────────────────────────────

    @Test
    void discover_protectedResourceAtPathInsertedUrl_usesItsServerResourceAndScopes() throws IOException {
        documents.put("/.well-known/oauth-protected-resource/mcp", """
            {"resource": "%s/mcp", "authorization_servers": ["%s/tenant"], "scopes_supported": ["mcp"]}
            """.formatted(base, base));
        documents.put("/.well-known/oauth-authorization-server/tenant", authServer(base + "/tenant", true));

        McpOAuthDiscovery.Result result = McpOAuthDiscovery.discover(base + "/mcp", McpOAuthChallenge.NONE);

        assertEquals(base + "/tenant/authorize", result.metadata().authorizationEndpoint());
        assertEquals(base + "/tenant/register", result.metadata().registrationEndpoint());
        assertEquals(base + "/mcp", result.resource());
        assertEquals("mcp", result.scope());
    }

    @Test
    void discover_challengeResourceMetadataUrl_takesPrecedenceOverWellKnown() throws IOException {
        documents.put("/custom-prm", """
            {"authorization_servers": ["%s/from-challenge"]}
            """.formatted(base));
        documents.put("/.well-known/oauth-protected-resource/mcp", """
            {"authorization_servers": ["%s/from-well-known"]}
            """.formatted(base));
        documents.put("/.well-known/oauth-authorization-server/from-challenge", authServer(base + "/from-challenge", false));

        McpOAuthChallenge challenge = new McpOAuthChallenge(base + "/custom-prm", "scope:from-challenge");
        McpOAuthDiscovery.Result result = McpOAuthDiscovery.discover(base + "/mcp", challenge);

        assertEquals(base + "/from-challenge/token", result.metadata().tokenEndpoint());
        assertEquals(base + "/mcp", result.resource(), "without a resource field, the server URL is the resource");
        assertEquals("scope:from-challenge", result.scope(), "the challenge's scope wins over scopes_supported");
    }

    @Test
    void discover_issuerOnlyServesOpenIdConfiguration_fallsBackToIt() throws IOException {
        documents.put("/.well-known/oauth-protected-resource", """
            {"authorization_servers": ["%s/realm"]}
            """.formatted(base));
        documents.put("/realm/.well-known/openid-configuration", authServer(base + "/realm", false));

        McpOAuthDiscovery.Result result = McpOAuthDiscovery.discover(base + "/mcp", McpOAuthChallenge.NONE);

        assertEquals(base + "/realm/authorize", result.metadata().authorizationEndpoint());
    }

    @Test
    void discover_noProtectedResourceMetadata_treatsOriginAsAuthorizationServer() throws IOException {
        documents.put("/.well-known/oauth-authorization-server", """
            {"issuer": "%s", "authorization_endpoint": "%s/authorize", "token_endpoint": "%s/token",
             "scopes_supported": ["legacy"]}
            """.formatted(base, base, base));

        McpOAuthDiscovery.Result result = McpOAuthDiscovery.discover(base + "/mcp", McpOAuthChallenge.NONE);

        assertEquals(base + "/token", result.metadata().tokenEndpoint());
        assertNull(result.resource(), "legacy servers get no resource indicator, as before");
        assertEquals("legacy", result.scope());
    }

    @Test
    void discover_nothingFound_errorListsTriedUrls() {
        IOException e = assertThrows(IOException.class,
            () -> McpOAuthDiscovery.discover(base + "/mcp", McpOAuthChallenge.NONE));
        assertTrue(e.getMessage().contains("/.well-known/oauth-authorization-server → HTTP 404"), e.getMessage());
        assertTrue(e.getMessage().contains("/.well-known/openid-configuration → HTTP 404"), e.getMessage());
    }

    private static String authServer(String issuer, boolean withRegistration) {
        String registration = withRegistration ? ", \"registration_endpoint\": \"" + issuer + "/register\"" : "";
        return """
            {"issuer": "%s", "authorization_endpoint": "%s/authorize", "token_endpoint": "%s/token"%s}
            """.formatted(issuer, issuer, issuer, registration);
    }
}
