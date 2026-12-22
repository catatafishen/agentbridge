package com.github.catatafishen.agentbridge.custommcp.oauth;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.ide.BrowserUtil;
import com.intellij.openapi.diagnostic.Logger;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Orchestrates the OAuth 2.1 authorization code flow with PKCE for an MCP server.
 *
 * <ol>
 *   <li>Discovers the authorization server ({@link McpOAuthDiscovery})</li>
 *   <li>Registers a client for this sign-in when the server supports it ({@link McpOAuthClientRegistration})</li>
 *   <li>Opens the user's browser to the authorization endpoint</li>
 *   <li>Waits for the callback on a local server and exchanges the code for tokens</li>
 * </ol>
 * Refreshing reuses the client and token endpoint stored with the tokens.
 *
 * <p>Callers must invoke this from a background thread — the {@link #authenticate} method
 * blocks for up to {@value #AUTH_TIMEOUT_MINUTES} minutes while the user completes sign-in.
 */
public final class McpOAuthFlow {

    private static final Logger LOG = Logger.getInstance(McpOAuthFlow.class);

    /** Maximum time to wait for the user to complete authorization in the browser. */
    static final int AUTH_TIMEOUT_MINUTES = 5;

    private static final String KEY_ACCESS_TOKEN = "access_token";
    private static final String KEY_REFRESH_TOKEN = "refresh_token";
    private static final String KEY_EXPIRES_IN = "expires_in";

    private McpOAuthFlow() {
    }

    /**
     * Runs the full sign-in flow for the given MCP server.
     *
     * @param serverUrl the MCP server URL that returned HTTP 401
     * @param challenge the server's 401 challenge, or {@link McpOAuthChallenge#NONE}
     * @return the obtained tokens, carrying the client they were issued to
     * @throws IOException          if discovery, registration, authorization or token exchange fails
     * @throws InterruptedException if the waiting thread is interrupted
     */
    @NotNull
    public static McpOAuthTokens authenticate(@NotNull String serverUrl, @NotNull McpOAuthChallenge challenge)
        throws IOException, InterruptedException {

        McpOAuthDiscovery.Result discovery = McpOAuthDiscovery.discover(serverUrl, challenge);
        McpOAuthPkce.Params pkce = McpOAuthPkce.generate();
        String state = McpOAuthPkce.generateState();

        try (McpOAuthCallbackServer callbackServer = new McpOAuthCallbackServer()) {
            callbackServer.start();
            String redirectUri = callbackServer.getCallbackUri();
            McpOAuthClient client = McpOAuthClientRegistration.obtain(discovery, redirectUri);

            String authUrl = buildAuthUrl(
                discovery.metadata().authorizationEndpoint(), client, redirectUri, pkce.challenge(), state, discovery.scope()
            );
            LOG.info("Opening browser for OAuth authorization: " + authUrl);
            BrowserUtil.browse(authUrl);

            McpOAuthCallbackServer.Result result = callbackServer.waitForCallback(AUTH_TIMEOUT_MINUTES, TimeUnit.MINUTES);
            if (result == null) {
                throw new IOException("OAuth sign-in was not completed in the browser within "
                    + AUTH_TIMEOUT_MINUTES + " minutes, or the authorization server returned an error (see idea.log)");
            }
            if (!state.equals(result.state())) {
                throw new IOException("OAuth state mismatch — possible CSRF; expected=" + state + " got=" + result.state());
            }
            return exchangeCode(client, result.code(), pkce.verifier(), redirectUri);
        }
    }

    /**
     * Exchanges the stored refresh token for a new access token, at the token endpoint and with the
     * client the tokens were issued to. Tokens stored before the client was recorded are refreshed
     * against the server's rediscovered token endpoint with the fallback client id, as before.
     *
     * @return refreshed tokens, or {@code null} if there is no refresh token or the server refused it
     */
    @Nullable
    public static McpOAuthTokens refresh(@NotNull String serverUrl, @NotNull McpOAuthTokens stored) {
        String refreshToken = stored.refreshToken();
        if (refreshToken == null) return null;
        try {
            McpOAuthClient client = stored.client() != null ? stored.client() : legacyClient(serverUrl);
            String body = "grant_type=refresh_token"
                + "&refresh_token=" + encode(refreshToken)
                + clientParams(client);
            return doTokenRequest(client, body, refreshToken);
        } catch (Exception e) {
            LOG.info("Token refresh failed for " + serverUrl + ": " + e.getMessage());
            return null;
        }
    }

    // ── Visible for testing ──────────────────────────────────────────────────

    @NotNull
    static String buildAuthUrl(
        @NotNull String authEndpoint,
        @NotNull McpOAuthClient client,
        @NotNull String redirectUri,
        @NotNull String codeChallenge,
        @NotNull String state,
        @Nullable String scope
    ) {
        StringBuilder url = new StringBuilder(authEndpoint)
            .append(authEndpoint.contains("?") ? '&' : '?')
            .append("response_type=code")
            .append("&client_id=").append(encode(client.clientId()))
            .append("&redirect_uri=").append(encode(redirectUri))
            .append("&code_challenge=").append(encode(codeChallenge))
            .append("&code_challenge_method=S256")
            .append("&state=").append(encode(state));
        if (scope != null && !scope.isBlank()) {
            url.append("&scope=").append(encode(scope));
        }
        if (client.resource() != null) {
            url.append("&resource=").append(encode(client.resource()));
        }
        return url.toString();
    }

    /**
     * Parses a token endpoint response. A refresh response may omit {@code refresh_token}
     * (RFC 6749 §6); {@code previousRefreshToken} is kept in that case.
     */
    @NotNull
    static McpOAuthTokens parseTokenResponse(
        @NotNull String json,
        @Nullable McpOAuthClient client,
        @Nullable String previousRefreshToken
    ) throws IOException {
        try {
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            if (!has(obj, KEY_ACCESS_TOKEN)) {
                throw new IOException("missing " + KEY_ACCESS_TOKEN);
            }
            String accessToken = obj.get(KEY_ACCESS_TOKEN).getAsString();
            String refreshToken = has(obj, KEY_REFRESH_TOKEN) ? obj.get(KEY_REFRESH_TOKEN).getAsString() : previousRefreshToken;
            long expiresAtMs = 0;
            if (has(obj, KEY_EXPIRES_IN)) {
                expiresAtMs = System.currentTimeMillis() + obj.get(KEY_EXPIRES_IN).getAsLong() * 1000;
            }
            return new McpOAuthTokens(accessToken, refreshToken, expiresAtMs, client);
        } catch (Exception e) {
            throw new IOException("Failed to parse token response: " + e.getMessage(), e);
        }
    }

    // ── Private helpers ──────────────────────────────────────────────────────

    @NotNull
    private static McpOAuthTokens exchangeCode(
        @NotNull McpOAuthClient client,
        @NotNull String code,
        @NotNull String codeVerifier,
        @NotNull String redirectUri
    ) throws IOException {
        String body = "grant_type=authorization_code"
            + "&code=" + encode(code)
            + "&redirect_uri=" + encode(redirectUri)
            + "&code_verifier=" + encode(codeVerifier)
            + clientParams(client);
        return doTokenRequest(client, body, null);
    }

    /** {@code client_id}, the secret if one was issued ({@code client_secret_post}), and the resource indicator. */
    @NotNull
    private static String clientParams(@NotNull McpOAuthClient client) {
        StringBuilder params = new StringBuilder("&client_id=").append(encode(client.clientId()));
        if (client.clientSecret() != null) {
            params.append("&client_secret=").append(encode(client.clientSecret()));
        }
        if (client.resource() != null) {
            params.append("&resource=").append(encode(client.resource()));
        }
        return params.toString();
    }

    @NotNull
    private static McpOAuthTokens doTokenRequest(
        @NotNull McpOAuthClient client,
        @NotNull String formBody,
        @Nullable String previousRefreshToken
    ) throws IOException {
        McpOAuthHttp.Response response = McpOAuthHttp.postForm(client.tokenEndpoint(), formBody);
        if (!response.isSuccess()) {
            throw new IOException("Token endpoint returned HTTP " + response.status() + ": " + response.snippet());
        }
        return parseTokenResponse(response.body(), client, previousRefreshToken);
    }

    /** The client for tokens stored before the client was recorded: legacy discovery, fixed client id. */
    @NotNull
    private static McpOAuthClient legacyClient(@NotNull String serverUrl) throws IOException {
        McpOAuthDiscovery.Result discovery = McpOAuthDiscovery.discover(serverUrl, McpOAuthChallenge.NONE);
        return new McpOAuthClient(
            discovery.metadata().tokenEndpoint(), McpOAuthClientRegistration.FALLBACK_CLIENT_ID, null, discovery.resource()
        );
    }

    private static boolean has(@NotNull JsonObject obj, @NotNull String key) {
        return obj.has(key) && !obj.get(key).isJsonNull();
    }

    @NotNull
    private static String encode(@NotNull String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
