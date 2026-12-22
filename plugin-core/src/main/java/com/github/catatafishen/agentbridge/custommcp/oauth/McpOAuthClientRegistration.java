package com.github.catatafishen.agentbridge.custommcp.oauth;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.openapi.diagnostic.Logger;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;

/**
 * Obtains a {@code client_id} for the OAuth flow.
 *
 * <p>Authorization servers for remote MCP servers generally accept only clients they know.
 * When the server advertises a {@code registration_endpoint}, AgentBridge registers itself there
 * (<a href="https://datatracker.ietf.org/doc/html/rfc7591">RFC 7591</a>) as a public client.
 * The registration is made once per sign-in: the redirect URI points at a callback server on a
 * random local port, so a registration from an earlier sign-in would not match it. Refreshes reuse
 * the client stored with the tokens, which needs no redirect URI.
 *
 * <p>A server without a registration endpoint gets the fixed id {@value #FALLBACK_CLIENT_ID}. That
 * only works with servers that accept any client id, which is what the plugin did before it
 * supported registration.
 */
public final class McpOAuthClientRegistration {

    private static final Logger LOG = Logger.getInstance(McpOAuthClientRegistration.class);

    /**
     * Client id used when the authorization server offers no registration endpoint.
     */
    static final String FALLBACK_CLIENT_ID = "agentbridge";
    private static final String CLIENT_NAME = "AgentBridge";
    private static final String KEY_CLIENT_ID = "client_id";
    private static final String KEY_CLIENT_SECRET = "client_secret";

    private McpOAuthClientRegistration() {
    }

    /**
     * Registers a client for this sign-in, or returns the fixed client when registration is not offered.
     *
     * @param discovery   the discovered authorization server and resource
     * @param redirectUri the callback URI this sign-in will use
     * @throws IOException if the registration endpoint rejects the request
     */
    @NotNull
    static McpOAuthClient obtain(@NotNull McpOAuthDiscovery.Result discovery, @NotNull String redirectUri)
        throws IOException {
        McpOAuthMetadata metadata = discovery.metadata();
        String endpoint = metadata.registrationEndpoint();
        if (endpoint == null) {
            LOG.info("Authorization server " + metadata.issuer() + " offers no dynamic client registration; using client_id '"
                + FALLBACK_CLIENT_ID + "'");
            return new McpOAuthClient(metadata.tokenEndpoint(), FALLBACK_CLIENT_ID, null, discovery.resource());
        }

        McpOAuthHttp.Response response = McpOAuthHttp.postJson(endpoint, buildRequest(redirectUri).toString());
        if (!response.isSuccess()) {
            throw new IOException("Client registration at " + endpoint + " returned HTTP " + response.status()
                + ": " + response.snippet());
        }
        McpOAuthClient client = parseResponse(response.body(), metadata.tokenEndpoint(), discovery.resource());
        LOG.info("Registered OAuth client " + client.clientId() + " at " + endpoint);
        return client;
    }

    // ── Visible for testing ──────────────────────────────────────────────────

    /**
     * A public client using the authorization code grant with PKCE, plus refresh tokens.
     */
    @NotNull
    static JsonObject buildRequest(@NotNull String redirectUri) {
        JsonObject request = new JsonObject();
        request.addProperty("client_name", CLIENT_NAME);
        JsonArray redirectUris = new JsonArray();
        redirectUris.add(redirectUri);
        request.add("redirect_uris", redirectUris);
        JsonArray grantTypes = new JsonArray();
        grantTypes.add("authorization_code");
        grantTypes.add("refresh_token");
        request.add("grant_types", grantTypes);
        JsonArray responseTypes = new JsonArray();
        responseTypes.add("code");
        request.add("response_types", responseTypes);
        request.addProperty("token_endpoint_auth_method", "none");
        return request;
    }

    @NotNull
    static McpOAuthClient parseResponse(
        @NotNull String json,
        @NotNull String tokenEndpoint,
        @Nullable String resource
    ) throws IOException {
        JsonObject obj;
        try {
            obj = JsonParser.parseString(json).getAsJsonObject();
        } catch (Exception e) {
            throw new IOException("Failed to parse client registration response: " + e.getMessage(), e);
        }
        if (!obj.has(KEY_CLIENT_ID) || obj.get(KEY_CLIENT_ID).isJsonNull() || obj.get(KEY_CLIENT_ID).getAsString().isBlank()) {
            throw new IOException("Client registration response has no client_id");
        }
        String secret = obj.has(KEY_CLIENT_SECRET) && !obj.get(KEY_CLIENT_SECRET).isJsonNull()
            ? obj.get(KEY_CLIENT_SECRET).getAsString() : null;
        return new McpOAuthClient(tokenEndpoint, obj.get(KEY_CLIENT_ID).getAsString(), secret, resource);
    }
}
