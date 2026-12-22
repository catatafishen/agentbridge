package com.github.catatafishen.agentbridge.custommcp.oauth;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class McpOAuthTokensTest {

    @Test
    void isExpired_zeroExpiry_returnsFalse() {
        // expiresAtEpochMs == 0 means unknown expiry — never considered expired.
        McpOAuthTokens tokens = new McpOAuthTokens("at", null, 0, null);
        assertFalse(tokens.isExpired());
    }

    @Test
    void isExpired_negativeExpiry_returnsFalse() {
        // Negative value treated same as zero (unknown expiry).
        McpOAuthTokens tokens = new McpOAuthTokens("at", null, -1, null);
        assertFalse(tokens.isExpired());
    }

    @Test
    void isExpired_farFuture_returnsFalse() {
        long future = System.currentTimeMillis() + 3_600_000; // 1 hour from now
        McpOAuthTokens tokens = new McpOAuthTokens("at", null, future, null);
        assertFalse(tokens.isExpired());
    }

    @Test
    void isExpired_farPast_returnsTrue() {
        long past = System.currentTimeMillis() - 3_600_000; // 1 hour ago
        McpOAuthTokens tokens = new McpOAuthTokens("at", null, past, null);
        assertTrue(tokens.isExpired());
    }

    @Test
    void isExpired_withinGracePeriod_returnsTrue() {
        // Token expires in 15 seconds → within 30s grace → considered expired.
        long nearFuture = System.currentTimeMillis() + 15_000;
        McpOAuthTokens tokens = new McpOAuthTokens("at", null, nearFuture, null);
        assertTrue(tokens.isExpired());
    }

    @Test
    void isExpired_outsideGracePeriod_returnsFalse() {
        // Token expires in 31 seconds → outside 30s grace → still valid.
        long justOutside = System.currentTimeMillis() + 31_000;
        McpOAuthTokens tokens = new McpOAuthTokens("at", null, justOutside, null);
        assertFalse(tokens.isExpired());
    }

    @Test
    void isExpired_atGraceBoundary_returnsTrue() {
        // Token expires in exactly 30 seconds → at grace boundary → expired.
        long atBoundary = System.currentTimeMillis() + 30_000;
        McpOAuthTokens tokens = new McpOAuthTokens("at", null, atBoundary, null);
        assertTrue(tokens.isExpired());
    }

    @Test
    void isExpired_withRefreshToken_stillChecksAccessTokenExpiry() {
        // Having a refresh token should not affect isExpired() logic.
        long past = System.currentTimeMillis() - 60_000;
        McpOAuthTokens tokens = new McpOAuthTokens("at", "rt", past, null);
        assertTrue(tokens.isExpired());

        long future = System.currentTimeMillis() + 60_000;
        tokens = new McpOAuthTokens("at", "rt", future, null);
        assertFalse(tokens.isExpired());
    }

    @Test
    void constructor_allFieldsPersisted() {
        long expiry = System.currentTimeMillis() + 3600_000;
        McpOAuthClient client = new McpOAuthClient("https://a/token", "id", null, null);
        McpOAuthTokens tokens = new McpOAuthTokens("access", "refresh", expiry, client);
        assertEquals("access", tokens.accessToken());
        assertEquals("refresh", tokens.refreshToken());
        assertEquals(expiry, tokens.expiresAtEpochMs());
        assertEquals(client, tokens.client());
    }

    @Test
    void constructor_nullRefreshToken_persisted() {
        McpOAuthTokens tokens = new McpOAuthTokens("access", null, 12345, null);
        assertEquals("access", tokens.accessToken());
        assertNull(tokens.refreshToken());
        assertEquals(12345, tokens.expiresAtEpochMs());
    }
}
