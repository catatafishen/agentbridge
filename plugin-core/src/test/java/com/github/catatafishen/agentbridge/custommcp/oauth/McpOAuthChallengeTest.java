package com.github.catatafishen.agentbridge.custommcp.oauth;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class McpOAuthChallengeTest {

    @Test
    void missingHeader_isNone() {
        assertSame(McpOAuthChallenge.NONE, McpOAuthChallenge.parse(null));
    }

    @Test
    void nonBearerChallenge_isNone() {
        assertSame(McpOAuthChallenge.NONE, McpOAuthChallenge.parse("Basic realm=\"x\""));
    }

    @Test
    void bearerWithResourceMetadataAndScope_parsesBoth() {
        McpOAuthChallenge c = McpOAuthChallenge.parse(
            "Bearer resource_metadata=\"https://mcp.example.com/.well-known/oauth-protected-resource\", scope=\"files:read files:write\"");
        assertEquals("https://mcp.example.com/.well-known/oauth-protected-resource", c.resourceMetadataUrl());
        assertEquals("files:read files:write", c.scope());
    }

    @Test
    void bareBearer_hasNoParameters() {
        McpOAuthChallenge c = McpOAuthChallenge.parse("Bearer");
        assertNull(c.resourceMetadataUrl());
        assertNull(c.scope());
    }

    @Test
    void schemeAndParamNamesAreCaseInsensitive() {
        McpOAuthChallenge c = McpOAuthChallenge.parse("bearer Resource_Metadata=\"https://x/prm\"");
        assertEquals("https://x/prm", c.resourceMetadataUrl());
    }

    @Test
    void bearerAfterAnotherScheme_isFound() {
        McpOAuthChallenge c = McpOAuthChallenge.parse("Basic realm=\"r\", Bearer error=\"invalid_token\", resource_metadata=\"https://x/prm\"");
        assertEquals("https://x/prm", c.resourceMetadataUrl());
    }

    @Test
    void blankValues_becomeNull() {
        McpOAuthChallenge c = McpOAuthChallenge.parse("Bearer resource_metadata=\"\", scope=\"  \"");
        assertNull(c.resourceMetadataUrl());
        assertNull(c.scope());
    }

    @Test
    void authParams_tokenValuesQuotedValuesAndEscapes() {
        Map<String, String> params = McpOAuthChallenge.parseAuthParams(
            " realm=example, error=\"invalid_token\", error_description=\"say \\\"hi\\\", then go\"");
        assertEquals("example", params.get("realm"));
        assertEquals("invalid_token", params.get("error"));
        assertEquals("say \"hi\", then go", params.get("error_description"));
    }

    @Test
    void authParams_firstValueOfRepeatedNameWins() {
        assertEquals("a", McpOAuthChallenge.parseAuthParams("scope=a, scope=b").get("scope"));
    }

    @Test
    void authParams_garbageInput_terminatesWithoutPairs() {
        assertEquals(Map.of(), McpOAuthChallenge.parseAuthParams(" ;;; ==, \"unterminated"));
    }

    @Test
    void authParams_unterminatedQuote_takesRestOfInput() {
        assertEquals("abc", McpOAuthChallenge.parseAuthParams("scope=\"abc").get("scope"));
    }
}
