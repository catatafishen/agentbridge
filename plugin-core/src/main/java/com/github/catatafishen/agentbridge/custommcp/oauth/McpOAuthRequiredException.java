package com.github.catatafishen.agentbridge.custommcp.oauth;

import org.jetbrains.annotations.NotNull;

import java.io.IOException;

/**
 * Thrown by {@link com.github.catatafishen.agentbridge.custommcp.CustomMcpClient} when an MCP server
 * returns HTTP 401, indicating that OAuth authentication is required before the connection
 * can proceed.
 */
public final class McpOAuthRequiredException extends IOException {

    private final @NotNull McpOAuthChallenge challenge;

    public McpOAuthRequiredException(@NotNull String serverUrl, @NotNull McpOAuthChallenge challenge) {
        super("HTTP 401 — OAuth authentication required for " + serverUrl);
        this.challenge = challenge;
    }

    /**
     * The server's {@code WWW-Authenticate} challenge, used to discover its authorization server.
     */
    @NotNull
    public McpOAuthChallenge getChallenge() {
        return challenge;
    }
}
