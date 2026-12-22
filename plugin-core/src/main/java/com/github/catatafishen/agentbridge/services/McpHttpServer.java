package com.github.catatafishen.agentbridge.services;

import com.github.catatafishen.agentbridge.client.nested.NestedSessionPolicy;
import com.github.catatafishen.agentbridge.services.hooks.HookQueryHandler;
import com.github.catatafishen.agentbridge.services.hooks.HookToolHandler;
import com.github.catatafishen.agentbridge.settings.McpServerSettings;
import com.github.catatafishen.agentbridge.settings.TransportMode;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.util.messages.Topic;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * HTTP server exposing the MCP (Model Context Protocol) endpoint.
 * Supports two transport modes configured via {@link McpServerSettings#getTransportMode()}:
 * <ul>
 *   <li><b>Streamable HTTP</b> — POST /mcp for JSON-RPC request/response</li>
 *   <li><b>SSE</b> — GET /sse opens an event stream; POST /message sends requests,
 *       responses arrive via the SSE stream</li>
 * </ul>
 * GET /health is always available for status checks.
 */
public final class McpHttpServer implements Disposable, McpServerControl {
    private static final Logger LOG = Logger.getInstance(McpHttpServer.class);
    private static final String CONTENT_TYPE = "Content-Type";
    private static final String APPLICATION_JSON = "application/json";
    static final String MCP_SESSION_ID_HEADER = "Mcp-Session-Id";
    private static final String MISSING_SESSION_ID = "Missing " + MCP_SESSION_ID_HEADER;
    private static final String MISSING_SESSION_ID_INITIALIZE_FIRST =
        MISSING_SESSION_ID + ". Initialize the MCP transport session first.";
    private static final String UNKNOWN_SESSION = "Unknown or expired MCP session: ";
    private static final String MCP_PROTOCOL_VERSION_HEADER = "MCP-Protocol-Version";
    private static final long HTTP_SESSION_SWEEP_INTERVAL_MINUTES = 5;
    private static final String LOOPBACK_HOST = "127.0.0.1";
    private static final String HTTP_OWNER_PREFIX = "http:";
    private static final String ALLOWED_REQUEST_HEADERS =
        CONTENT_TYPE + ", " + MCP_SESSION_ID_HEADER + ", " + MCP_PROTOCOL_VERSION_HEADER + ", Mcp-Method, Mcp-Name";

    /**
     * Fired on the project message bus when the MCP server starts or stops.
     */
    public static final Topic<StatusListener> STATUS_TOPIC =
        Topic.create("McpHttpServer.Status", StatusListener.class);

    /**
     * Listener notified when the MCP HTTP server starts or stops.
     */
    public interface StatusListener {
        void serverStatusChanged();
    }

    private final Project project;
    private HttpServer httpServer;
    private McpProtocolHandler protocolHandler;
    private McpSseTransport sseTransport;
    private TransportMode activeTransportMode;
    private java.util.concurrent.ExecutorService requestExecutor;
    private java.util.concurrent.ScheduledExecutorService sessionCleanupExecutor;
    private final AtomicInteger activeConnections = new AtomicInteger(0);
    private final McpSessionRegistry httpSessions = new McpSessionRegistry();
    /**
     * Upper bound on open {@code GET /mcp} notification streams. Each holds one of the
     * {@link #REQUEST_THREADS} request threads for as long as it is open, so the cap leaves the
     * rest free for tool calls.
     */
    private static final int MAX_NOTIFICATION_STREAMS = 8;
    private static final int REQUEST_THREADS = 20;
    private static final long LIST_CHANGED_DEBOUNCE_MILLIS = 300;
    private static final long STREAM_KEEP_ALIVE_SECONDS = 30;
    private final McpNotificationStreams notificationStreams = new McpNotificationStreams(MAX_NOTIFICATION_STREAMS);
    /** Runs the debounced {@code tools/list_changed} send and the notification streams' keep-alive comments. */
    private java.util.concurrent.ScheduledExecutorService notificationExecutor;
    private Runnable toolsChangedSubscription;
    private final AtomicLong lastAutoReconnectAtNanos = new AtomicLong(0);
    /**
     * Prefix of the log lines about an MCP session id.
     */
    private static final String LOG_SESSION = "MCP session ";
    /**
     * Shared by in-flight tool requests, exclusive for an auto-reconnect restart. The restart
     * only proceeds if it can take the exclusive side without waiting, so a request that
     * arrives after the earlier check but before the restart runs can never be dropped.
     */
    private final java.util.concurrent.locks.ReentrantReadWriteLock restartGate =
        new java.util.concurrent.locks.ReentrantReadWriteLock();
    private static final long AUTO_RECONNECT_COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(30);
    // Overridable in tests: the shared app-wide AppExecutorUtil pool can be contended by other
    // tests running in the same JVM, making its scheduling latency unpredictable under load.
    private java.util.concurrent.Executor reconnectExecutor =
        com.intellij.util.concurrency.AppExecutorUtil.getAppExecutorService();
    private volatile boolean running;

    public McpHttpServer(@NotNull Project project) {
        this.project = project;
    }

    /**
     * Test-only hook to replace the executor used by {@link #maybeAutoReconnectExpiredSession}
     * with a synchronous/deterministic one, avoiding flakiness from the real app-wide thread
     * pool's scheduling latency under test-JVM contention.
     */
    void setReconnectExecutorForTest(@NotNull java.util.concurrent.Executor executor) {
        this.reconnectExecutor = executor;
    }

    public static McpHttpServer getInstance(@NotNull Project project) {
        return (McpHttpServer) project.getService(McpServerControl.class);
    }

    public void start() throws IOException {
        synchronized (this) {
            if (running) return;
            McpServerSettings settings = McpServerSettings.getInstance(project);
            int port = settings.getPort();
            boolean isStatic = settings.isStaticPort();
            activeTransportMode = settings.getTransportMode();

            protocolHandler = new McpProtocolHandler(project);

            int actualPort = bindServerPort(port, isStatic);
            if (!isStatic && actualPort != port) {
                settings.setPort(actualPort);
                LOG.info("[MCP] port conflict: " + port + " was in use; allocated " + actualPort + " instead for project: " + project.getBasePath());
            }

            httpServer.createContext("/health", this::handleHealth);
            httpServer.createContext("/hooks/query", new HookQueryHandler(project)::handle);
            httpServer.createContext("/hooks/tool", new HookToolHandler(project)::handle);

            if (activeTransportMode == TransportMode.SSE) {
                sseTransport = new McpSseTransport(project, protocolHandler);
                httpServer.createContext("/sse", sseTransport::handleSseConnect);
                httpServer.createContext("/message", sseTransport::handleMessage);
                sseTransport.start();
            } else {
                httpServer.createContext("/mcp", this::handleMcp);
            }

            // Bounded thread pool. SSE connections and Streamable HTTP notification streams each
            // block a thread while open; tool calls are short-lived. Cap at 20 to prevent thread
            // exhaustion from reconnection storms, with a small queue (50) to absorb bursts; tasks
            // rejected beyond capacity get auto-500'd by HttpServer.
            // Core size equals the maximum: a ThreadPoolExecutor only grows past its core size once
            // the queue is full, so with a smaller core a few blocked streams would leave tool calls
            // waiting in the queue. Idle core threads still time out.
            var pool = new java.util.concurrent.ThreadPoolExecutor(
                REQUEST_THREADS, REQUEST_THREADS, 60, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>(50),
                r -> {
                    Thread t = new Thread(r, "mcp-http");
                    t.setDaemon(true);
                    return t;
                },
                new java.util.concurrent.ThreadPoolExecutor.AbortPolicy()
            );
            pool.allowCoreThreadTimeOut(true);
            requestExecutor = pool;
            httpServer.setExecutor(requestExecutor);
            httpServer.start();
            if (activeTransportMode == TransportMode.STREAMABLE_HTTP) {
                startHttpSessionCleanup();
            }
            startToolListNotifications();
            running = true;
            LOG.info("[MCP] server started on port " + actualPort + " (" + activeTransportMode.getDisplayName()
                + ") for project: " + project.getBasePath());
        }
        // Fire status notification AFTER releasing the synchronized lock. Firing inside the lock
        // is a deadlock risk: syncPublisher dispatches listeners synchronously, and any listener
        // that re-enters start()/stop() from another thread would deadlock on the monitor.
        project.getMessageBus().syncPublisher(STATUS_TOPIC).serverStatusChanged();
    }

    /**
     * Attempts to bind to the given port. In static mode, fails immediately if unavailable.
     * In dynamic mode, tries up to 100 consecutive ports starting from the configured one.
     * Sets {@link #httpServer} on success and returns the actual bound port.
     */
    private int bindServerPort(int port, boolean isStatic) throws IOException {
        JdkHttpServerConfig.ensureNoDelay();
        if (isStatic) {
            try {
                httpServer = HttpServer.create(new InetSocketAddress(LOOPBACK_HOST, port), 0);
            } catch (IOException e) {
                throw new IOException("MCP server port " + port + " is already in use. "
                    + "Disable 'Static Port' in settings to allow automatic port allocation, "
                    + "or free port " + port + " and try again.", e);
            }
            return port;
        }

        int actualPort = port;
        IOException lastError = null;
        for (int attempt = 0; attempt < 100; attempt++) {
            try {
                httpServer = HttpServer.create(new InetSocketAddress(LOOPBACK_HOST, actualPort), 0);
                return actualPort;
            } catch (IOException e) {
                lastError = e;
                actualPort++;
            }
        }
        throw new IOException("Failed to bind MCP server to any port starting from " + port, lastError);
    }

    /**
     * Start on a specific port (saves the port to settings first).
     */
    public void start(int port) throws IOException {
        McpServerSettings.getInstance(project).setPort(port);
        start();
    }

    public void stop() {
        stop(true);
    }

    /**
     * @param notifyListeners whether to publish {@link #STATUS_TOPIC}. False during {@link #dispose()}: when the
     *                        plugin is unloaded dynamically the project stays open, and listeners that react by
     *                        looking this service up again would make the platform cache a "service not found"
     *                        entry keyed by the old plugin's {@link McpServerControl} class, which keeps the old
     *                        plugin class loader alive and prevents the plugin from unloading.
     */
    private void stop(boolean notifyListeners) {
        boolean notify;
        synchronized (this) {
            if (!running || httpServer == null) return;
            // Flipped before anything is torn down: a stateless request that finishes while the server is
            // stopping then sees running == false and releases the terminals it created itself, instead of
            // being missed by the sweep below, which may have run before the request created its terminal.
            running = false;
            stopToolListNotifications();
            if (sseTransport != null) {
                sseTransport.stop();
                sseTransport = null;
            }
            stopHttpSessionCleanup();
            closeAllHttpSessions();
            closeStatelessOwnerTerminals();
            httpServer.stop(1);
            httpServer = null;
            if (requestExecutor != null) {
                requestExecutor.shutdownNow();
                requestExecutor = null;
            }
            protocolHandler = null;
            activeTransportMode = null;
            activeConnections.set(0);
            notify = notifyListeners && !project.isDisposed();
            LOG.info("[MCP] server stopped for project: " + project.getBasePath());
        }
        // Fire status notification AFTER releasing the synchronized lock. Firing inside the lock
        // is a deadlock risk: syncPublisher dispatches listeners synchronously, and any listener
        // that re-enters start()/stop() from another thread would deadlock on the monitor.
        if (notify) {
            project.getMessageBus().syncPublisher(STATUS_TOPIC).serverStatusChanged();
        }
    }

    public boolean isRunning() {
        return running;
    }

    /**
     * Returns the name of the agent that connected via MCP {@code initialize},
     * or {@code null} if no agent has connected yet or the server is not running.
     */
    public @Nullable String getConnectedAgentName() {
        McpProtocolHandler handler = protocolHandler;
        return handler != null ? handler.getConnectedAgentName() : null;
    }

    public TransportMode getActiveTransportMode() {
        return activeTransportMode;
    }

    public int getPort() {
        return httpServer != null ? httpServer.getAddress().getPort() : 0;
    }

    public int getActiveConnections() {
        if (sseTransport != null) {
            return sseTransport.getActiveSessionCount();
        }
        return activeConnections.get();
    }

    private static final int LOG_MAX_CHARS = 2000;

    private static String truncateForLog(String s) {
        if (s == null || s.length() <= LOG_MAX_CHARS) return s;
        return s.substring(0, LOG_MAX_CHARS) + "... [truncated " + (s.length() - LOG_MAX_CHARS) + " chars]";
    }

    private static final int MAX_REQUEST_BODY_BYTES = 10 * 1024 * 1024; // 10 MB

    /**
     * The nested session key the request's endpoint path stands for, or {@code null} for the chat's own endpoint.
     */
    private static @Nullable String nestedKeyOf(@NotNull HttpExchange exchange) {
        java.net.URI uri = exchange.getRequestURI();
        return uri == null ? null : NestedSessionPolicy.sessionKeyFromPath(uri.getPath());
    }

    private void handleMcp(HttpExchange exchange) throws IOException {
        // CORS headers for browser-based agents and MCP transport session propagation.
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.getResponseHeaders().set(
            "Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");
        exchange.getResponseHeaders().set(
            "Access-Control-Allow-Headers", ALLOWED_REQUEST_HEADERS);
        exchange.getResponseHeaders().set(
            "Access-Control-Expose-Headers", MCP_SESSION_ID_HEADER);

        // Force a fresh localhost connection for each request to avoid stale pooled sockets after
        // long model think gaps. MCP ownership is carried by Mcp-Session-Id, not by the TCP socket.
        // See issue #841.
        exchange.getResponseHeaders().set("Connection", "close");

        switch (exchange.getRequestMethod()) {
            case "POST" -> handleMcpPost(exchange);
            case "GET" -> handleNotificationStream(exchange);
            case "DELETE" -> handleSessionDelete(exchange);
            case "OPTIONS" -> {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
            }
            default -> {
                exchange.sendResponseHeaders(405, -1);
                exchange.close();
            }
        }
    }

    private void handleMcpPost(@NotNull HttpExchange exchange) throws IOException {
        activeConnections.incrementAndGet();
        McpServerSettings settings = McpServerSettings.getInstance(project);
        HttpOwnerResolution owner = null;
        boolean retainNewSession = false;
        try {
            byte[] bodyBytes = exchange.getRequestBody().readNBytes(MAX_REQUEST_BODY_BYTES + 1);
            if (bodyBytes.length > MAX_REQUEST_BODY_BYTES) {
                sendJsonRpcError(exchange, 413, -32600,
                    "Request body exceeds " + MAX_REQUEST_BODY_BYTES + " byte limit");
                return;
            }
            String body = new String(bodyBytes, StandardCharsets.UTF_8);
            if (settings.isDebugLoggingEnabled()) {
                LOG.info("[MCP] <<< " + truncateForLog(body));
            }

            String statelessVersion = McpSessionRegistry.statelessVersion(body);
            if (statelessVersion != null) {
                handleStatelessPost(exchange, body, statelessVersion, settings.isDebugLoggingEnabled());
                return;
            }

            owner = resolveHttpOwner(exchange, body);
            if (owner == null) return;
            String response = dispatchHttpMessage(exchange, owner, body);
            boolean initialized = completeInitialization(exchange, owner, response);
            writeHttpResponse(exchange, response, settings.isDebugLoggingEnabled());

            if (initialized && owner.newSessionId() != null) {
                httpSessions.recordGeneration(owner.newSessionId(), currentAgentGeneration());
            }
            retainNewSession = initialized;
        } catch (Exception e) {
            LOG.warn("MCP request error", e);
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            sendJsonRpcError(exchange, 500, -32603, "Internal error: " + msg);
        } finally {
            if (owner != null && owner.newSessionId() != null && !retainNewSession) {
                closeHttpSession(owner.newSessionId());
            }
            exchange.close();
            activeConnections.decrementAndGet();
        }
    }

    private @Nullable String dispatchHttpMessage(
        @NotNull HttpExchange exchange,
        @NotNull HttpOwnerResolution owner,
        @NotNull String body
    ) {
        String ownerKey = owner.ownerKey();
        // A nested session's agent calls its own endpoint, /mcp/nested/<token>. Its calls then run under the
        // nested session's key, which is what makes the server refuse the tools nobody can answer and deny
        // approvals. The transport session is still tracked under ownerKey (expiry, cleanup).
        String nestedKey = nestedKeyOf(exchange);
        String handlerKey = nestedKey != null ? nestedKey : ownerKey;
        // Established (tool) requests hold the shared side of restartGate so an agent
        // restart can only run while none is in flight; initialize bypasses it so a
        // restarting agent can always re-handshake.
        boolean gated = owner.kind() == HttpOwnerKind.ESTABLISHED;
        if (gated) restartGate.readLock().lock();
        try {
            return handlerKey != null
                ? protocolHandler.handleMessage(body, handlerKey)
                : protocolHandler.handleMessage(body);
        } finally {
            if (gated) restartGate.readLock().unlock();
            if (ownerKey != null) {
                finishHttpRequest(ownerKey);
            }
        }
    }

    private static void writeHttpResponse(
        @NotNull HttpExchange exchange,
        @Nullable String response,
        boolean debugLogging
    ) throws IOException {
        if (response == null) {
            // Notification — no response needed.
            exchange.sendResponseHeaders(202, -1);
            return;
        }
        if (debugLogging) {
            LOG.info("[MCP] >>> " + truncateForLog(response));
        }
        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set(CONTENT_TYPE, APPLICATION_JSON);
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    /**
     * Fixed owner for all stateless requests; clientInfo is not unique per instance, so it is not used for ownership.
     */
    private static final String STATELESS_OWNER_KEY = "stateless:default";
    private static final int ERROR_HEADER_MISMATCH = -32020;
    private static final int ERROR_UNSUPPORTED_PROTOCOL_VERSION = -32022;
    private static final String KEY_METHOD = "method";
    private static final String KEY_PARAMS = "params";
    private static final String KEY_ERROR = "error";
    private static final String HEADER_MCP_METHOD = "Mcp-Method";
    private static final String HEADER_MCP_NAME = "Mcp-Name";
    private static final String HEADER_ORIGIN = "Origin";
    private static final String METHOD_TOOLS_CALL = "tools/call";

    /**
     * Builds the HeaderMismatch message for a header whose value differs from the request body.
     */
    private static String headerMismatch(String header, @Nullable String headerValue, @Nullable String bodyValue) {
        return "Header mismatch: " + header + " header '" + headerValue
            + "' does not match body value '" + bodyValue + "'";
    }

    /**
     * Handles a 2026-07-28+ request: no session, no initialize. Validates the required request
     * headers against the body, then delegates to the protocol handler under a fixed owner key.
     * Any {@code Mcp-Session-Id} header is ignored (never minted or echoed), per the spec.
     */
    void handleStatelessPost(HttpExchange exchange, String body, String bodyVersion,
                             boolean debugLogging) throws IOException {
        // The id is read first so that every rejection below can echo it: the stdio proxy forwards these
        // bodies unchanged, and a client cannot correlate (and may time out on) an error without it.
        JsonObject request = parseRequestObject(body);
        JsonElement id = request != null ? request.get("id") : null;

        if (!isAllowedOrigin(exchange.getRequestHeaders().getFirst(HEADER_ORIGIN))) {
            sendJsonRpcError(exchange, 403, -32600, "Forbidden: invalid Origin", id);
            return;
        }
        if (!McpProtocolHandler.isSupportedProtocolVersion(bodyVersion)) {
            sendUnsupportedVersion(exchange, bodyVersion, id);
            return;
        }
        String headerVersion = exchange.getRequestHeaders().getFirst(MCP_PROTOCOL_VERSION_HEADER);
        if (!Objects.equals(headerVersion, bodyVersion)) {
            sendJsonRpcError(exchange, 400, ERROR_HEADER_MISMATCH,
                headerMismatch(MCP_PROTOCOL_VERSION_HEADER, headerVersion, bodyVersion), id);
            return;
        }
        if (request == null) {
            sendJsonRpcError(exchange, 400, -32600, "Request body must be a JSON object", null);
            return;
        }

        String method = request.has(KEY_METHOD) && request.get(KEY_METHOD).isJsonPrimitive()
            ? request.get(KEY_METHOD).getAsString() : null;
        String headerMethod = exchange.getRequestHeaders().getFirst(HEADER_MCP_METHOD);
        if (method != null && !method.equals(headerMethod)) {
            sendJsonRpcError(exchange, 400, ERROR_HEADER_MISMATCH,
                headerMismatch(HEADER_MCP_METHOD, headerMethod, method), id);
            return;
        }
        String nameError = validateNameHeader(exchange, request, method);
        if (nameError != null) {
            sendJsonRpcError(exchange, 400, ERROR_HEADER_MISMATCH, nameError, id);
            return;
        }

        String response = dispatchStateless(body, METHOD_TOOLS_CALL.equals(method), nestedKeyOf(exchange));
        if (response == null) {
            exchange.sendResponseHeaders(202, -1);
            return;
        }
        if (debugLogging) {
            LOG.info("[MCP] stateless response: " + truncateForLog(response));
        }
        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set(CONTENT_TYPE, APPLICATION_JSON);
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    /**
     * Runs the request under the fixed stateless owner; tool calls hold the shared side of
     * {@code restartGate} so an agent restart cannot run while one is in flight.
     *
     * <p>Stateless requests have no session to end, so their terminals would otherwise outlive the server:
     * {@link #stop()} releases them, and a call that finishes after the server stopped releases whatever it
     * created, the same way {@link #finishHttpRequest} does for sessions that ended mid-call.</p>
     */
    private @Nullable String dispatchStateless(String body, boolean gated, @Nullable String nestedKey) {
        if (gated) restartGate.readLock().lock();
        // Captured before the call: stop() nulls the field, and the handler may be gone by the time we return.
        McpProtocolHandler handler = protocolHandler;
        try {
            return handler.handleMessage(body, nestedKey != null ? nestedKey : STATELESS_OWNER_KEY);
        } finally {
            if (gated) restartGate.readLock().unlock();
            if (!running) closeStatelessOwnerTerminals();
        }
    }

    /**
     * Releases the terminals created under the shared stateless owner. Uses {@code getServiceIfCreated}
     * for the same reason as {@link #closeAllHttpSessions}: requesting the service while the project is
     * being disposed throws, and a tracker that was never created has nothing to close.
     */
    private void closeStatelessOwnerTerminals() {
        if (project.isDisposed()) return;
        AgentTabTracker tracker = project.getServiceIfCreated(AgentTabTracker.class);
        if (tracker != null) tracker.closeOwnedTerminalTabs(STATELESS_OWNER_KEY);
    }

    /**
     * DNS-rebinding protection required by the 2026-07-28 spec: an absent Origin is allowed
     * (non-browser clients); a present one must be a loopback host.
     */
    static boolean isAllowedOrigin(@Nullable String origin) {
        if (origin == null || origin.isEmpty()) return true;
        try {
            String host = java.net.URI.create(origin).getHost();
            return "localhost".equalsIgnoreCase(host) || LOOPBACK_HOST.equals(host) || "[::1]".equals(host);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * The {@code params} field mirrored into {@code Mcp-Name} for a method, or null if none.
     */
    private static @Nullable String nameFieldFor(@Nullable String method) {
        if (METHOD_TOOLS_CALL.equals(method)) return "name";
        if ("resources/read".equals(method)) return "uri";
        return null;
    }

    /**
     * Validates {@code Mcp-Name} for tools/call (params.name) and resources/read (params.uri); null if OK.
     */
    static @Nullable String validateNameHeader(HttpExchange exchange, JsonObject request, @Nullable String method) {
        String field = nameFieldFor(method);
        if (field == null) return null;

        String bodyValue = null;
        if (request.has(KEY_PARAMS) && request.get(KEY_PARAMS).isJsonObject()) {
            var value = request.getAsJsonObject(KEY_PARAMS).get(field);
            if (value != null && value.isJsonPrimitive()) bodyValue = value.getAsString();
        }
        String raw = exchange.getRequestHeaders().getFirst(HEADER_MCP_NAME);
        if (raw == null) return "Header mismatch: missing required " + HEADER_MCP_NAME + " header";
        String headerValue = decodeHeaderValue(raw);
        if (headerValue == null) return "Header mismatch: malformed Base64 value in " + HEADER_MCP_NAME + " header";
        if (bodyValue != null && !headerValue.equals(bodyValue)) {
            return headerMismatch(HEADER_MCP_NAME, headerValue, bodyValue);
        }
        return null;
    }

    /**
     * Decodes the {@code =?base64?...?=} sentinel; returns the input unchanged if not encoded, null if malformed.
     */
    static @Nullable String decodeHeaderValue(String raw) {
        if (raw.startsWith("=?base64?") && raw.endsWith("?=") && raw.length() >= 11) {
            try {
                String encoded = raw.substring("=?base64?".length(), raw.length() - 2);
                return new String(java.util.Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
        return raw;
    }

    private static @Nullable JsonObject parseRequestObject(String body) {
        try {
            JsonElement parsed = JsonParser.parseString(body);
            return parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
        } catch (JsonParseException e) {
            return null;
        }
    }

    private static void sendUnsupportedVersion(HttpExchange exchange, String requested,
                                               @Nullable JsonElement id) throws IOException {
        JsonObject error = new JsonObject();
        error.addProperty("code", ERROR_UNSUPPORTED_PROTOCOL_VERSION);
        error.addProperty("message", "Unsupported protocol version: " + requested);
        JsonObject data = new JsonObject();
        com.google.gson.JsonArray supported = new com.google.gson.JsonArray();
        McpProtocolHandler.supportedProtocolVersions().forEach(supported::add);
        data.add("supported", supported);
        error.add("data", data);
        JsonObject resp = new JsonObject();
        resp.addProperty("jsonrpc", "2.0");
        if (id != null) resp.add("id", id);
        resp.add(KEY_ERROR, error);
        byte[] bytes = resp.toString().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set(CONTENT_TYPE, APPLICATION_JSON);
        exchange.sendResponseHeaders(400, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    enum HttpOwnerKind {
        INVALID,
        INITIALIZE,
        ESTABLISHED
    }

    record HttpOwnerResolution(
        @NotNull HttpOwnerKind kind,
        @Nullable String ownerKey,
        @Nullable String newSessionId
    ) {
        static @NotNull HttpOwnerResolution invalid() {
            return new HttpOwnerResolution(HttpOwnerKind.INVALID, null, null);
        }

        static @NotNull HttpOwnerResolution initialize(@NotNull String sessionId) {
            return new HttpOwnerResolution(
                HttpOwnerKind.INITIALIZE,
                McpSessionRegistry.ownerKey("http", sessionId),
                sessionId);
        }

        static @NotNull HttpOwnerResolution established(@NotNull String sessionId) {
            return new HttpOwnerResolution(
                HttpOwnerKind.ESTABLISHED,
                McpSessionRegistry.ownerKey("http", sessionId),
                null);
        }
    }

    @Nullable HttpOwnerResolution resolveHttpOwner(
        @NotNull HttpExchange exchange,
        @NotNull String body
    ) throws IOException {
        McpSessionRegistry.RequestKind kind = McpSessionRegistry.classifyRequest(body);
        if (kind == McpSessionRegistry.RequestKind.INVALID) {
            // Let the protocol handler return the precise JSON-RPC parse/validation error.
            return HttpOwnerResolution.invalid();
        }

        if (kind == McpSessionRegistry.RequestKind.INITIALIZE) {
            int cap = getMaxOpenHttpSessions();
            String sessionId = httpSessions.openSession(cap);
            if (sessionId == null) {
                sendJsonRpcError(exchange, 503, -32000,
                    "MCP session limit reached (" + cap + " concurrent sessions)."
                        + " Close an existing session or raise the limit in"
                        + " Settings → AgentBridge → MCP Server.");
                return null;
            }
            return HttpOwnerResolution.initialize(sessionId);
        }

        String sessionId = exchange.getRequestHeaders().getFirst(MCP_SESSION_ID_HEADER);
        if (sessionId == null || sessionId.isBlank()) {
            sendJsonRpcError(exchange, 400, -32600, MISSING_SESSION_ID_INITIALIZE_FIRST);
            return null;
        }
        if (!httpSessions.touch(sessionId)) {
            // The connected agent process is still alive and trying to use tools, but its
            // MCP session has expired server-side (idle sweep, manual server restart, etc.).
            // Without this, the CLI would keep sending tool_call requests that all 404 forever
            // — the user only discovers it after several failed tool calls, and the only fix
            // was manually clicking "Restart MCP Server" in Settings. Auto-reconnect here so
            // the agent renegotiates a fresh MCP session immediately; restart() also attempts
            // session/resume so conversation history is preserved when the agent supports it.
            maybeAutoReconnectExpiredSession(sessionId);
            sendJsonRpcError(exchange, 404, -32600, UNKNOWN_SESSION + sessionId);
            return null;
        }

        exchange.getResponseHeaders().set(MCP_SESSION_ID_HEADER, sessionId);
        return HttpOwnerResolution.established(sessionId);
    }

    /**
     * Publishes a newly allocated session only on the HTTP response containing an
     * InitializeResult, as required by the Streamable HTTP transport specification.
     */
    boolean completeInitialization(
        @NotNull HttpExchange exchange,
        @NotNull HttpOwnerResolution owner,
        @Nullable String response
    ) {
        String sessionId = owner.newSessionId();
        if (sessionId == null) return true;
        if (!containsInitializeResult(response)) {
            closeHttpSession(sessionId);
            return false;
        }
        exchange.getResponseHeaders().set(MCP_SESSION_ID_HEADER, sessionId);
        return true;
    }

    static boolean containsInitializeResult(@Nullable String response) {
        if (response == null) return false;
        try {
            JsonObject parsed = JsonParser.parseString(response).getAsJsonObject();
            return !parsed.has(KEY_ERROR)
                && parsed.has("result")
                && parsed.get("result").isJsonObject();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private void handleSessionDelete(@NotNull HttpExchange exchange) throws IOException {
        String sessionId = exchange.getRequestHeaders().getFirst(MCP_SESSION_ID_HEADER);
        if (sessionId == null || sessionId.isBlank()) {
            sendJsonRpcError(exchange, 400, -32600, MISSING_SESSION_ID);
            exchange.close();
            return;
        }
        if (!closeHttpSession(sessionId)) {
            sendJsonRpcError(exchange, 404, -32600, UNKNOWN_SESSION + sessionId);
            exchange.close();
            return;
        }

        exchange.sendResponseHeaders(204, -1);
        exchange.close();
    }

    /**
     * Handles {@code GET /mcp}: opens the session's server-to-client event stream, used to send
     * {@code notifications/tools/list_changed}. Blocks until the stream closes. The stream does
     * not count as activity, so it never keeps an idle session from expiring; when the session
     * ends, the stream is closed with it.
     */
    private void handleNotificationStream(@NotNull HttpExchange httpExchange) throws IOException {
        try (HttpExchange exchange = httpExchange) {
            String accept = exchange.getRequestHeaders().getFirst("Accept");
            if (accept == null || !accept.contains("text/event-stream")) {
                sendJsonRpcError(exchange, 406, -32600,
                    "GET opens the session's notification stream; send Accept: text/event-stream");
                return;
            }
            String sessionId = exchange.getRequestHeaders().getFirst(MCP_SESSION_ID_HEADER);
            if (sessionId == null || sessionId.isBlank()) {
                sendJsonRpcError(exchange, 400, -32600, MISSING_SESSION_ID_INITIALIZE_FIRST);
                return;
            }
            if (!httpSessions.isOpen(sessionId)) {
                sendJsonRpcError(exchange, 404, -32600, UNKNOWN_SESSION + sessionId);
                return;
            }
            exchange.getResponseHeaders().set(MCP_SESSION_ID_HEADER, sessionId);
            if (!notificationStreams.serve(exchange, sessionId)) {
                sendJsonRpcError(exchange, 503, -32000, "Too many open MCP notification streams ("
                    + MAX_NOTIFICATION_STREAMS + ")");
            }
        }
    }

    private void startToolListNotifications() {
        notificationExecutor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "mcp-notifications");
            thread.setDaemon(true);
            return thread;
        });
        notificationExecutor.scheduleAtFixedRate(notificationStreams::sendKeepAlive,
            STREAM_KEEP_ALIVE_SECONDS, STREAM_KEEP_ALIVE_SECONDS, TimeUnit.SECONDS);
        ToolListChangeNotifier notifier = new ToolListChangeNotifier(
            notificationExecutor, LIST_CHANGED_DEBOUNCE_MILLIS, this::broadcastToAgents);
        toolsChangedSubscription = com.github.catatafishen.agentbridge.psi.PlatformApiCompat
            .subscribeToolsChanged(project, notifier::onToolsChanged);
    }

    private void stopToolListNotifications() {
        if (toolsChangedSubscription != null) {
            toolsChangedSubscription.run();
            toolsChangedSubscription = null;
        }
        if (notificationExecutor != null) {
            notificationExecutor.shutdownNow();
            notificationExecutor = null;
        }
        notificationStreams.closeAll();
    }

    /** Sends a server-initiated message to every connected agent, on whichever transport is active. */
    private void broadcastToAgents(@NotNull String jsonRpcMessage) {
        LOG.info("[MCP] notifying connected agents: " + jsonRpcMessage);
        notificationStreams.broadcast(jsonRpcMessage);
        McpSseTransport sse = sseTransport;
        if (sse != null) sse.broadcast(jsonRpcMessage);
    }

    private boolean closeHttpSession(@NotNull String sessionId) {
        notificationStreams.close(sessionId);
        if (!httpSessions.closeSession(sessionId)) return false;
        AgentTabTracker.getInstance(project).closeOwnedTerminalTabs(
            McpSessionRegistry.ownerKey("http", sessionId));
        return true;
    }

    /**
     * Auto-reconnects the active agent when its own MCP HTTP session has expired, or is
     * otherwise unknown to this server. Without this, a live conversation would sit there
     * repeatedly failing tool calls until the user notices and manually restarts the server.
     *
     * <p>Throttled to once per {@link #AUTO_RECONNECT_COOLDOWN_NANOS} — a burst of tool calls
     * from the same dying session would otherwise trigger a reconnect storm. Best-effort: the
     * restart runs {@link ActiveAgentManager#restart()}, which attempts {@code session/resume}
     * so conversation history is preserved when the agent advertises that capability.</p>
     */
    private void maybeAutoReconnectExpiredSession(@NotNull String sessionId) {
        Long retiredGeneration = httpSessions.retiredGeneration(sessionId);
        long currentGeneration = currentAgentGeneration();
        // The current request (the stale one) is itself counted in activeConnections.
        boolean otherRequestsInFlight = activeConnections.get() > 1;
        if (!shouldAutoReconnect(retiredGeneration, currentGeneration, otherRequestsInFlight)) {
            LOG.info(LOG_SESSION + sessionId + " is unknown or expired (issued by this server: "
                + (retiredGeneration != null) + ", session generation: " + retiredGeneration
                + ", current agent generation: " + currentGeneration + ", other requests in flight: "
                + otherRequestsInFlight + "); not restarting the active agent.");
            return;
        }
        long now = System.nanoTime();
        long last = lastAutoReconnectAtNanos.get();
        if (now - last < AUTO_RECONNECT_COOLDOWN_NANOS
            || !lastAutoReconnectAtNanos.compareAndSet(last, now)) {
            return;
        }
        // Resolved defensively (like tryGetSettings()): Project.getService() throws
        // IllegalStateException on a bare mock Project in unit tests. getInstance() is
        // @NotNull by contract, so no separate null check is needed once construction succeeds.
        ActiveAgentManager agentManager;
        try {
            agentManager = ActiveAgentManager.getInstance(project);
        } catch (RuntimeException e) {
            return;
        }
        if (!agentManager.isConnected()) return;
        LOG.warn(LOG_SESSION + sessionId + " expired while the agent was still connected; "
            + "auto-reconnecting so it renegotiates a fresh MCP session.");
        reconnectExecutor.execute(() -> {
            // Atomic with request admission: skip if any tool request is in flight right now.
            if (!restartGate.writeLock().tryLock()) {
                LOG.info(LOG_SESSION + sessionId + " expired but a request is in flight; "
                    + "not restarting the active agent.");
                return;
            }
            try {
                agentManager.restart();
            } catch (RuntimeException e) {
                LOG.warn("Auto-reconnect after expired MCP session failed", e);
            } finally {
                restartGate.writeLock().unlock();
            }
        });
    }

    /**
     * Decides whether an unknown/expired MCP session justifies restarting the active agent.
     *
     * <p>Ownership is bound to the agent process the manager is running, not to anything a client
     * claims about itself: each session records the {@code ActiveAgentManager} agent generation
     * current when it was initialized. Only a session this server issued, whose generation is known
     * and equals the current one, belongs to the running agent and may restart it. An ID this server
     * never issued, a session without a recorded generation, and a session from an earlier agent
     * process are never restartable. The restart itself is additionally gated by {@code restartGate}
     * so it cannot drop an in-flight request.</p>
     *
     * @param retiredGeneration generation recorded for the retired session; {@code null} if the ID was
     *                          never issued by this server, {@link McpSessionRegistry#NO_GENERATION} if
     *                          none was recorded
     */
    static boolean shouldAutoReconnect(
        @Nullable Long retiredGeneration,
        long currentGeneration,
        boolean otherRequestsInFlight
    ) {
        if (retiredGeneration == null || otherRequestsInFlight) return false;
        return retiredGeneration != McpSessionRegistry.NO_GENERATION && retiredGeneration == currentGeneration;
    }

    private long currentAgentGeneration() {
        try {
            return ActiveAgentManager.getInstance(project).getAgentGeneration();
        } catch (RuntimeException e) {
            // No agent manager (bare project in unit tests): nothing is restartable.
            return McpSessionRegistry.NO_GENERATION;
        }
    }

    private void startHttpSessionCleanup() {
        sessionCleanupExecutor = java.util.concurrent.Executors
            .newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "mcp-http-session-cleanup");
                thread.setDaemon(true);
                return thread;
            });
        sessionCleanupExecutor.scheduleAtFixedRate(
            this::closeExpiredHttpSessions,
            HTTP_SESSION_SWEEP_INTERVAL_MINUTES,
            HTTP_SESSION_SWEEP_INTERVAL_MINUTES,
            java.util.concurrent.TimeUnit.MINUTES
        );
    }

    private void stopHttpSessionCleanup() {
        if (sessionCleanupExecutor == null) return;
        sessionCleanupExecutor.shutdownNow();
        sessionCleanupExecutor = null;
    }

    private void closeExpiredHttpSessions() {
        try {
            var expired = httpSessions.expireIdleSessions(getHttpSessionIdleTimeoutNanos());
            expired.forEach(notificationStreams::close);
            if (expired.isEmpty() || project.isDisposed()) return;

            AgentTabTracker tracker = AgentTabTracker.getInstance(project);
            for (String sessionId : expired) {
                tracker.closeOwnedTerminalTabs(
                    McpSessionRegistry.ownerKey("http", sessionId));
            }
            LOG.info("Expired " + expired.size() + " idle MCP HTTP session(s)");
        } catch (RuntimeException e) {
            LOG.warn("Failed to expire idle MCP HTTP sessions", e);
        }
    }

    private int getMaxOpenHttpSessions() {
        McpServerSettings settings = tryGetSettings();
        return settings != null
            ? settings.getMaxOpenHttpSessions()
            : McpServerSettings.DEFAULT_MAX_OPEN_HTTP_SESSIONS;
    }

    private long getHttpSessionIdleTimeoutNanos() {
        McpServerSettings settings = tryGetSettings();
        int minutes = settings != null
            ? settings.getHttpSessionIdleTimeoutMinutes()
            : McpServerSettings.DEFAULT_HTTP_SESSION_IDLE_TIMEOUT_MINUTES;
        return java.util.concurrent.TimeUnit.MINUTES.toNanos(minutes);
    }

    /**
     * Reads the persistent settings service for this project. Returns {@code null} when the
     * service cannot be resolved (e.g. mock projects in unit tests) so callers can fall back
     * to the shipping defaults without letting a test-only wiring quirk break production paths.
     */
    private @Nullable McpServerSettings tryGetSettings() {
        try {
            return McpServerSettings.getInstance(project);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Refreshes activity after a request completes. If DELETE or idle expiry won a race with an
     * in-flight tool call, close any terminal that the call created after session termination.
     */
    private void finishHttpRequest(@NotNull String ownerKey) {
        if (!ownerKey.startsWith(HTTP_OWNER_PREFIX)) return;
        String sessionId = ownerKey.substring(HTTP_OWNER_PREFIX.length());
        if (!httpSessions.touch(sessionId) && !project.isDisposed()) {
            AgentTabTracker.getInstance(project).closeOwnedTerminalTabs(ownerKey);
        }
    }

    private void closeAllHttpSessions() {
        // Use getServiceIfCreated so we do not force-instantiate AgentTabTracker during
        // project dispose. If the tracker was never created, no terminal tabs were ever
        // registered as owned by an MCP session, so there is nothing to close. Requesting
        // the service via getService() during dispose fails with IncorrectOperationException
        // ("services of ProjectImpl has already been disposed").
        notificationStreams.closeAll();
        var drained = httpSessions.drainSessions();
        if (drained.isEmpty()) return;
        AgentTabTracker tracker = project.getServiceIfCreated(AgentTabTracker.class);
        if (tracker == null) return;
        for (String sessionId : drained) {
            tracker.closeOwnedTerminalTabs(
                McpSessionRegistry.ownerKey("http", sessionId));
        }
    }

    /**
     * Builds a health-check JSON response string. Package-private for testing.
     */
    static String buildHealthResponse(boolean serverRunning, String transportName, String projectName) {
        com.google.gson.JsonObject obj = new com.google.gson.JsonObject();
        obj.addProperty("status", serverRunning ? "ok" : "stopped");
        obj.addProperty("transport", transportName);
        obj.addProperty("project", projectName);
        obj.addProperty("server", "agentbridge");
        obj.addProperty("version", com.github.catatafishen.agentbridge.BuildInfo.getVersion());
        return obj.toString();
    }

    private void handleHealth(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        String transport = activeTransportMode != null ? activeTransportMode.name() : "none";
        String json = buildHealthResponse(running, transport, project.getName());
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set(CONTENT_TYPE, APPLICATION_JSON);
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @Override
    public void dispose() {
        stop(false);
    }

    /**
     * Builds a JSON-RPC error response string. Uses Gson for proper JSON escaping.
     * Package-private for testing.
     */
    static String buildJsonRpcErrorResponse(int rpcCode, String message) {
        return buildJsonRpcErrorResponse(rpcCode, message, null);
    }

    /**
     * As {@link #buildJsonRpcErrorResponse(int, String)}, echoing the request's {@code id} when it has one
     * so the client can correlate the error with its request.
     */
    static String buildJsonRpcErrorResponse(int rpcCode, String message, @Nullable JsonElement id) {
        com.google.gson.JsonObject error = new com.google.gson.JsonObject();
        error.addProperty("code", rpcCode);
        error.addProperty("message", message);
        com.google.gson.JsonObject resp = new com.google.gson.JsonObject();
        resp.addProperty("jsonrpc", "2.0");
        if (id != null) resp.add("id", id);
        resp.add(KEY_ERROR, error);
        return resp.toString();
    }

    /**
     * Sends a JSON-RPC error response over the HTTP exchange.
     */
    private static void sendJsonRpcError(HttpExchange exchange, int httpStatus, int rpcCode, String message) throws IOException {
        sendJsonRpcError(exchange, httpStatus, rpcCode, message, null);
    }

    private static void sendJsonRpcError(HttpExchange exchange, int httpStatus, int rpcCode, String message,
                                         @Nullable JsonElement id) throws IOException {
        byte[] bytes = buildJsonRpcErrorResponse(rpcCode, message, id).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set(CONTENT_TYPE, APPLICATION_JSON);
        exchange.sendResponseHeaders(httpStatus, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
