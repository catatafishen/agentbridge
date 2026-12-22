package com.github.catatafishen.agentbridge.custommcp.oauth;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * The OAuth client identity a set of tokens was issued to, and where to refresh them.
 *
 * <p>Stored next to the tokens because a refresh must use the same {@code client_id} (and
 * secret, if the server issued one) at the same token endpoint. A dynamically registered client
 * is only known to the authorization server that registered it, so none of this can be
 * rediscovered later.
 *
 * @param tokenEndpoint the authorization server's token endpoint
 * @param clientId      the registered (or fixed) client id
 * @param clientSecret  the client secret from dynamic registration, or {@code null} for a public client
 * @param resource      the RFC 8707 resource indicator the tokens are bound to, or {@code null}
 */
public record McpOAuthClient(
    @NotNull String tokenEndpoint,
    @NotNull String clientId,
    @Nullable String clientSecret,
    @Nullable String resource
) {
}
