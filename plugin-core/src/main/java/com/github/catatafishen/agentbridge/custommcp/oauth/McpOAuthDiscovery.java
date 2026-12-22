package com.github.catatafishen.agentbridge.custommcp.oauth;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.openapi.diagnostic.Logger;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Finds the authorization server for an MCP server, following the
 * <a href="https://modelcontextprotocol.io/specification/2025-11-25/basic/authorization">MCP authorization spec</a>.
 *
 * <ol>
 *   <li>Protected resource metadata (<a href="https://datatracker.ietf.org/doc/html/rfc9728">RFC 9728</a>):
 *       the URL from the 401 challenge's {@code resource_metadata}, then the well-known URLs on the MCP
 *       server's origin. It names the authorization server, the resource indicator and the scopes.</li>
 *   <li>Authorization server metadata (<a href="https://datatracker.ietf.org/doc/html/rfc8414">RFC 8414</a>
 *       or OpenID Connect discovery) for that issuer.</li>
 * </ol>
 *
 * <p>A server without protected resource metadata follows the older 2025-03-26 revision, in which the
 * MCP server's origin is itself the authorization server. That path is kept so those servers still work.
 */
public final class McpOAuthDiscovery {

    private static final Logger LOG = Logger.getInstance(McpOAuthDiscovery.class);
    private static final String PROTECTED_RESOURCE = "/.well-known/oauth-protected-resource";
    private static final String AUTHORIZATION_SERVER = "/.well-known/oauth-authorization-server";
    private static final String OPENID_CONFIGURATION = "/.well-known/openid-configuration";
    private static final String KEY_AUTHORIZATION_SERVERS = "authorization_servers";
    private static final String KEY_SCOPES_SUPPORTED = "scopes_supported";

    private McpOAuthDiscovery() {
    }

    /**
     * What the OAuth flow needs to know about the server.
     *
     * @param metadata the authorization server's endpoints
     * @param resource the RFC 8707 resource indicator to send, or {@code null} for a legacy server
     * @param scope    space-separated scopes to request, or {@code null} to let the server choose
     */
    public record Result(@NotNull McpOAuthMetadata metadata, @Nullable String resource, @Nullable String scope) {
    }

    /**
     * The parts of an RFC 9728 document the flow uses.
     */
    record ProtectedResource(@Nullable String resource, @NotNull String authorizationServer, @Nullable String scope) {
    }

    /**
     * Discovers the authorization server for {@code serverUrl}.
     *
     * @param challenge the parsed 401 challenge, or {@link McpOAuthChallenge#NONE}
     * @throws IOException if no authorization server metadata can be found
     */
    @NotNull
    public static Result discover(@NotNull String serverUrl, @NotNull McpOAuthChallenge challenge) throws IOException {
        ProtectedResource prm = fetchProtectedResource(serverUrl, challenge);
        if (prm != null) {
            McpOAuthMetadata metadata = fetchAuthorizationServer(prm.authorizationServer());
            String resource = prm.resource() != null ? prm.resource() : canonicalResource(serverUrl);
            String scope = challenge.scope() != null ? challenge.scope() : prm.scope();
            return new Result(metadata, resource, scope);
        }
        LOG.info("No protected resource metadata for " + serverUrl
            + "; treating the server's origin as its authorization server (MCP 2025-03-26)");
        McpOAuthMetadata metadata = fetchAuthorizationServer(origin(serverUrl));
        String scope = challenge.scope() != null ? challenge.scope() : metadata.scope();
        return new Result(metadata, null, scope);
    }

    // ── Visible for testing ──────────────────────────────────────────────────

    /**
     * RFC 9728 §3.1: the well-known segment goes between the origin and the resource's path,
     * with the origin-only form as the fallback.
     */
    @NotNull
    static List<String> protectedResourceMetadataUrls(@NotNull String serverUrl) throws IOException {
        URI uri = parse(serverUrl);
        String origin = origin(uri);
        String path = trimTrailingSlash(uri.getRawPath());
        Set<String> urls = new LinkedHashSet<>();
        if (!path.isEmpty()) urls.add(origin + PROTECTED_RESOURCE + path);
        urls.add(origin + PROTECTED_RESOURCE);
        return new ArrayList<>(urls);
    }

    /**
     * The MCP spec's order for an issuer: RFC 8414 with path insertion, OpenID Connect with path
     * insertion, then OpenID Connect appended to the path. An issuer without a path has only the
     * two root forms.
     */
    @NotNull
    static List<String> authorizationServerMetadataUrls(@NotNull String issuer) throws IOException {
        URI uri = parse(issuer);
        String origin = origin(uri);
        String path = trimTrailingSlash(uri.getRawPath());
        if (path.isEmpty()) {
            return List.of(origin + AUTHORIZATION_SERVER, origin + OPENID_CONFIGURATION);
        }
        return List.of(
            origin + AUTHORIZATION_SERVER + path,
            origin + OPENID_CONFIGURATION + path,
            origin + path + OPENID_CONFIGURATION
        );
    }

    @NotNull
    static ProtectedResource parseProtectedResource(@NotNull String json) throws IOException {
        JsonObject obj;
        try {
            obj = JsonParser.parseString(json).getAsJsonObject();
        } catch (Exception e) {
            throw new IOException("Failed to parse protected resource metadata: " + e.getMessage(), e);
        }
        JsonArray servers = obj.has(KEY_AUTHORIZATION_SERVERS) && obj.get(KEY_AUTHORIZATION_SERVERS).isJsonArray()
            ? obj.getAsJsonArray(KEY_AUTHORIZATION_SERVERS) : new JsonArray();
        if (servers.isEmpty()) {
            throw new IOException("Protected resource metadata lists no " + KEY_AUTHORIZATION_SERVERS);
        }
        return new ProtectedResource(optionalString(obj, "resource"), servers.get(0).getAsString(), joinScopes(obj));
    }

    @NotNull
    static McpOAuthMetadata parseAuthorizationServer(@NotNull String json) throws IOException {
        try {
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            return new McpOAuthMetadata(
                required(obj, "issuer"),
                required(obj, "authorization_endpoint"),
                required(obj, "token_endpoint"),
                optionalString(obj, "registration_endpoint"),
                joinScopes(obj)
            );
        } catch (Exception e) {
            throw new IOException("Failed to parse OAuth authorization server metadata: " + e.getMessage(), e);
        }
    }

    /**
     * RFC 8707 §2: the resource indicator is the server URL without a fragment.
     */
    @NotNull
    static String canonicalResource(@NotNull String serverUrl) {
        int hash = serverUrl.indexOf('#');
        return hash >= 0 ? serverUrl.substring(0, hash) : serverUrl;
    }

    // ── Private helpers ──────────────────────────────────────────────────────

    @Nullable
    private static ProtectedResource fetchProtectedResource(
        @NotNull String serverUrl,
        @NotNull McpOAuthChallenge challenge
    ) throws IOException {
        Set<String> candidates = new LinkedHashSet<>();
        if (challenge.resourceMetadataUrl() != null) candidates.add(challenge.resourceMetadataUrl());
        candidates.addAll(protectedResourceMetadataUrls(serverUrl));

        for (String url : candidates) {
            McpOAuthHttp.Response response = tryGet(url);
            if (response != null && response.isSuccess()) {
                LOG.info("Found protected resource metadata at " + url);
                return parseProtectedResource(response.body());
            }
        }
        return null;
    }

    @NotNull
    private static McpOAuthMetadata fetchAuthorizationServer(@NotNull String issuer) throws IOException {
        List<String> attempts = new ArrayList<>();
        for (String url : authorizationServerMetadataUrls(issuer)) {
            McpOAuthHttp.Response response = tryGet(url);
            if (response != null && response.isSuccess()) {
                LOG.info("Found authorization server metadata at " + url);
                return parseAuthorizationServer(response.body());
            }
            attempts.add(url + " → " + (response == null ? "unreachable" : "HTTP " + response.status()));
        }
        throw new IOException("No OAuth authorization server metadata for " + issuer + " (tried "
            + String.join(", ", attempts) + ")");
    }

    /**
     * GETs a candidate URL, returning {@code null} when it cannot be reached so the caller tries the next.
     */
    @Nullable
    private static McpOAuthHttp.Response tryGet(@NotNull String url) {
        try {
            return McpOAuthHttp.get(url);
        } catch (IOException e) {
            LOG.info("OAuth discovery: " + url + " unreachable: " + e.getMessage());
            return null;
        }
    }

    @NotNull
    private static String origin(@NotNull String url) throws IOException {
        return origin(parse(url));
    }

    @NotNull
    private static String origin(@NotNull URI uri) {
        int port = uri.getPort();
        return uri.getScheme() + "://" + uri.getHost() + (port > 0 ? ":" + port : "");
    }

    @NotNull
    private static URI parse(@NotNull String url) throws IOException {
        try {
            URI uri = URI.create(url);
            if (uri.getScheme() == null || uri.getHost() == null) {
                throw new IOException("Cannot parse origin from URL: " + url);
            }
            return uri;
        } catch (IllegalArgumentException e) {
            throw new IOException("Malformed URL: " + url, e);
        }
    }

    @NotNull
    private static String trimTrailingSlash(@Nullable String path) {
        if (path == null) return "";
        String p = path;
        while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p;
    }

    @Nullable
    private static String joinScopes(@NotNull JsonObject obj) {
        if (!obj.has(KEY_SCOPES_SUPPORTED) || !obj.get(KEY_SCOPES_SUPPORTED).isJsonArray()) return null;
        List<String> scopes = obj.getAsJsonArray(KEY_SCOPES_SUPPORTED).asList().stream()
            .map(JsonElement::getAsString)
            .toList();
        return scopes.isEmpty() ? null : String.join(" ", scopes);
    }

    @Nullable
    private static String optionalString(@NotNull JsonObject obj, @NotNull String key) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsString() : null;
    }

    @NotNull
    private static String required(@NotNull JsonObject obj, @NotNull String key) throws IOException {
        String value = optionalString(obj, key);
        if (value == null) throw new IOException("missing required field '" + key + "'");
        return value;
    }
}
