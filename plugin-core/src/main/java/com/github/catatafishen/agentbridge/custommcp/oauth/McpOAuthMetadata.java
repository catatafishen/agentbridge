package com.github.catatafishen.agentbridge.custommcp.oauth;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Authorization server metadata found by {@link McpOAuthDiscovery}, as defined by
 * <a href="https://datatracker.ietf.org/doc/html/rfc8414">RFC 8414</a> (or OpenID Connect discovery) and the
 * <a href="https://modelcontextprotocol.io/specification/2025-11-25/basic/authorization">
 * MCP authorization spec</a>.
 */
public record McpOAuthMetadata(
    @NotNull String issuer,
    @NotNull String authorizationEndpoint,
    @NotNull String tokenEndpoint,
    @Nullable String registrationEndpoint,
    @Nullable String scope
) {
}
