package com.github.catatafishen.agentbridge.custommcp.oauth;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class McpOAuthTokenStoreTest {

    @Test
    void normalizeUrl_stripsPathAndQuery() {
        assertEquals(
            "https://auth.example.com",
            McpOAuthTokenStore.normalizeUrl("https://auth.example.com/oauth/token?foo=bar")
        );
    }

    @Test
    void normalizeUrl_preservesExplicitPort() {
        assertEquals(
            "http://localhost:8080",
            McpOAuthTokenStore.normalizeUrl("http://localhost:8080/mcp")
        );
    }

    @Test
    void normalizeUrl_lowercasesHostAndScheme() {
        assertEquals(
            "https://my.server.com",
            McpOAuthTokenStore.normalizeUrl("HTTPS://My.Server.Com/path")
        );
    }

    @Test
    void normalizeUrl_sameOriginDifferentPaths_producesSameKey() {
        String a = McpOAuthTokenStore.normalizeUrl("https://example.com/mcp");
        String b = McpOAuthTokenStore.normalizeUrl("https://example.com/v1/mcp");
        assertEquals(a, b, "different paths on the same origin should produce the same key");
    }

    @Test
    void normalizeUrl_differentPorts_produceDifferentKeys() {
        String a = McpOAuthTokenStore.normalizeUrl("http://localhost:8080/mcp");
        String b = McpOAuthTokenStore.normalizeUrl("http://localhost:9090/mcp");
        assertNotEquals(a, b);
    }

    @Test
    void json_roundTripsTokensAndClient() {
        McpOAuthClient client = new McpOAuthClient("https://a/token", "dyn-id", "secret", "https://m/mcp");
        McpOAuthTokens tokens = new McpOAuthTokens("at", "rt", 12345L, client);

        McpOAuthTokens loaded = McpOAuthTokenStore.fromJson(McpOAuthTokenStore.toJson(tokens));

        assertEquals(tokens, loaded);
    }

    @Test
    void json_publicClientWithoutResource_roundTrips() {
        McpOAuthTokens tokens = new McpOAuthTokens("at", null, 0, new McpOAuthClient("https://a/token", "id", null, null));
        assertEquals(tokens, McpOAuthTokenStore.fromJson(McpOAuthTokenStore.toJson(tokens)));
    }

    @Test
    void fromJson_entryFromBeforeClientWasStored_loadsWithNullClient() {
        McpOAuthTokens loaded = McpOAuthTokenStore.fromJson(
            "{\"access_token\":\"at\",\"refresh_token\":\"rt\",\"expires_at_ms\":99}");
        assertNotNull(loaded);
        assertEquals("rt", loaded.refreshToken());
        assertEquals(99, loaded.expiresAtEpochMs());
        assertNull(loaded.client());
    }

    @Test
    void fromJson_blankAccessToken_isNoTokens() {
        assertNull(McpOAuthTokenStore.fromJson("{\"access_token\":\"\"}"));
    }
}
