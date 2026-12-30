package com.github.copilot.mcp;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Thin stdio-to-HTTP proxy for the MCP protocol.
 * Reads MCP JSON-RPC messages from stdin, forwards them to the in-IDE McpHttpServer
 * via HTTP POST, and writes responses back to stdout.
 *
 * <p>This process is spawned by ACP-compatible agents (Copilot CLI, Claude, Kiro, etc.)
 * via {@code --additional-mcp-config}. The IDE's McpHttpServer handles all protocol
 * logic, tool schemas, and tool execution — this proxy is just a transport adapter.</p>
 *
 * <p>McpHttpServer's Streamable-HTTP transport requires every non-{@code initialize} request to
 * carry the {@code Mcp-Session-Id} it handed back on {@code initialize} (see
 * {@code McpSessionRegistry}), and rejects unknown/expired ones with HTTP 404. This proxy
 * captures that header from the {@code initialize} response and echoes it on every later
 * request. If the session has since expired server-side (idle timeout, or the HTTP server was
 * restarted), it transparently re-initializes and retries once — the agent on the other end of
 * stdin/stdout never sees an HTTP session at all, so it has no way to recover on its own.</p>
 *
 * <p>Usage: {@code java -jar mcp-server.jar --port <N>}</p>
 */
public class McpStdioProxy {

    private static final Logger LOG = Logger.getLogger(McpStdioProxy.class.getName());
    private static final String SESSION_ID_HEADER = "Mcp-Session-Id";
    private static final String META_PROTOCOL_VERSION = "io.modelcontextprotocol/protocolVersion";
    private static final int HTTP_SESSION_EXPIRED = 404;
    private static final int CONNECT_TIMEOUT_MS = 500;
    private static final int READ_TIMEOUT_MS = 600_000;
    private static final int RETRY_DELAY_MS = 500;
    private static final int MAX_RETRIES = 10;
    private static final String DEFAULT_PATH = "/mcp";

    @SuppressWarnings("java:S106") // System.out is intentional — MCP protocol requires stdout
    public static void main(String[] args) {
        int port = parsePort(args);
        if (port <= 0) {
            System.err.println("Usage: java -jar mcp-server.jar --port <port>");
            System.exit(1);
        }

        String mcpUrl = buildMcpUrl(port, parsePath(args));
        LOG.log(Level.INFO, "MCP stdio proxy starting, forwarding to {0}", mcpUrl);

        waitForServer(port);
        McpNotificationListener.start(mcpUrl, SESSION, McpStdioProxy::writeNotification);

        // Closing the executor first waits for the requests still running, so their responses are written.
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
             ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor()) {
            readMessages(reader, requests, line -> processMessage(mcpUrl, line));
        } catch (IOException e) {
            LOG.log(Level.SEVERE, "Stdin read error", e);
        }
    }

    /**
     * Hands each message to {@code process}: requests through {@code requests}, so that a sub-agent's tool call does
     * not wait behind a long one such as {@code sleep}, and everything else in the order it was read.
     */
    static void readMessages(BufferedReader reader, Executor requests, Consumer<String> process) throws IOException {
        String line;
        while ((line = reader.readLine()) != null) {
            String message = line.trim();
            if (isBlankLine(message)) continue;
            if (runsConcurrently(message)) {
                requests.execute(() -> process.accept(message));
            } else {
                process.accept(message);
            }
        }
    }

    /**
     * Whether a message is a request other than {@code initialize}. The session must exist before any other request,
     * and notifications and responses keep their order. Pure function — no I/O.
     */
    static boolean runsConcurrently(String message) {
        return findObjectValue(message, 0, "method") >= 0
            && findObjectValue(message, 0, "id") >= 0
            && !isInitializeMessage(message);
    }

    /**
     * The {@code Mcp-Session-Id} minted by the most recent {@code initialize} call, echoed on
     * every later request and used by the {@link McpNotificationListener} to open the session's
     * notification stream.
     */
    private static final ProxySession SESSION = new ProxySession();

    /**
     * The raw {@code initialize} line most recently read from stdin, cached so a mid-stream
     * session expiry (idle timeout, or the HTTP server being restarted) can be recovered from by
     * replaying it — see {@link #processMessage}.
     */
    private static volatile String lastInitializeMessage;

    private static final ReentrantLock REINITIALIZE_LOCK = new ReentrantLock();

    private static void writeNotification(String message) {
        try {
            StdoutLines.write(message);
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Failed to write MCP notification to stdout", e);
        }
    }

    private static void processMessage(String mcpUrl, String line) {
        if (isInitializeMessage(line)) {
            lastInitializeMessage = line;
        }
        try {
            ForwardResult result = forwardToServer(mcpUrl, line);
            if (result.status() == HTTP_SESSION_EXPIRED
                && lastInitializeMessage != null
                && !isInitializeMessage(line)
                && buildStatelessHeaders(line).isEmpty()) {
                // The MCP Streamable-HTTP spec says a client that gets a 404 for its session
                // should recover by re-initializing. The agent on the other end of this stdio
                // pipe never sees Mcp-Session-Id at all, so it has no way to do that itself —
                // replay the cached `initialize` call here to mint a fresh session, then retry
                // the original request once against it.
                reinitialize(mcpUrl, result.sessionId());
                result = forwardToServer(mcpUrl, line);
            }
            if (shouldForwardResponse(result.body())) {
                StdoutLines.write(result.body());
            }
        } catch (Exception e) {
            LOG.log(Level.WARNING, "Failed to forward MCP message", e);
            writeErrorResponse(line, Objects.requireNonNullElse(e.getMessage(), e.toString()));
        }
    }

    /** Re-initializes once for all the requests that found {@code expiredSessionId} gone at the same time. */
    private static void reinitialize(String mcpUrl, String expiredSessionId) throws IOException {
        REINITIALIZE_LOCK.lock();
        try {
            if (!Objects.equals(SESSION.get(), expiredSessionId)) return;
            LOG.log(Level.INFO, "MCP session expired; re-initializing and retrying");
            forwardToServer(mcpUrl, lastInitializeMessage);
        } finally {
            REINITIALIZE_LOCK.unlock();
        }
    }

    static int parsePort(String[] args) {
        for (int i = 0; i < args.length - 1; i++) {
            if ("--port".equals(args[i])) {
                try {
                    return Integer.parseInt(args[i + 1]);
                } catch (NumberFormatException e) {
                    return -1;
                }
            }
        }
        return -1;
    }

    /**
     * The endpoint path given with {@code --path}, or {@code /mcp} when there is none or the value is not a path
     * below {@code /mcp}. A nested session's agent is started with the path of its own endpoint, which is how the
     * server tells its tool calls from the chat's. Pure function — no I/O.
     */
    static String parsePath(String[] args) {
        for (int i = 0; i < args.length - 1; i++) {
            if ("--path".equals(args[i])) {
                String path = args[i + 1];
                boolean belowMcp = path.equals(DEFAULT_PATH) || path.startsWith(DEFAULT_PATH + "/");
                return belowMcp && !path.contains("..") && !path.contains("?") ? path : DEFAULT_PATH;
            }
        }
        return DEFAULT_PATH;
    }

    /**
     * Builds the MCP endpoint URL for a given port.
     * Pure function — no I/O.
     */
    static String buildMcpUrl(int port) {
        return buildMcpUrl(port, DEFAULT_PATH);
    }

    /**
     * Builds the MCP endpoint URL for a given port and path.
     * Pure function — no I/O.
     */
    static String buildMcpUrl(int port, String path) {
        return "http://127.0.0.1:" + port + path;
    }

    /**
     * Builds the health-check endpoint URL for a given port.
     * Pure function — no I/O.
     */
    static String buildHealthUrl(int port) {
        return "http://127.0.0.1:" + port + "/health";
    }

    /**
     * Returns {@code true} if a line (after trimming) is blank and should be
     * skipped in the message-reading loop.
     * Pure function — no I/O.
     */
    static boolean isBlankLine(String line) {
        return line == null || line.isEmpty();
    }

    /**
     * Returns {@code true} if the server response should be forwarded to stdout.
     * Notifications (HTTP 202) produce a null response; those are not forwarded.
     * Pure function — no I/O.
     */
    static boolean shouldForwardResponse(String response) {
        return response != null && !response.isEmpty();
    }

    private static void waitForServer(int port) {
        String healthUrl = buildHealthUrl(port);
        for (int i = 0; i < MAX_RETRIES; i++) {
            try {
                HttpURLConnection conn = (HttpURLConnection) URI.create(healthUrl).toURL().openConnection();
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(3000);
                if (conn.getResponseCode() == 200) {
                    LOG.log(Level.INFO, "MCP server is ready on port {0}", port);
                    return;
                }
            } catch (IOException ignored) {
                // Server not ready yet
            }
            try {
                // Antipattern (DESIGN-PRINCIPLES.md): Thread.sleep blocks a thread. Kept here because
                // McpStdioProxy is a standalone process without IntelliJ platform APIs available.
                Thread.sleep(RETRY_DELAY_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        LOG.log(Level.WARNING, "MCP server not reachable on port {0} after {1} retries",
            new Object[]{port, MAX_RETRIES});
    }

    /**
     * Result of forwarding one JSON-RPC message to the HTTP server: the HTTP status code, the
     * response body (null for a 202-Accepted notification with no body) and the session id the
     * request was sent with. Exposing the status lets the caller detect an expired session (404)
     * and self-heal — see {@link #processMessage}.
     */
    private record ForwardResult(int status, String body, String sessionId) {
    }

    private static ForwardResult forwardToServer(String mcpUrl, String jsonBody) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) URI.create(mcpUrl).toURL().openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setRequestProperty("Content-Type", "application/json");
        Map<String, String> statelessHeaders = buildStatelessHeaders(jsonBody);
        if (!statelessHeaders.isEmpty()) {
            // 2026-07-28+: no sessions; mirror body fields into the required request headers.
            statelessHeaders.forEach(conn::setRequestProperty);
        }
        String sessionId = statelessHeaders.isEmpty() ? SESSION.get() : null;
        if (sessionId != null) conn.setRequestProperty(SESSION_ID_HEADER, sessionId);

        try (OutputStream os = conn.getOutputStream()) {
            os.write(jsonBody.getBytes(StandardCharsets.UTF_8));
        }

        int status = conn.getResponseCode();
        if (isInitializeMessage(jsonBody)) captureSessionId(conn);
        if (status == 202) {
            // Notification accepted — no response body
            return new ForwardResult(status, null, sessionId);
        }
        if (status == 200) {
            try (InputStream is = conn.getInputStream()) {
                return new ForwardResult(status, new String(is.readAllBytes(), StandardCharsets.UTF_8), sessionId);
            }
        }

        // Error — read error stream
        try (InputStream es = conn.getErrorStream()) {
            if (es != null) {
                return new ForwardResult(status, new String(es.readAllBytes(), StandardCharsets.UTF_8), sessionId);
            }
        }
        throw new IOException("MCP server returned HTTP " + status);
    }

    /**
     * Captures the {@code Mcp-Session-Id} of an {@code initialize} response so it can be echoed on
     * subsequent requests. Other responses repeat the id they were sent with, and a late one from an
     * expired session must not bring that id back.
     */
    private static void captureSessionId(HttpURLConnection conn) {
        SESSION.set(conn.getHeaderField(SESSION_ID_HEADER));
    }

    /**
     * For a 2026-07-28+ (stateless) message, returns the HTTP headers the server requires
     * ({@code MCP-Protocol-Version}, {@code Mcp-Method}, and {@code Mcp-Name} for
     * tools/call and resources/read), derived from the body. Returns an empty map for legacy
     * messages, which carry no {@code io.modelcontextprotocol/protocolVersion} in
     * {@code params._meta}; a stateless message always yields at least the version header, so
     * "empty" unambiguously means "legacy". Pure function — no I/O.
     */
    static Map<String, String> buildStatelessHeaders(String message) {
        String version = metaProtocolVersion(message);
        if (version == null) return Map.of();
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("MCP-Protocol-Version", version);
        String method = methodOf(message);
        if (method != null) {
            headers.put("Mcp-Method", method);
            String nameField = nameFieldFor(method);
            String name = nameField == null ? null : paramsString(message, nameField);
            if (name != null) headers.put("Mcp-Name", encodeHeaderValue(name));
        }
        return headers;
    }

    /**
     * The {@code params} field mirrored into {@code Mcp-Name} for a method, or null if none.
     */
    private static String nameFieldFor(String method) {
        if ("tools/call".equals(method)) return "name";
        if ("resources/read".equals(method)) return "uri";
        return null;
    }

    /**
     * Encodes a header value as plain ASCII when safe, otherwise as {@code =?base64?...?=}.
     */
    static String encodeHeaderValue(String value) {
        boolean safe = !value.isEmpty() && !value.startsWith("=?base64?")
            && !Character.isWhitespace(value.charAt(0))
            && !Character.isWhitespace(value.charAt(value.length() - 1));
        for (int i = 0; safe && i < value.length(); i++) {
            char c = value.charAt(i);
            safe = c >= 0x20 && c <= 0x7E;
        }
        if (safe) return value;
        return "=?base64?" + Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)) + "?=";
    }

    /**
     * The top-level {@code method} string of a JSON-RPC message, or null.
     */
    static String methodOf(String json) {
        int start = findObjectValue(json, 0, "method");
        return start < 0 ? null : readJsonString(json, start);
    }

    /**
     * String value of a key on {@code params}, or null.
     */
    static String paramsString(String json, String key) {
        int params = findObjectValue(json, 0, "params");
        if (params < 0 || json.charAt(params) != '{') return null;
        int start = findObjectValue(json, params, key);
        return start < 0 ? null : readJsonString(json, start);
    }

    /**
     * The {@code io.modelcontextprotocol/protocolVersion} in {@code params._meta}, or null.
     */
    static String metaProtocolVersion(String json) {
        int params = findObjectValue(json, 0, "params");
        if (params < 0 || json.charAt(params) != '{') return null;
        int meta = findObjectValue(json, params, "_meta");
        if (meta < 0 || json.charAt(meta) != '{') return null;
        int start = findObjectValue(json, meta, META_PROTOCOL_VERSION);
        return start < 0 ? null : readJsonString(json, start);
    }

    /**
     * Given the index of an opening '{', returns the index of the first character of the value for
     * {@code key} among that object's direct members (skipping nested objects/arrays), or -1.
     * The index passed may be 0 for a document whose first non-space character is '{'.
     */
    private static int findObjectValue(String json, int objectStart, String key) {
        int i = objectStart;
        while (i < json.length() && json.charAt(i) != '{') i++;
        if (i >= json.length()) return -1;
        i++;
        while (true) {
            i = skipSeparators(json, i);
            if (i >= json.length() || json.charAt(i) != '"') return -1;
            int keyEnd = stringEnd(json, i);
            if (keyEnd < 0) return -1;
            String name = unescape(json.substring(i + 1, keyEnd));
            int valueStart = valueStartAfterColon(json, keyEnd + 1);
            if (valueStart < 0) return -1;
            if (name.equals(key)) return valueStart;
            i = skipValue(json, valueStart);
            if (i < 0) return -1;
        }
    }

    /**
     * Skips whitespace and commas between object members.
     */
    private static int skipSeparators(String s, int i) {
        while (i < s.length() && (Character.isWhitespace(s.charAt(i)) || s.charAt(i) == ',')) i++;
        return i;
    }

    /**
     * Index of the first character of the value after the ':' following a key, or -1.
     */
    private static int valueStartAfterColon(String s, int from) {
        int i = skipWhitespace(s, from);
        if (i >= s.length() || s.charAt(i) != ':') return -1;
        return skipWhitespace(s, i + 1);
    }

    private static int skipWhitespace(String s, int i) {
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        return i;
    }

    /**
     * Index of the closing quote for the string starting at {@code start}, or -1.
     */
    private static int stringEnd(String s, int start) {
        int i = start + 1;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '"') return i;
            i += (c == '\\') ? 2 : 1;
        }
        return -1;
    }

    /**
     * Returns the index just past the JSON value starting at {@code i}, or -1 if malformed.
     */
    private static int skipValue(String s, int i) {
        if (i >= s.length()) return -1;
        char c = s.charAt(i);
        if (c == '"') {
            int end = stringEnd(s, i);
            return end < 0 ? -1 : end + 1;
        }
        if (c == '{' || c == '[') return skipContainer(s, i);
        int j = i;
        while (j < s.length() && ",}]".indexOf(s.charAt(j)) < 0) j++;
        return j;
    }

    /**
     * Returns the index just past the object/array starting at {@code start}, or -1 if unterminated.
     */
    private static int skipContainer(String s, int start) {
        int depth = 0;
        int j = start;
        while (j < s.length()) {
            char d = s.charAt(j);
            if (d == '"') {
                j = stringEnd(s, j);
                if (j < 0) return -1;
            } else if (d == '{' || d == '[') {
                depth++;
            } else if (d == '}' || d == ']') {
                depth--;
                if (depth == 0) return j + 1;
            }
            j++;
        }
        return -1;
    }

    /**
     * Reads the JSON string literal at {@code start}; null if the value there is not a string.
     */
    private static String readJsonString(String s, int start) {
        if (start >= s.length() || s.charAt(start) != '"') return null;
        int end = stringEnd(s, start);
        return end < 0 ? null : unescape(s.substring(start + 1, end));
    }

    private static String unescape(String raw) {
        if (raw.indexOf('\\') < 0) return raw;
        StringBuilder sb = new StringBuilder(raw.length());
        int i = 0;
        while (i < raw.length()) {
            char c = raw.charAt(i);
            if (c != '\\' || i + 1 >= raw.length()) {
                sb.append(c);
                i++;
            } else if (raw.charAt(i + 1) == 'u') {
                i = appendUnicodeEscape(raw, i, sb);
            } else {
                sb.append(simpleEscape(raw.charAt(i + 1)));
                i += 2;
            }
        }
        return sb.toString();
    }

    /**
     * Maps the character after a backslash to its value; unknown escapes (including {@code \" \\ \/})
     * map to themselves.
     */
    private static char simpleEscape(char n) {
        return switch (n) {
            case 'n' -> '\n';
            case 't' -> '\t';
            case 'r' -> '\r';
            case 'b' -> '\b';
            case 'f' -> '\f';
            default -> n;
        };
    }

    /**
     * Appends the character for the {@code \}{@code uXXXX} escape whose backslash is at {@code i}
     * (or the literal text if malformed) and returns the index after the consumed input.
     */
    private static int appendUnicodeEscape(String raw, int i, StringBuilder sb) {
        if (i + 6 <= raw.length()) {
            try {
                sb.append((char) Integer.parseInt(raw.substring(i + 2, i + 6), 16));
                return i + 6;
            } catch (NumberFormatException ignored) {
                // fall through: keep the text as-is
            }
        }
        sb.append("\\u");
        return i + 2;
    }

    /**
     * Detects whether a raw JSON-RPC message is an {@code initialize} request, using the same
     * lightweight scan-to-delimiter approach as {@link #extractJsonRpcId} (no JSON library on
     * the classpath — this proxy is intentionally dependency-free). Pure function — no I/O.
     */
    static boolean isInitializeMessage(String message) {
        int methodIdx = message.indexOf("\"method\"");
        if (methodIdx < 0) return false;

        int colon = message.indexOf(':', methodIdx);
        if (colon < 0) return false;

        int start = colon + 1;
        while (start < message.length() && Character.isWhitespace(message.charAt(start))) {
            start++;
        }
        int end = start;
        while (end < message.length()
            && message.charAt(end) != ','
            && message.charAt(end) != '}') {
            end++;
        }
        return "\"initialize\"".equals(message.substring(start, end).trim());
    }

    /**
     * Attempts to extract the request id from a JSON-RPC message and send
     * an error response back to stdout.
     */
    static void writeErrorResponse(String originalMessage, String errorMessage) {
        try {
            StdoutLines.write(buildErrorResponse(originalMessage, errorMessage));
        } catch (IOException e) {
            LOG.log(Level.SEVERE, "Failed to write error response", e);
        }
    }

    /**
     * Builds a JSON-RPC error response by extracting the request id from the original message.
     * Pure function — no I/O.
     */
    static String buildErrorResponse(String originalMessage, String errorMessage) {
        String id = extractJsonRpcId(originalMessage);
        String text = errorMessage == null ? "Internal error" : errorMessage;
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id
            + ",\"error\":{\"code\":-32603,\"message\":\""
            + text.replace("\"", "'") + "\"}}";
    }

    /**
     * Extracts the JSON-RPC "id" value from a raw JSON message without full parsing.
     * Returns "null" if not found.
     * Pure function — no I/O.
     */
    static String extractJsonRpcId(String message) {
        int idIdx = message.indexOf("\"id\"");
        if (idIdx < 0) return "null";

        int colon = message.indexOf(':', idIdx);
        if (colon < 0) return "null";

        int start = colon + 1;
        while (start < message.length() && Character.isWhitespace(message.charAt(start))) {
            start++;
        }
        int end = start;
        while (end < message.length()
            && message.charAt(end) != ','
            && message.charAt(end) != '}') {
            end++;
        }
        return message.substring(start, end).trim();
    }
}
