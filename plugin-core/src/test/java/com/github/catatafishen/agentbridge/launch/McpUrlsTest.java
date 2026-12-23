package com.github.catatafishen.agentbridge.launch;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class McpUrlsTest {

    @Test
    void joinsHostPortAndPath() {
        assertEquals("http://127.0.0.1:8642/mcp", McpUrls.http("127.0.0.1", 8642, "/mcp"));
    }

    @Test
    void keepsAHostNameAsWritten() {
        assertEquals("http://host.docker.internal:8642/mcp/nested",
            McpUrls.http("host.docker.internal", 8642, "/mcp/nested"));
    }

    @Test
    void bracketsAnIpv6Literal() {
        assertEquals("http://[::1]:8642/mcp", McpUrls.http("::1", 8642, "/mcp"));
    }

    @Test
    void doesNotBracketAnIpv6LiteralTwice() {
        assertEquals("http://[fe80::1]:8642/mcp", McpUrls.http("[fe80::1]", 8642, "/mcp"));
    }
}
