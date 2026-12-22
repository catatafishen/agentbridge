package com.github.catatafishen.agentbridge.custommcp.oauth;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.credentialStore.CredentialAttributes;
import com.intellij.credentialStore.CredentialAttributesKt;
import com.intellij.credentialStore.Credentials;
import com.intellij.ide.passwordSafe.PasswordSafe;
import com.intellij.openapi.diagnostic.Logger;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.net.URI;

/**
 * Persists OAuth tokens for custom MCP servers using IntelliJ's
 * {@link PasswordSafe} (system keychain on macOS/Windows, kwallet/SecretService on Linux).
 *
 * <p>One entry per normalized server origin (scheme+host+port). The stored value is a JSON string
 * holding the tokens and the client they were issued to ({@link #toJson}).
 */
public final class McpOAuthTokenStore {

    private static final Logger LOG = Logger.getInstance(McpOAuthTokenStore.class);
    private static final String SERVICE_NAME = "AgentBridge MCP OAuth";
    private static final Gson GSON = new Gson();
    private static final String KEY_ACCESS_TOKEN = "access_token";
    private static final String KEY_REFRESH_TOKEN = "refresh_token";
    private static final String KEY_EXPIRES_AT_MS = "expires_at_ms";
    private static final String KEY_TOKEN_ENDPOINT = "token_endpoint";
    private static final String KEY_CLIENT_ID = "client_id";
    private static final String KEY_CLIENT_SECRET = "client_secret";
    private static final String KEY_RESOURCE = "resource";

    private McpOAuthTokenStore() {
    }

    /**
     * Stores tokens for the given server URL, overwriting any previous entry.
     */
    public static void store(@NotNull String serverUrl, @NotNull McpOAuthTokens tokens) {
        Credentials creds = new Credentials(normalizeUrl(serverUrl), toJson(tokens));
        PasswordSafe.getInstance().set(attrs(serverUrl), creds);
        LOG.info("Stored OAuth tokens for " + serverUrl);
    }

    /**
     * Loads stored tokens for the given server URL, or {@code null} if none are stored.
     */
    @Nullable
    public static McpOAuthTokens load(@NotNull String serverUrl) {
        Credentials creds = PasswordSafe.getInstance().get(attrs(serverUrl));
        if (creds == null) return null;
        String password = creds.getPasswordAsString();
        if (password == null || password.isBlank()) return null;
        try {
            return fromJson(password);
        } catch (Exception e) {
            LOG.warn("Failed to parse stored OAuth tokens for " + serverUrl + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * Removes stored tokens for the given server URL.
     */
    public static void clear(@NotNull String serverUrl) {
        PasswordSafe.getInstance().set(attrs(serverUrl), null);
        LOG.info("Cleared OAuth tokens for " + serverUrl);
    }

    // ── Visible for testing ──────────────────────────────────────────────────

    @NotNull
    static String toJson(@NotNull McpOAuthTokens tokens) {
        JsonObject json = new JsonObject();
        json.addProperty(KEY_ACCESS_TOKEN, tokens.accessToken());
        if (tokens.refreshToken() != null) json.addProperty(KEY_REFRESH_TOKEN, tokens.refreshToken());
        json.addProperty(KEY_EXPIRES_AT_MS, tokens.expiresAtEpochMs());
        McpOAuthClient client = tokens.client();
        if (client != null) {
            json.addProperty(KEY_TOKEN_ENDPOINT, client.tokenEndpoint());
            json.addProperty(KEY_CLIENT_ID, client.clientId());
            if (client.clientSecret() != null) json.addProperty(KEY_CLIENT_SECRET, client.clientSecret());
            if (client.resource() != null) json.addProperty(KEY_RESOURCE, client.resource());
        }
        return GSON.toJson(json);
    }

    /**
     * Parses a stored entry. Entries written before the client was recorded have no
     * {@code token_endpoint}/{@code client_id} and load with a {@code null} client.
     */
    @Nullable
    static McpOAuthTokens fromJson(@NotNull String stored) {
        JsonObject json = JsonParser.parseString(stored).getAsJsonObject();
        String accessToken = string(json, KEY_ACCESS_TOKEN);
        if (accessToken == null || accessToken.isBlank()) return null;
        long expiresAtMs = json.has(KEY_EXPIRES_AT_MS) ? json.get(KEY_EXPIRES_AT_MS).getAsLong() : 0;
        String tokenEndpoint = string(json, KEY_TOKEN_ENDPOINT);
        String clientId = string(json, KEY_CLIENT_ID);
        McpOAuthClient client = tokenEndpoint != null && clientId != null
            ? new McpOAuthClient(tokenEndpoint, clientId, string(json, KEY_CLIENT_SECRET), string(json, KEY_RESOURCE))
            : null;
        return new McpOAuthTokens(accessToken, string(json, KEY_REFRESH_TOKEN), expiresAtMs, client);
    }

    @Nullable
    private static String string(@NotNull JsonObject json, @NotNull String key) {
        return json.has(key) && !json.get(key).isJsonNull() ? json.get(key).getAsString() : null;
    }

    @NotNull
    private static CredentialAttributes attrs(@NotNull String serverUrl) {
        return new CredentialAttributes(
            CredentialAttributesKt.generateServiceName(SERVICE_NAME, normalizeUrl(serverUrl))
        );
    }

    /**
     * Normalizes a server URL to a stable key by extracting scheme+host+port only.
     * Stripping path and query allows token reuse across path-level endpoint variations
     * (e.g. the same origin serving tools at different paths).
     */
    @NotNull
    static String normalizeUrl(@NotNull String serverUrl) {
        try {
            URI uri = URI.create(serverUrl);
            int port = uri.getPort();
            String host = uri.getHost() != null ? uri.getHost().toLowerCase() : serverUrl;
            String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase() : "https";
            return port > 0 ? scheme + "://" + host + ":" + port : scheme + "://" + host;
        } catch (Exception e) {
            return serverUrl.toLowerCase();
        }
    }
}
