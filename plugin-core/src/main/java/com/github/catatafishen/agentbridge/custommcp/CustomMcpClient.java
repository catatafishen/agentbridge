package com.github.catatafishen.agentbridge.custommcp;

import com.github.catatafishen.agentbridge.custommcp.oauth.McpOAuthChallenge;
import com.github.catatafishen.agentbridge.custommcp.oauth.McpOAuthRequiredException;
import com.github.catatafishen.agentbridge.psi.ToolResult;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.openapi.diagnostic.Logger;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.VisibleForTesting;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * HTTP JSON-RPC 2.0 MCP client for communicating with an external MCP server
 * using the streamable HTTP transport (single POST endpoint).
 * <p>
 * All HTTP connections are short-lived (created and closed per request).
 * Session state is maintained via the {@code Mcp-Session-Id} header as defined by the
 * MCP Streamable HTTP transport specification. Servers that do not return a session ID
 * during initialization are treated as stateless — no session header is ever sent.
 * <p>
 * Thread-safe: concurrent {@link #callTool} invocations are supported. Session recovery
 * (on HTTP 404) uses a {@link ReentrantLock} to ensure only one thread re-initializes.
 */
public final class CustomMcpClient implements AutoCloseable, McpToolCaller {

    private static final Logger LOG = Logger.getInstance(CustomMcpClient.class);
    private static final Gson GSON = new Gson();
    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final int READ_TIMEOUT_MS = 60_000;
    private static final int CLOSE_TIMEOUT_MS = 2_000;
    private static final String PROTOCOL_VERSION = "2025-03-26";
    private static final String DATA_PREFIX = "data:";
    private static final String KEY_PROTOCOL_VERSION = "protocolVersion";
    private static final String KEY_TOOLS = "tools";
    private static final String KEY_VERSION = "version";
    private static final String KEY_ERROR = "error";
    private static final String KEY_RESULT = "result";
    private static final String KEY_SERVER_INFO = "serverInfo";
    static final String SESSION_HEADER = "Mcp-Session-Id";

    private final String url;
    private final Map<String, String> headers;
    private final AtomicInteger requestId = new AtomicInteger(1);

    /**
     * Bearer token attached as {@code Authorization: Bearer …} on every request.
     * Replaced under {@link #tokenLock} when the server rejects it and {@link #tokenRefresher} supplies a new one.
     */
    private volatile String bearerToken;

    @Nullable
    private final TokenRefresher tokenRefresher;
    private final ReentrantLock tokenLock = new ReentrantLock();

    /**
     * Session ID received from the server during initialization.
     * Volatile because it is read by concurrent {@link #callTool} threads
     * and written under {@link #reinitLock} during session recovery.
     */
    private volatile String sessionId;

    private final ReentrantLock reinitLock = new ReentrantLock();

    /**
     * Set when a tool call fails because the server rejected the sign-in and the token could not be
     * refreshed. The registrar then replaces this client instead of reusing it, which runs the browser sign-in.
     */
    private volatile boolean signInRejected;

    public CustomMcpClient(@NotNull String url) {
        this(url, null, Map.of());
    }

    /**
     * Creates a client that attaches the given bearer token to every HTTP request.
     *
     * @param url         the MCP server endpoint
     * @param bearerToken initial OAuth bearer token, or {@code null} for unauthenticated servers
     * @param headers     initial headers
     */
    public CustomMcpClient(@NotNull String url, @Nullable String bearerToken, @NotNull Map<String, String> headers) {
        this(url, bearerToken, headers, null);
    }

    /**
     * Creates a client that, when the server answers 401, asks {@code tokenRefresher} for a new token
     * and retries the request once before giving up with {@link McpOAuthRequiredException}.
     */
    public CustomMcpClient(
        @NotNull String url,
        @Nullable String bearerToken,
        @NotNull Map<String, String> headers,
        @Nullable TokenRefresher tokenRefresher
    ) {
        this.url = url;
        this.bearerToken = bearerToken;
        this.headers = headers;
        this.tokenRefresher = tokenRefresher;
    }

    /**
     * Obtains a new bearer token without user interaction, typically with an OAuth refresh token.
     * Called on the request thread; must not open a browser.
     */
    @FunctionalInterface
    public interface TokenRefresher {
        /** @return the new access token, or {@code null} if the user has to sign in again */
        @Nullable
        String refresh();
    }

    /**
     * Metadata for a tool discovered from the remote MCP server.
     */
    public record ToolInfo(
        @NotNull String name,
        @NotNull String description,
        @Nullable JsonObject inputSchema
    ) {
    }

    /**
     * Parsed result of an MCP {@code initialize} response, containing the server's
     * reported protocol version and identity.
     */
    public record InitializeInfo(
        @NotNull String protocolVersion,
        @NotNull String serverName,
        @NotNull String serverVersion
    ) {
    }

    /**
     * Returns the current session ID, or {@code null} if no session is active.
     * Visible for testing only.
     */
    @VisibleForTesting
    @Nullable
    String getSessionId() {
        return sessionId;
    }

    /**
     * Sends the MCP {@code initialize} handshake.
     * Must be called once before {@link #listTools()}.
     * <p>
     * Per spec, the initialize request is sent <b>without</b> a session ID header.
     * If the server returns an {@code Mcp-Session-Id} response header, it is captured
     * and included in all subsequent requests.
     *
     * @throws IOException if the server is unreachable or returns an error response
     */
    public void initialize() throws IOException {
        JsonObject params = new JsonObject();
        params.addProperty(KEY_PROTOCOL_VERSION, PROTOCOL_VERSION);
        JsonObject capabilities = new JsonObject();
        capabilities.add(KEY_TOOLS, new JsonObject());
        params.add("capabilities", capabilities);
        JsonObject clientInfo = new JsonObject();
        clientInfo.addProperty("name", "agentbridge");
        clientInfo.addProperty(KEY_VERSION, "1.0");
        params.add("clientInfo", clientInfo);

        // Per spec: InitializeRequest MUST NOT include a session ID
        JsonObject response = sendRequestInternal("initialize", params, false, false);
        parseInitializeResult(response);
    }

    /**
     * Retrieves the list of tools from the remote server.
     *
     * @return list of discovered tools; empty if the server reports none
     * @throws IOException on communication or protocol error
     */
    @NotNull
    public List<ToolInfo> listTools() throws IOException {
        JsonObject response = sendRequest("tools/list", new JsonObject());
        return parseToolList(response);
    }

    /**
     * Calls a tool on the remote server with the given arguments.
     *
     * @param toolName  the original (un-namespaced) tool name on the remote server
     * @param arguments the JSON arguments to pass
     * @return the tool result (text, error flag and images), or an error result on failure
     */
    @Override
    @NotNull
    public ToolResult callTool(@NotNull String toolName, @NotNull JsonObject arguments) {
        try {
            JsonObject params = new JsonObject();
            params.addProperty("name", toolName);
            params.add("arguments", arguments);

            return CustomMcpResults.fromResponse(sendRequest("tools/call", params));
        } catch (McpOAuthRequiredException e) {
            signInRejected = true;
            LOG.warn("Tool '" + toolName + "' on " + url + " needs a new OAuth sign-in");
            return ToolResult.error("Error: the MCP server at " + url + " rejected the stored sign-in and the token could"
                + " not be refreshed. The user has to sign in again: restarting the agent session reconnects the server"
                + " and opens the browser for sign-in.");
        } catch (IOException e) {
            LOG.warn("Failed to call tool '" + toolName + "' on " + url, e);
            return ToolResult.error("Error: failed to reach MCP server at " + url + ": " + e.getMessage());
        }
    }

    /**
     * Whether the server rejected this client's sign-in during a tool call and the token could not be refreshed.
     */
    public boolean isSignInRejected() {
        return signInRejected;
    }

    /**
     * Explicitly terminates the MCP session by sending an HTTP DELETE to the server endpoint.
     * <p>
     * Per spec, clients <b>SHOULD</b> send DELETE with the {@code Mcp-Session-Id} header when
     * they no longer need the session. The server may respond with 405 (Method Not Allowed) if
     * it does not support client-initiated session termination — this is expected and silenced.
     * <p>
     * Safe to call multiple times; no-op if no session is active.
     */
    @Override
    public void close() {
        String sid = sessionId;
        if (sid == null) return;
        sessionId = null;

        try {
            HttpURLConnection conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
            try {
                conn.setRequestMethod("DELETE");
                conn.setConnectTimeout(CLOSE_TIMEOUT_MS);
                conn.setReadTimeout(CLOSE_TIMEOUT_MS);
                applyCustomHeaders(conn);
                conn.setRequestProperty(SESSION_HEADER, sid);
                conn.getResponseCode();
            } finally {
                conn.disconnect();
            }
        } catch (Exception e) {
            LOG.debug("Session termination for " + url + " failed (expected if server doesn't support DELETE): "
                + e.getMessage());
        }
    }

    /**
     * Public entry point for non-initialize requests. Includes the session header
     * when a session is active and supports automatic session recovery on HTTP 404.
     */
    @NotNull
    private JsonObject sendRequest(@NotNull String method, @NotNull JsonObject params) throws IOException {
        return sendRequestInternal(method, params, true, false);
    }

    /**
     * Sends a JSON-RPC 2.0 POST request and returns the parsed response object.
     * Handles optional SSE envelope ({@code data: …}) transparently.
     *
     * @param method               the MCP method name (e.g. "tools/list", "tools/call")
     * @param params               the JSON-RPC params object
     * @param includeSessionHeader whether to include the Mcp-Session-Id header (false for initialize)
     * @param isRetry              true if this is a retry after session recovery — prevents infinite loops
     * @return the parsed JSON-RPC response object
     * @throws IOException on communication or unrecoverable protocol error
     */
    @NotNull
    private JsonObject sendRequestInternal(
        @NotNull String method,
        @NotNull JsonObject params,
        boolean includeSessionHeader,
        boolean isRetry
    ) throws IOException {
        JsonObject request = new JsonObject();
        request.addProperty("jsonrpc", "2.0");
        request.addProperty("id", requestId.getAndIncrement());
        request.addProperty("method", method);
        request.add("params", params);

        URI uri = URI.create(url);
        String scheme = uri.getScheme();
        if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
            throw new IOException("Unsupported URL scheme: " + scheme
                + " (only http and https are supported). URL: " + url);
        }

        // Capture the session ID to use for this specific request before sending it.
        // This is used both to set the header and to detect genuine session expiry on 404.
        String sentSessionId = sessionId;

        byte[] bodyBytes = GSON.toJson(request).getBytes(StandardCharsets.UTF_8);
        String token = bearerToken;
        HttpURLConnection conn = openPost(uri, token, includeSessionHeader ? sentSessionId : null);
        try {
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bodyBytes);
            }

            int status = conn.getResponseCode();

            // Capture session ID from response headers (may be set on any response, primarily initialize)
            String newSessionId = conn.getHeaderField(SESSION_HEADER);
            if (newSessionId != null && !newSessionId.isBlank()) {
                sessionId = newSessionId;
            }

            // Session expired — only treat 404 as session expiry when we actually sent a session header.
            // Without this guard, a real 404 (wrong URL) would be mistaken for session expiry
            // and trigger a spurious re-initialize + retry.
            if (status == 404 && !isRetry && sentSessionId != null) {
                return handleSessionExpiry(method, params, sentSessionId);
            }

            // The token expired or was revoked: refresh it once, otherwise surface the 401 so the
            // caller can run the interactive sign-in.
            if (status == 401) {
                if (!isRetry && refreshRejectedToken(token)) {
                    return sendRequestInternal(method, params, includeSessionHeader, true);
                }
                throw new McpOAuthRequiredException(url, McpOAuthChallenge.parse(conn.getHeaderField("WWW-Authenticate")));
            }

            return readResponse(conn, status);
        } finally {
            conn.disconnect();
        }
    }

    /** Opens a POST connection with the JSON-RPC, custom, auth and (when given) session headers set. */
    @NotNull
    private HttpURLConnection openPost(@NotNull URI uri, @Nullable String token, @Nullable String sessionHeader)
        throws IOException {
        HttpURLConnection conn = (HttpURLConnection) uri.toURL().openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Accept", "application/json, text/event-stream");
        applyCustomHeaders(conn);
        if (token != null) {
            conn.setRequestProperty("Authorization", "Bearer " + token);
        }
        if (sessionHeader != null) {
            conn.setRequestProperty(SESSION_HEADER, sessionHeader);
        }
        return conn;
    }

    /** Reads a response that is neither a session expiry nor a 401: empty for 202, the JSON-RPC object otherwise. */
    @NotNull
    private static JsonObject readResponse(@NotNull HttpURLConnection conn, int status) throws IOException {
        if (status == 202) {
            return new JsonObject();
        }

        InputStream stream = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
        if (stream == null) return new JsonObject();

        String responseBody;
        try (stream) {
            responseBody = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }

        if (status >= 400) {
            String snippet = responseBody.length() > 200 ? responseBody.substring(0, 200) + "..." : responseBody;
            throw new IOException("HTTP " + status + ": " + snippet);
        }

        try {
            return JsonParser.parseString(stripSseEnvelope(responseBody)).getAsJsonObject();
        } catch (Exception e) {
            throw new IOException("Unexpected response (not valid JSON): " +
                responseBody.substring(0, Math.min(responseBody.length(), 200)), e);
        }
    }

    /**
     * Replaces a token the server rejected. Concurrent requests that fail with the same token
     * refresh it once: later threads find the token already replaced and just retry.
     *
     * @return {@code true} if a different token is now available to retry with
     */
    private boolean refreshRejectedToken(@Nullable String rejected) {
        if (tokenRefresher == null) return false;
        tokenLock.lock();
        try {
            String current = bearerToken;
            if (current != null && !current.equals(rejected)) return true;
            String refreshed = tokenRefresher.refresh();
            if (refreshed == null || refreshed.equals(rejected)) return false;
            bearerToken = refreshed;
            LOG.info("Refreshed the OAuth access token for " + url);
            return true;
        } finally {
            tokenLock.unlock();
        }
    }

    private void applyCustomHeaders(@NotNull HttpURLConnection conn) {
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            String name = entry.getKey();
            if (name == null || name.isBlank()) continue;
            conn.setRequestProperty(name, entry.getValue() != null ? entry.getValue() : "");
        }
    }

    /**
     * Handles session expiry by re-initializing and retrying the original request.
     * Uses a {@link ReentrantLock} so that concurrent threads encountering 404 do not
     * all attempt to re-initialize — only the first one does, and others wait and reuse
     * the new session.
     *
     * @param expiredSessionId the session ID that was sent with the failed request, used for
     *                         a double-check under the lock to skip re-initialization when a
     *                         concurrent thread has already established a new session
     */
    @NotNull
    private JsonObject handleSessionExpiry(
        @NotNull String method,
        @NotNull JsonObject params,
        @NotNull String expiredSessionId
    ) throws IOException {
        LOG.info("Session expired on " + url + " (HTTP 404), re-initializing");
        reinitLock.lock();
        try {
            // Double-check: another thread may have already re-initialized while we waited for the lock.
            // Only re-initialize if the current session is still the expired one (or has been cleared).
            // If a different (newer) session is active, skip re-init and fall through to retry with it.
            if (sessionId == null || expiredSessionId.equals(sessionId)) {
                sessionId = null;
                initialize();
            }
        } finally {
            reinitLock.unlock();
        }
        return sendRequestInternal(method, params, true, true);
    }

    /**
     * Parses the JSON-RPC response to an {@code initialize} request.
     * Returns the server's reported protocol version and identity.
     *
     * @throws IOException if the response contains a JSON-RPC error
     */
    @NotNull
    static InitializeInfo parseInitializeResult(@NotNull JsonObject response) throws IOException {
        if (response.has(KEY_ERROR)) {
            throw new IOException("MCP initialize failed: " + errorMessage(response));
        }
        JsonObject result = response.has(KEY_RESULT) ? response.getAsJsonObject(KEY_RESULT) : new JsonObject();
        String protocolVersion = result.has(KEY_PROTOCOL_VERSION) ? result.get(KEY_PROTOCOL_VERSION).getAsString() : "";
        String serverName = "";
        String serverVersion = "";
        if (result.has(KEY_SERVER_INFO) && result.get(KEY_SERVER_INFO).isJsonObject()) {
            JsonObject serverInfo = result.getAsJsonObject(KEY_SERVER_INFO);
            serverName = serverInfo.has("name") ? serverInfo.get("name").getAsString() : "";
            serverVersion = serverInfo.has(KEY_VERSION) ? serverInfo.get(KEY_VERSION).getAsString() : "";
        }
        return new InitializeInfo(protocolVersion, serverName, serverVersion);
    }

    /**
     * Parses a {@code tools/list} JSON-RPC response into a list of tool definitions.
     * Tools with empty or missing names are skipped.
     *
     * @throws IOException if the response contains a JSON-RPC error
     */
    @NotNull
    static List<ToolInfo> parseToolList(@NotNull JsonObject response) throws IOException {
        if (response.has(KEY_ERROR)) {
            throw new IOException("MCP tools/list failed: " + errorMessage(response));
        }
        List<ToolInfo> tools = new ArrayList<>();
        if (!response.has(KEY_RESULT)) return tools;

        JsonObject result = response.getAsJsonObject(KEY_RESULT);
        if (!result.has(KEY_TOOLS)) return tools;

        for (JsonElement element : result.getAsJsonArray(KEY_TOOLS)) {
            JsonObject toolObj = element.getAsJsonObject();
            String name = toolObj.has("name") ? toolObj.get("name").getAsString() : "";
            String desc = toolObj.has("description") ? toolObj.get("description").getAsString() : "";
            JsonObject schema = toolObj.has("inputSchema") ? toolObj.getAsJsonObject("inputSchema") : null;
            if (!name.isEmpty()) {
                tools.add(new ToolInfo(name, desc, schema));
            }
        }
        return tools;
    }

    /**
     * Extracts concatenated text from an MCP {@code content} array.
     */
    @NotNull
    static String extractTextContent(@NotNull JsonObject result) {
        if (!result.has("content")) return "";
        JsonArray content = result.getAsJsonArray("content");
        StringBuilder sb = new StringBuilder();
        for (JsonElement element : content) {
            JsonObject item = element.getAsJsonObject();
            if ("text".equals(item.has("type") ? item.get("type").getAsString() : "")) {
                if (!sb.isEmpty()) sb.append('\n');
                sb.append(item.has("text") ? item.get("text").getAsString() : "");
            }
        }
        return sb.toString();
    }

    /**
     * Extracts the error message from a JSON-RPC error response.
     */
    @NotNull
    static String errorMessage(@NotNull JsonObject response) {
        if (response.has(KEY_ERROR) && response.get(KEY_ERROR).isJsonObject()) {
            JsonObject err = response.getAsJsonObject(KEY_ERROR);
            return err.has("message") ? err.get("message").getAsString() : err.toString();
        }
        return "unknown error";
    }

    /**
     * Strips the {@code data: } SSE envelope if present.
     * Some MCP servers return {@code data: {...}\n\n} even for single non-streaming responses.
     * Returns the content of the first non-empty {@code data:} line, or the original body
     * if no such line is found.
     */
    @NotNull
    private static String stripSseEnvelope(@NotNull String body) {
        String trimmed = body.trim();
        for (String line : trimmed.split("\n")) {
            String stripped = line.trim();
            if (stripped.startsWith(DATA_PREFIX)) {
                String json = stripped.substring(DATA_PREFIX.length()).trim();
                if (!json.isEmpty()) {
                    return json;
                }
            }
        }
        return body;
    }
}
