package com.github.catatafishen.agentbridge.client.acp;

import com.github.catatafishen.agentbridge.acp.protocol.NewSessionResponse;
import com.github.catatafishen.agentbridge.client.AbstractClient;
import com.github.catatafishen.agentbridge.client.acp.transport.JsonRpcTransport;
import com.github.catatafishen.agentbridge.model.ContentBlock;
import com.github.catatafishen.agentbridge.model.PromptResponse;
import com.github.catatafishen.agentbridge.model.SessionUpdate;
import com.github.catatafishen.agentbridge.services.AgentProfile;
import com.github.catatafishen.agentbridge.services.AgentProfileManager;
import com.github.catatafishen.agentbridge.settings.AcpClientBinaryResolver;
import com.github.catatafishen.agentbridge.settings.BinaryDetector;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.SystemInfo;
import com.intellij.util.SystemProperties;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.VisibleForTesting;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public final class KiroClient extends AcpClient {

    private static final Logger LOG = Logger.getInstance(KiroClient.class);
    private static final String KEY_RAW_INPUT = "rawInput";
    private static final String KEY_AGENTBRIDGE = "@agentbridge/";
    private static final String AGENTBRIDGE_ALL_TOOLS = "@agentbridge";
    private static final String KEY_STATUS = "status";
    private static final String KIRO_CLI = "kiro-cli";
    private static final String KIRO_DB_FILE = "data.sqlite3";
    private static final String KEY_COMMANDS = "commands";
    private static final String KEY_DESCRIPTION = "description";
    private static final String KEY_SESSION_ID = "sessionId";

    /**
     * Matches ANSI escape sequences (e.g. {@code \033[31m}, {@code \033[0m}).
     */
    private static final Pattern ANSI_ESCAPE = Pattern.compile("\\x1b\\[[\\d;]*[a-zA-Z]");

    /**
     * Rolling buffer of the last few stderr lines for crash diagnostics.
     */
    private final Deque<String> recentStderr = new ArrayDeque<>();
    private static final int STDERR_BUFFER_SIZE = 30;

    /**
     * The first stderr line that looks like a Rust panic header, captured immediately on arrival.
     * With RUST_BACKTRACE=1, the backtrace can be 50+ lines long, evicting the panic header from
     * {@link #recentStderr} before {@link #tryRecoverPromptException} runs. Storing it eagerly
     * ensures the actual crash reason is always surfaced in the UI.
     */
    private volatile @Nullable String capturedPanicLine = null;

    /**
     * Test-only injection point for {@link #createKiroBinaryResolver()}.
     * When non-null, {@link #createKiroBinaryResolver()} returns this value instead of
     * constructing a real {@link AcpClientBinaryResolver} (which requires the IntelliJ Application).
     * Package-private so only same-package tests can set it.
     */
    @VisibleForTesting
    @Nullable
    AcpClientBinaryResolver binaryResolverOverride = null;

    public KiroClient(Project project) {
        super(project);
    }

    /**
     * Test constructor — injects a mock transport without launching a real process.
     * Package-private so only same-package tests can use it.
     * Mirrors the equivalent constructor in {@link AcpClient}.
     */
    KiroClient(Project project, JsonRpcTransport transport) {
        super(project, transport);
    }

    @Override
    protected void registerHandlers() {
        // Clear crash state from any previous process lifecycle so stale panic lines
        // don't leak into error messages after a restart.
        capturedPanicLine = null;
        synchronized (recentStderr) {
            recentStderr.clear();
        }

        // Register combined handler for both standard and Kiro-specific notifications
        transport.onNotification(notification -> {
            String method = notification.method();
            if ("session/update".equals(method)) {
                // Delegate to parent's session update handler
                handleSessionUpdate(notification.params());
            } else if (method.startsWith("_kiro.dev/") || method.equals("_session/terminate")) {
                handleKiroNotification(method, notification.params());
            }
        });

        // Register request and stderr handlers from parent
        transport.onRequest(this::handleAgentRequest);
        transport.onStderr(line -> {
            LOG.warn("[" + agentId() + " stderr] " + line);
            synchronized (recentStderr) {
                recentStderr.addLast(line);
                if (recentStderr.size() > STDERR_BUFFER_SIZE) recentStderr.removeFirst();
            }
            // Capture the first panic line immediately for tryRecoverPromptException.
            // With RUST_BACKTRACE=1, the backtrace can exceed the rolling buffer size,
            // evicting the panic header before tryRecoverPromptException is called.
            if (capturedPanicLine == null && isPanicLine(line)) {
                capturedPanicLine = stripAnsi(line.trim());
            }
            // When Kiro's agent-loop thread panics, the Rust panic hook prints the message to
            // stderr but the main process thread stays alive — stdout remains open, so readLoop
            // never gets EOF and pending futures wait until the full inactivity timeout (minutes).
            // Force-kill the process as soon as we detect a panic so readLoop gets EOF immediately
            // and the error surfaces in the UI within ~500ms instead of after the timeout.
            // Match any Rust thread panic, not just threads named "agent".
            if (isPanicLine(line)) {
                LOG.warn("Kiro panic detected — force-killing process to unblock pending futures");
                destroyProcess();
            }
        });
    }

    /**
     * Handles Kiro v3's {@code _kiro/auth/getAccessToken} reverse callback by reading the
     * OIDC access token from the Kiro CLI's local SQLite database and returning it.
     * <p>
     * In v3, the harness no longer holds its own auth state — instead it calls back to the
     * host (IDE extension or, in our case, this plugin) to obtain a fresh token whenever
     * the underlying API credentials need renewal. This mirrors how the Kiro VS Code extension
     * works: the extension holds the OIDC session and hands tokens to the CLI on demand.
     * <p>
     * We read the token from the same SQLite DB the CLI itself populated during {@code kiro login}
     * ({@code ~/Library/Application Support/kiro-cli/data.sqlite3}, table {@code auth_kv},
     * key {@code kirocli:odic:token}). We return {@code accessToken} and {@code expiresAt}, plus the
     * {@code profileArn} of the selected Q Developer profile (from the {@code state} table, key
     * {@code api.codewhisperer.profile}). The harness forwards {@code profileArn} to the backend,
     * which rejects requests without it ({@code "profileArn is required for this request"}).
     * <p>
     * All other requests are delegated to the parent {@link AcpClient#handleAgentRequest}.
     */
    @Override
    protected void handleAgentRequest(JsonElement id,
                                      JsonRpcTransport.IncomingRequest request) {
        switch (request.method()) {
            case "_kiro/auth/getAccessToken" -> handleGetAccessToken(id);
            case "_kiro/terminal/shell_type" -> handleShellType(id);
            default -> super.handleAgentRequest(id, request);
        }
    }

    /**
     * Handles Kiro v3's {@code _kiro/terminal/shell_type} reverse callback.
     * Returns the name of the user's default shell (e.g. {@code "zsh"}, {@code "bash"}).
     * Reads {@code $SHELL} env var and returns its basename; falls back to {@code "cmd"}
     * on Windows and {@code "bash"} elsewhere.
     */
    private void handleShellType(JsonElement id) {
        String shellType = resolveShellType();
        JsonObject result = new JsonObject();
        result.addProperty("shellType", shellType);
        transport.sendResponse(id, result);
        LOG.debug("Kiro v3: _kiro/terminal/shell_type — returned " + shellType);
    }

    static String resolveShellType() {
        String shell = System.getenv("SHELL");
        if (shell != null && !shell.isBlank()) {
            // /bin/zsh → "zsh", /usr/bin/fish → "fish", etc.
            return Path.of(shell).getFileName().toString();
        }
        // Windows: SHELL is not set; COMSPEC points to cmd or powershell
        String comspec = System.getenv("COMSPEC");
        if (comspec != null && !comspec.isBlank()) {
            String name = Path.of(comspec).getFileName().toString().toLowerCase();
            if (name.endsWith(".exe")) name = name.substring(0, name.length() - 4);
            return name; // "cmd" or "powershell"
        }
        return SystemInfo.isWindows ? "cmd" : "bash";
    }

    /**
     * Kiro's KAS rejects any token that is already within its 180000ms (180s) refresh buffer
     * ("Host refresh callback returned token already inside 180000ms refresh buffer"). We refresh
     * a little earlier than that so the token we hand back always has comfortably more than the
     * buffer left, avoiding a race where a token fresh at read time slips inside the buffer by the
     * time KAS validates it.
     */
    static final long REFRESH_BUFFER_MILLIS = 200_000L;

    /**
     * Supplies the OIDC token for {@code _kiro/auth/getAccessToken} callbacks.
     * Defaults to {@link #defaultTokenSupplier()} which reads and conditionally refreshes the
     * real SQLite DB. Package-private so tests in the same package can inject a controlled
     * supplier without subclassing (the class is {@code final}).
     */
    Callable<KiroTokenRecord> tokenSupplier = this::defaultTokenSupplier;

    private void handleGetAccessToken(JsonElement id) {
        try {
            KiroTokenRecord token = tokenSupplier.call();
            if (token == null) {
                LOG.warn("Kiro v3: _kiro/auth/getAccessToken — no token found in local DB; " +
                    "run 'kiro login' to authenticate");
                transport.sendError(id, -32000, "No Kiro access token found — run 'kiro login'");
                return;
            }
            // Guard: if the CLI refresh did not extend the token (e.g. `kiro-cli whoami` did not
            // actually rotate it), the token is still expired or within KAS's 180s refresh buffer.
            // Returning it anyway makes KAS reject the turn with the confusing "token already inside
            // 180000ms refresh buffer" error. Surface an actionable error instead of handing back a
            // token we know KAS will reject (no silent fallback that hides the real problem).
            if (!isTokenFresh(token.expiresAt(), Instant.now(), REFRESH_BUFFER_MILLIS)) {
                LOG.warn("Kiro v3: _kiro/auth/getAccessToken — token is still expired or within the "
                    + "refresh buffer after a CLI refresh attempt (expires " + token.expiresAt()
                    + "). Run 'kiro login' to re-authenticate.");
                transport.sendError(id, -32000,
                    "Kiro access token is expired and could not be refreshed automatically — "
                        + "run 'kiro login' to re-authenticate.");
                return;
            }
            JsonObject result = new JsonObject();
            result.addProperty("accessToken", token.accessToken());
            result.addProperty("expiresAt", token.expiresAt());
            if (token.profileArn() != null && !token.profileArn().isBlank()) {
                result.addProperty("profileArn", token.profileArn());
            } else {
                LOG.warn("Kiro v3: _kiro/auth/getAccessToken — no profileArn found in local DB; " +
                    "backend requests requiring a Q Developer profile will fail with " +
                    "'profileArn is required'. Run 'kiro login' to (re)select a profile.");
            }
            transport.sendResponse(id, result);
            LOG.debug("Kiro v3: _kiro/auth/getAccessToken — returned token (expires " + token.expiresAt()
                + ", profileArn " + (token.profileArn() != null ? "present" : "absent") + ")");
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            LOG.warn("Kiro v3: _kiro/auth/getAccessToken — failed to read token: " + e.getMessage(), e);
            transport.sendError(id, -32000, "Auth refresh callback failed: " + e.getMessage());
        }
    }

    /**
     * Reads the Kiro OIDC token, triggering a CLI refresh first if the cached token is expired
     * or within the refresh buffer. Returns the token after the optional refresh, or {@code null}
     * if no token exists in the local DB. Used as the default {@link #tokenSupplier}.
     */
    @Nullable
    private KiroTokenRecord defaultTokenSupplier() throws IOException, InterruptedException {
        KiroTokenRecord token = readKiroToken();
        // In ACP host-callback auth the CLI delegates token refresh to us. If the cached token
        // is expired or within Kiro's refresh buffer, returning it as-is makes KAS reject the
        // prompt with "Authentication token is invalid" and silently kills the turn (the
        // "Kiro loses the session mid-conversation" symptom). Ask the CLI to refresh its own
        // token first (see refreshKiroTokenViaCli), then re-read the DB.
        if (token != null && !isTokenFresh(token.expiresAt(), Instant.now(), REFRESH_BUFFER_MILLIS)) {
            LOG.info("Kiro v3: cached access token is expired or within the refresh buffer (expires "
                + token.expiresAt() + ") — asking the Kiro CLI to refresh before returning it");
            refreshKiroTokenViaCli(resolveKiroCliBinary());
            token = readKiroToken();
        }
        return token;
    }

    /**
     * Whether {@code expiresAt} (an ISO-8601 instant, e.g. {@code 2026-08-26T07:25:55.618833Z})
     * leaves more than {@code bufferMillis} of life relative to {@code now}. A {@code null}, blank,
     * or unparseable timestamp is treated as NOT fresh so the caller refreshes rather than handing
     * back a token Kiro will reject. Pure and side-effect free for unit testing.
     */
    static boolean isTokenFresh(@Nullable String expiresAt,
                                Instant now, long bufferMillis) {
        if (expiresAt == null || expiresAt.isBlank()) {
            return false;
        }
        try {
            Instant exp = Instant.parse(expiresAt.trim());
            return exp.toEpochMilli() - now.toEpochMilli() > bufferMillis;
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    /**
     * Triggers the Kiro CLI to refresh its own OIDC token by running an authenticated command
     * ({@code kiro-cli whoami}). Under ACP host-callback auth the running KAS process delegates
     * token refresh to us, but a separate standalone CLI invocation still exercises the CLI's own
     * auth middleware, which refreshes a stale token before making its backend call and rewrites
     * the shared SQLite DB. This keeps OIDC token refresh owned by the Kiro CLI (a bridge, not a
     * reimplementation of AWS SSO OIDC) — we then re-read the freshly written token.
     * <p>
     * Best-effort and synchronous: the reverse-RPC caller is already blocked waiting for our
     * response, so a short bounded wait is acceptable. Failures are logged and the caller falls
     * back to returning the stale token, which surfaces Kiro's own auth error rather than masking
     * the problem.
     *
     * @param bin the resolved {@code kiro-cli} executable path (see {@link #resolveKiroCliBinary()})
     */
    static void refreshKiroTokenViaCli(String bin) {
        Process proc;
        try {
            proc = new ProcessBuilder(bin, "whoami")
                .redirectErrorStream(true)
                .start();
        } catch (Exception e) {
            LOG.warn("Kiro v3: token refresh via CLI failed: " + e.getMessage());
            return;
        }
        try {
            if (!proc.waitFor(10, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                LOG.warn("Kiro v3: token refresh via '" + bin + " whoami' timed out after 10s");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            proc.destroyForcibly();
            LOG.warn("Kiro v3: token refresh via CLI interrupted");
        }
    }

    /**
     * Resolves the {@code kiro-cli} executable to invoke for an out-of-band token refresh.
     * <p>
     * Resolution order (most to least reliable):
     * <ol>
     *   <li>The absolute path the launcher already resolved for the running process
     *       ({@link #resolvedBinaryPath()}) — honours the user's custom binary path from
     *       settings and, crucially, works even when the IDE was GUI-launched and the shell
     *       {@code PATH} could not be captured.</li>
     *   <li>The same {@link AcpClientBinaryResolver} the launcher uses (custom path, then a
     *       {@code PATH} scan across the primary and alternate names).</li>
     *   <li>The bare name {@code "kiro-cli"} as a last resort (relies on {@code execvp}).</li>
     * </ol>
     * The previous implementation only did a {@code PATH} lookup via
     * {@link BinaryDetector#findBinaryPath},
     * which silently returned {@code null} whenever the login-shell environment capture failed
     * (e.g. GoLand 2026.2 launched from the Dock), producing the misleading
     * "access token is expired and could not be refreshed" error.
     */
    String resolveKiroCliBinary() {
        String launched = resolvedBinaryPath();
        if (launched != null && (launched.contains("/") || launched.contains("\\"))) {
            return launched;
        }

        String resolved = createKiroBinaryResolver().resolve();
        if (resolved != null && !resolved.isBlank()) {
            return tryResolveBareName(resolved);
        }

        LOG.warn("Kiro v3: could not resolve an absolute path for 'kiro-cli'; "
            + "falling back to bare name for token refresh");
        return KIRO_CLI;
    }

    /**
     * Creates the {@link AcpClientBinaryResolver} used by {@link #resolveKiroCliBinary()} for
     * the second-priority resolution step (after reusing the launcher-resolved path). Protected
     * so tests can override it to inject a resolver that does not require the IntelliJ Application
     * service to be running.
     */
    @NotNull
    protected AcpClientBinaryResolver createKiroBinaryResolver() {
        if (binaryResolverOverride != null) {
            return binaryResolverOverride;
        }
        AgentProfile profile = AgentProfileManager.getInstance().getProfile(agentId());
        String[] alternates = profile != null
            ? profile.getAlternateNames().toArray(new String[0])
            : new String[0];
        return new AcpClientBinaryResolver(agentId(), KIRO_CLI, alternates);
    }

    /**
     * Returns {@code null} if the DB or token row does not exist.
     */
    @Nullable
    static KiroTokenRecord readKiroToken() throws IOException, InterruptedException {
        Path dbPath = resolveKiroDbPath();
        if (!Files.exists(dbPath)) {
            return null;
        }
        // Use sqlite3 subprocess to avoid a JDBC dependency. The DB is small and
        // this is called at most once per auth refresh cycle.
        // Returns two tab-separated columns: access_token<TAB>expires_at
        ProcessBuilder pb = new ProcessBuilder(
            "sqlite3", dbPath.toString(),
            "SELECT json_extract(value,'$.access_token') || char(9) || " +
                "json_extract(value,'$.expires_at') " +
                "FROM auth_kv WHERE key='kirocli:odic:token';"
        );
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        String output;
        try (BufferedReader reader = new BufferedReader(
            new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            output = reader.lines().collect(Collectors.joining()).trim();
        }
        proc.waitFor(5, TimeUnit.SECONDS);
        if (output.isBlank()) return null;
        String[] parts = output.split("\t", 2);
        if (parts.length < 2 || parts[0].isBlank()) return null;
        return new KiroTokenRecord(parts[0], parts[1], readKiroProfileArn(dbPath));
    }

    /**
     * Reads the Q Developer profile ARN the Kiro CLI selected during {@code kiro login}.
     * <p>
     * v3 backend requests require a {@code profileArn} to identify the user's Q Developer
     * profile — without it the service returns {@code "profileArn is required for this request"}.
     * The CLI stores the selected profile in its {@code state} table under key
     * {@code api.codewhisperer.profile} as JSON ({@code {"arn":"arn:aws:codewhisperer:...",
     * "profile_name":"..."}}); we extract the {@code arn} field.
     * <p>
     * Returns {@code null} if the row is absent (e.g. Builder ID / free-tier accounts that
     * don't use a profile), in which case the callback omits {@code profileArn}.
     */
    @Nullable
    static String readKiroProfileArn(Path dbPath) throws IOException, InterruptedException {
        // The state table stores value as a BLOB, so CAST to TEXT before json_extract.
        ProcessBuilder pb = new ProcessBuilder(
            "sqlite3", dbPath.toString(),
            "SELECT json_extract(CAST(value AS TEXT),'$.arn') " +
                "FROM state WHERE key='api.codewhisperer.profile';"
        );
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        String output;
        try (BufferedReader reader = new BufferedReader(
            new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            output = reader.lines().collect(Collectors.joining()).trim();
        }
        proc.waitFor(5, TimeUnit.SECONDS);
        return output.isBlank() ? null : output;
    }

    /**
     * Returns the OS-appropriate path to the Kiro CLI SQLite database.
     * <ul>
     *   <li>macOS: {@code ~/Library/Application Support/kiro-cli/data.sqlite3}</li>
     *   <li>Linux: {@code ~/.local/share/kiro-cli/data.sqlite3}</li>
     *   <li>Windows: {@code %APPDATA%\kiro-cli\data.sqlite3}</li>
     * </ul>
     */
    static Path resolveKiroDbPath() {
        String home = SystemProperties.getUserHome();
        if (SystemInfo.isMac) {
            return Path.of(home, "Library", "Application Support", KIRO_CLI, KIRO_DB_FILE);
        } else if (SystemInfo.isWindows) {
            String appData = System.getenv("APPDATA");
            if (appData != null && !appData.isBlank()) {
                return Path.of(appData, KIRO_CLI, KIRO_DB_FILE);
            }
            return Path.of(home, "AppData", "Roaming", KIRO_CLI, KIRO_DB_FILE);
        } else {
            // Linux: XDG_DATA_HOME or ~/.local/share
            String xdgData = System.getenv("XDG_DATA_HOME");
            if (xdgData != null && !xdgData.isBlank()) {
                return Path.of(xdgData, KIRO_CLI, KIRO_DB_FILE);
            }
            return Path.of(home, ".local", "share", KIRO_CLI, KIRO_DB_FILE);
        }
    }

    private void handleKiroNotification(String method, JsonObject params) {
        switch (method) {
            case "_kiro.dev/commands/available" -> handleCommandsAvailable(params);
            case "_kiro.dev/mcp/oauth_request" -> handleMcpOAuthRequest(params);
            case "_kiro.dev/mcp/server_initialized" -> handleMcpServerInitialized(params);
            case "_kiro.dev/compaction/status" -> handleCompactionStatus(params);
            case "_kiro.dev/clear/status" -> handleClearStatus(params);
            case "_kiro.dev/metadata" -> { /* context usage telemetry — intentionally ignored */ }
            case "_session/terminate" -> handleSessionTerminate(params);
            default -> LOG.debug("Unhandled Kiro notification: " + method);
        }
    }

    private void handleCommandsAvailable(JsonObject params) {
        if (params != null && params.has(KEY_COMMANDS)) {
            List<NewSessionResponse.AvailableCommand> commands = parseCommandsAvailable(params);
            LOG.info("Kiro slash commands available: " + commands.size());
            updateCommands(commands);
        }
    }

    /**
     * Parses a Kiro {@code _kiro.dev/commands/available} notification payload into
     * {@link NewSessionResponse.AvailableCommand} records, preserving each command's
     * description so the prompt autocomplete can display it. Entries without a usable
     * {@code name} are skipped. Pure and side-effect free for unit testing.
     */
    static List<NewSessionResponse.AvailableCommand> parseCommandsAvailable(JsonObject params) {
        List<NewSessionResponse.AvailableCommand> result = new ArrayList<>();
        if (params == null || !params.has(KEY_COMMANDS)) {
            return result;
        }
        JsonArray commands = params.getAsJsonArray(KEY_COMMANDS);
        for (var el : commands) {
            NewSessionResponse.AvailableCommand command = parseCommand(el);
            if (command != null) result.add(command);
        }
        return result;
    }

    /** One command entry, or null when it is not an object or has no name. */
    private static @Nullable NewSessionResponse.AvailableCommand parseCommand(JsonElement el) {
        if (!el.isJsonObject()) return null;
        JsonObject cmd = el.getAsJsonObject();
        if (!cmd.has("name") || cmd.get("name").isJsonNull()) return null;
        String name = cmd.get("name").getAsString();
        if (name.isBlank()) return null;
        String description = cmd.has(KEY_DESCRIPTION) && !cmd.get(KEY_DESCRIPTION).isJsonNull()
            ? cmd.get(KEY_DESCRIPTION).getAsString()
            : "";
        return new NewSessionResponse.AvailableCommand(name, description, null);
    }

    public void executeSlashCommand(String command, Consumer<Boolean> callback) {
        JsonObject params = new JsonObject();
        params.addProperty("command", command);
        transport.sendRequest("_kiro.dev/commands/execute", params).thenAccept(response -> {
            boolean success = response != null && response.isJsonObject()
                && response.getAsJsonObject().has("success")
                && response.getAsJsonObject().get("success").getAsBoolean();
            callback.accept(success);
        });
    }

    private void handleMcpOAuthRequest(JsonObject params) {
        if (params != null && params.has("url")) {
            String oauthUrl = params.get("url").getAsString();
            LOG.info("MCP OAuth required: " + oauthUrl);
            // OAuth for MCP servers is not yet exposed via ACP — log and ignore for now.
        }
    }

    private void handleMcpServerInitialized(JsonObject params) {
        if (params != null && params.has("serverName")) {
            String serverName = params.get("serverName").getAsString();
            LOG.info("MCP server initialized: " + serverName);
        }
    }

    private void handleCompactionStatus(JsonObject params) {
        if (params != null && params.has(KEY_STATUS)) {
            String status = params.get(KEY_STATUS).getAsString();
            LOG.debug("Context compaction: " + status);
        }
    }

    private void handleClearStatus(JsonObject params) {
        if (params != null && params.has(KEY_STATUS)) {
            String status = params.get(KEY_STATUS).getAsString();
            LOG.debug("Clear session: " + status);
        }
    }

    private void handleSessionTerminate(JsonObject params) {
        if (params != null && params.has(KEY_SESSION_ID)) {
            String sessionId = params.get(KEY_SESSION_ID).getAsString();
            LOG.info("Subagent session terminated: " + sessionId);
        }
    }

    @Override
    public String displayName() {
        return "Kiro";
    }

    @Override
    public String agentId() {
        return "kiro";
    }

    @Override
    protected String resolveToolId(String protocolTitle) {
        return resolveToolIdStatic(protocolTitle);
    }

    /**
     * Maps a Kiro protocol title to the underlying MCP tool name.
     * Strips the {@code @agentbridge/} or {@code Running: @agentbridge/} prefix,
     * and maps human-readable Kiro titles to tool names.
     */
    static String resolveToolIdStatic(String protocolTitle) {
        if (protocolTitle.startsWith(KEY_AGENTBRIDGE)) {
            return protocolTitle.substring(KEY_AGENTBRIDGE.length());
        }
        String cleaned = protocolTitle.replaceFirst("^Running: @agentbridge/", "");
        return switch (cleaned) {
            case "Searching the web" -> "web_search";
            case "Fetching web content" -> "web_fetch";
            default -> cleaned;
        };
    }

    @Override
    protected boolean isMcpToolTitle(@NotNull String protocolTitle) {
        return isMcpToolTitleStatic(protocolTitle);
    }

    /**
     * Checks whether a Kiro protocol title refers to an agentbridge MCP tool.
     */
    static boolean isMcpToolTitleStatic(String protocolTitle) {
        return protocolTitle.startsWith("Running: " + KEY_AGENTBRIDGE)
            || protocolTitle.startsWith(KEY_AGENTBRIDGE);
    }

    @Override
    protected List<String> buildCommand(String cwd, int mcpPort) {
        AgentProfile profile = AgentProfileManager
            .getInstance().getProfile(AgentProfileManager.KIRO_PROFILE_ID);
        String engine = profile != null ? profile.getKiroAgentEngine() : "v2";
        List<String> cmd = new ArrayList<>(buildCommandStatic(engine));
        if (profile != null) {
            cmd.addAll(profile.parsedExtraCliArgs());
        }
        return cmd;
    }

    /**
     * Returns the Kiro CLI command for the given engine version.
     * <ul>
     *   <li><b>v2</b>: {@code kiro-cli acp --agent intellij-task --trust-all-tools}
     *       — agent and trust are both CLI flags.</li>
     *   <li><b>v3</b>: {@code kiro-cli acp --agent-engine v3}
     *       — neither {@code --agent} nor {@code --trust-all-tools} are supported as flags.
     *       Trust is set via {@code autopilot:true} in {@code session/new} params
     *       (see {@link #customizeNewSession}).
     *       Agent selection is sent as {@code session/set_mode} after session creation
     *       (see {@link #onSessionCreated}).</li>
     * </ul>
     */
    static List<String> buildCommandStatic(String engine) {
        if ("v3".equals(engine)) {
            // V3 does not support --agent or --trust-all-tools as CLI flags.
            // Trust is handled via "autopilot: true" in session/new (see customizeNewSession).
            // Agent selection is handled via session/set_mode after session/new (see onSessionCreated).
            return List.of(KIRO_CLI, "acp", "--agent-engine", "v3");
        }
        return List.of(KIRO_CLI, "acp", "--agent", "intellij-task", "--trust-all-tools");
    }

    /**
     * Builds the {@code intellij-task} agent definition written to {@code ~/.kiro/agents/}.
     * All AgentBridge MCP tools are referenced as {@code @agentbridge}, the server name alone,
     * which the agent format documents as all tools of a server. With {@code @agentbridge/*},
     * Kiro CLI 2.16 was reported to load none of the AgentBridge tools (#986).
     */
    static JsonObject buildAgentDefinitionStatic() {
        JsonObject agent = new JsonObject();
        agent.addProperty("name", "intellij-task");
        agent.addProperty(KEY_DESCRIPTION, "IDE-only agent");

        JsonArray tools = new JsonArray();
        tools.add(AGENTBRIDGE_ALL_TOOLS);
        tools.add("web_fetch");
        tools.add("web_search");
        agent.add("tools", tools);

        JsonArray allowedTools = new JsonArray();
        allowedTools.add(AGENTBRIDGE_ALL_TOOLS);
        agent.add("allowedTools", allowedTools);
        return agent;
    }

    @Override
    protected void beforeLaunch(String cwd, int mcpPort) throws IOException {
        Path kiroDir = Path.of(SystemProperties.getUserHome(), ".kiro", "agents");
        Files.createDirectories(kiroDir);
        Path agentPath = kiroDir.resolve("intellij-task.json");
        JsonObject agent = buildAgentDefinitionStatic();

        try (Writer writer = Files.newBufferedWriter(agentPath)) {
            gson.toJson(agent, writer);
            Logger.getInstance(KiroClient.class)
                .info("Kiro: wrote agent definition to " + agentPath + " to restrict built-in tools");
        }
    }

    @Override
    protected Map<String, String> buildEnvironment(int mcpPort, String cwd) {
        return buildEnvironmentStatic();
    }

    /**
     * Returns Kiro-specific environment variables.
     * {@code RUST_BACKTRACE=1} enables full stack traces on Rust panics.
     */
    static Map<String, String> buildEnvironmentStatic() {
        return Map.of("RUST_BACKTRACE", "1");
    }

    @Override
    protected void customizeNewSession(String cwd, int mcpPort, JsonObject params) {
        // Kiro requires mcpServers in session/new params (field is mandatory).
        //
        // Kiro 2.14.1 only loads @agentbridge tools when given an HTTP MCP server — it silently
        // ignores STDIO servers over ACP (never emits kiro.dev/mcp/server_initialized). The HTTP
        // entry must be shaped exactly (including a `headers` ARRAY — see
        // AcpClient.buildMcpHttpServerJson); a malformed entry makes Kiro exit cleanly on
        // session/new. (See issue #948.)
        //
        // Transport selection: v3 (KAS) always uses HTTP; v2 is version-gated.
        //
        // v2: older Kiro (e.g. 2.10.0) also advertises mcpCapabilities.http:true, but was only ever
        // observed with the earlier (headerless) HTTP payload, which crashed its ACP process on
        // session/new. Whether those versions accept the corrected payload was not verified, so we
        // conservatively require a known-good version (2.14.1+) before sending HTTP and fall back to
        // STDIO otherwise. STDIO leaves the session alive (just without @agentbridge tools), which
        // is no worse than the pre-fix behaviour on those versions — it avoids any risk of
        // regressing an older Kiro from "session works" to "session dies".
        //
        // v3: the Kiro Agent Server (KAS) reports NO agentInfo/version in its initialize response,
        // so kiroVersion() is null and the v2 version gate would wrongly fall back to STDIO. But v3
        // KAS only surfaces @agentbridge tools over HTTP — with STDIO the tools never reach the
        // model (verified: KAS connects to an injected HTTP MCP server, calls tools/list, and
        // reports _kiro/mcp/status status:"connected"; STDIO produces no tools). So for v3 we send
        // HTTP whenever KAS advertises mcpCapabilities.http, bypassing the version gate entirely.
        boolean useHttp = advertisesHttpMcp()
            && (isV3Engine() || supportsHttpMcp(kiroVersion()));
        JsonObject server;
        if (useHttp) {
            server = buildMcpHttpServer("agentbridge", mcpPort);
        } else {
            server = buildMcpStdioServer("agentbridge", mcpPort);
            if (server == null) {
                throw new IllegalStateException(
                    "Cannot configure Kiro MCP server — " + describeMcpStdioServerFailure());
            }
        }
        JsonArray servers = new JsonArray();
        servers.add(server);
        params.add("mcpServers", servers);

        // V3 does not support --trust-all-tools as a CLI flag.
        // Pass autopilot:true in session/new instead — equivalent to the IDE's "auto-approve all
        // tools" setting — so tool calls are never blocked waiting for TTY permission prompts.
        if (isV3Engine()) {
            params.addProperty("autopilot", true);
        }
    }

    /**
     * Whether the active Kiro profile is running the v3 agent engine. Agent (mode) selection is
     * only exposed and applied for v3, which drives it through {@code session/set_mode}; v2 pins
     * the agent via the {@code --agent} CLI flag and cannot switch without restarting.
     */
    private boolean isV3Engine() {
        AgentProfile profile = AgentProfileManager
            .getInstance().getProfile(AgentProfileManager.KIRO_PROFILE_ID);
        return profile != null && "v3".equals(profile.getKiroAgentEngine());
    }

    /**
     * On v3, Kiro exposes its agents as standard ACP session modes (e.g. {@code vibe}, {@code spec},
     * {@code plan}) parsed from {@code session/new} into {@link #getAvailableModes()}; surface them
     * as selectable agents. On v2 the agent is fixed at launch via {@code --agent}, so no runtime
     * selection is offered.
     */
    @Override
    public List<AbstractClient.AgentMode> getAvailableAgents() {
        return isV3Engine() ? getAvailableModes() : List.of();
    }

    /**
     * On v3 the default selected agent mirrors Kiro's own reported {@code currentModeId} (parsed
     * into {@link #getCurrentModeSlug()} — e.g. {@code vibe}), so the session menu highlights the
     * agent Kiro actually started with. On v2 agent selection is not exposed, so there is no
     * default agent slug.
     *
     * <p>Never returns a synthetic slug: sending an unknown mode to {@code session/set_mode} is
     * rejected by Kiro, and highlighting a non-existent entry is misleading. {@code intellij-task}
     * (the v2 {@code --agent} identity) is deliberately not used here — it is not one of the v3
     * modes Kiro advertises.</p>
     */
    @Override
    public @Nullable String defaultAgentSlug() {
        return isV3Engine() ? getCurrentModeSlug() : null;
    }

    /**
     * For v3, applies an explicit agent selection made before the session existed via
     * {@code session/set_mode} once the session is created. If no explicit selection was made (or
     * it already matches Kiro's current mode) nothing is sent — Kiro already starts in its own
     * {@code currentModeId}, so forcing a redundant switch is unnecessary.
     */
    @Override
    protected void onSessionCreated(String sessionId) {
        if (!isV3Engine()) {
            return;
        }
        String slug = getCurrentAgentSlug();
        if (isSelectableMode(slug) && !slug.equals(getCurrentModeSlug())) {
            applyKiroMode(sessionId, slug);
        }
    }

    /**
     * For v3, pushes an agent selection made while a session is live to Kiro via
     * {@code session/set_mode}. No-op on v2, when there is no active session (the selection is then
     * applied later by {@link #onSessionCreated}), or when the slug is not one of the modes Kiro
     * advertised (guards against sending an invalid mode that Kiro would reject).
     */
    @Override
    protected void onAgentSlugChanged(@Nullable String slug) {
        if (!isV3Engine() || !isSelectableMode(slug)) {
            return;
        }
        String sessionId = getActiveSessionId();
        if (sessionId != null && !sessionId.isBlank()) {
            applyKiroMode(sessionId, slug);
        }
    }

    /**
     * Whether {@code slug} is a non-blank mode that Kiro actually advertised in {@code session/new}.
     * Only advertised modes are valid arguments to {@code session/set_mode}.
     */
    private boolean isSelectableMode(@Nullable String slug) {
        if (slug == null || slug.isBlank()) {
            return false;
        }
        return getAvailableModes().stream().anyMatch(m -> slug.equals(m.slug()));
    }

    /**
     * Builds the {@code session/set_mode} request params for the given session and mode.
     * The Kiro (standard ACP) field name is {@code modeId}. Pure for unit testing.
     */
    static JsonObject buildSetModeParams(String sessionId, String modeId) {
        JsonObject params = new JsonObject();
        params.addProperty(KEY_SESSION_ID, sessionId);
        params.addProperty("modeId", modeId);
        return params;
    }

    private void applyKiroMode(String sessionId, String modeId) {
        transport.sendRequest("session/set_mode", buildSetModeParams(sessionId, modeId))
            .orTimeout(10, TimeUnit.SECONDS)
            .whenComplete((result, ex) -> {
                if (ex != null) {
                    LOG.warn("Kiro v3: session/set_mode failed for " + modeId + ": " + ex.getMessage());
                } else {
                    LOG.info("Kiro v3: session/set_mode " + modeId + " applied for session " + sessionId);
                }
            });
    }

    /**
     * Model selection routing. Kiro v3 has no {@code session/set_model} method — it returns
     * {@code -32601 "Method not found"} — and instead exposes models as a {@code model} session
     * config option. Route v3 model changes through {@code session/set_config_option} with that option's id
     * (via {@link #setConfigOption}). On v2, fall back to the standard {@code session/set_model}.
     */
    @Override
    protected void sendSetModel(String sessionId, String modelId) {
        if (isV3Engine()) {
            setConfigOption(sessionId, configOptionId(ConfigOptionLookup.MODEL), modelId);
        } else {
            super.sendSetModel(sessionId, modelId);
        }
    }

    /**
     * The Kiro CLI version reported in the ACP {@code initialize} response, or {@code null}
     * if the agent hasn't initialized yet or didn't report a version.
     */
    private @Nullable String kiroVersion() {
        var caps = getCapabilities();
        return caps != null && caps.agentInfo() != null ? caps.agentInfo().version() : null;
    }

    /**
     * The lowest Kiro CLI version verified to load an HTTP MCP server over ACP with the corrected
     * {@code session/new} payload (see {@link AcpClient#buildMcpHttpServerJson}). Older versions
     * advertise {@code mcpCapabilities.http:true} but were only ever exercised with the earlier
     * headerless payload, which crashed their ACP process; they were not re-verified with the fix,
     * so they conservatively fall back to the STDIO transport instead.
     */
    private static final int[] MIN_HTTP_MCP_VERSION = {2, 14, 1};

    /**
     * Whether the given Kiro CLI version string (e.g. {@code "2.14.1"}) is at least
     * {@link #MIN_HTTP_MCP_VERSION}. Unparseable or {@code null} versions return {@code false}
     * so we conservatively fall back to STDIO.
     */
    static boolean supportsHttpMcp(@Nullable String version) {
        int[] parsed = parseVersion(version);
        if (parsed == null) {
            return false;
        }
        for (int i = 0; i < MIN_HTTP_MCP_VERSION.length; i++) {
            int part = i < parsed.length ? parsed[i] : 0;
            if (part != MIN_HTTP_MCP_VERSION[i]) {
                return part > MIN_HTTP_MCP_VERSION[i];
            }
        }
        return true;
    }

    /**
     * Parses a dotted numeric version string into its {@code major.minor.patch} components.
     * Trailing pre-release/build suffixes (e.g. {@code "-beta"}, {@code "+build"}) on the last
     * numeric segment are ignored. Returns {@code null} if no leading numeric component is present.
     */
    static int @Nullable [] parseVersion(
        @Nullable String version) {
        if (version == null || version.isBlank()) {
            return null;
        }
        String[] segments = version.trim().split("\\.");
        int[] parts = new int[segments.length];
        for (int i = 0; i < segments.length; i++) {
            Matcher m = LEADING_DIGITS.matcher(segments[i]);
            if (!m.find()) {
                return i == 0 ? null : Arrays.copyOf(parts, i);
            }
            parts[i] = Integer.parseInt(m.group());
        }
        return parts;
    }

    private static final Pattern LEADING_DIGITS = Pattern.compile("^\\d+");

    @Override
    protected JsonObject parseToolCallArguments(@NotNull JsonObject update) {
        // Kiro sends args in "rawInput" (object) instead of "content" (array)
        return update.has(KEY_RAW_INPUT) && update.get(KEY_RAW_INPUT).isJsonObject()
            ? update.getAsJsonObject(KEY_RAW_INPUT)
            : null;
    }

    @Override
    protected SessionUpdate processUpdate(SessionUpdate update) {
        // Kiro sends thinking as agent_message_chunk with ContentBlock.Thinking blocks —
        // convert to agent_thought_chunk for proper UI rendering.
        update = convertThinkingToThought(update);
        if (update instanceof SessionUpdate.ToolCall tc) {
            // Kiro sends multiple tool_call updates for the same toolCallId:
            // 1. First with just title (e.g., "search_text") - NO rawInput
            // 2. Second with full details ("Running: @agentbridge/search_text" + rawInput)
            // We need the rawInput to compute the hash for MCP correlation, so skip the first one
            if (tc.arguments() == null || tc.arguments().isEmpty()) {
                return null;  // Skip - wait for the one with rawInput
            }
            return extractPurpose(tc);
        }
        return update;  // Pass through all other update types unchanged
    }

    /**
     * Converts an {@link SessionUpdate.AgentMessageChunk} containing {@link ContentBlock.Thinking}
     * blocks to an {@link SessionUpdate.AgentThoughtChunk} for proper UI rendering.
     * Returns the original update unchanged if no conversion is needed.
     */
    static SessionUpdate convertThinkingToThought(SessionUpdate update) {
        if (update instanceof SessionUpdate.AgentMessageChunk(List<ContentBlock> content, String messageId)) {
            boolean hasThinking = content.stream()
                .anyMatch(ContentBlock.Thinking.class::isInstance);
            if (hasThinking) {
                return new SessionUpdate.AgentThoughtChunk(content, messageId);
            }
        }
        return update;
    }

    /**
     * Returns {@code true} if {@code line} looks like a Rust panic header.
     *
     * <p>Rust 2018 format: {@code thread 'name' panicked at 'msg', file:line}</p>
     * <p>Rust 2021+ format: {@code thread 'name' panicked at file:line:col}</p>
     * <p>Crash-handler format: {@code The application panicked (crash handler installed)}</p>
     */
    private static boolean isPanicLine(@NotNull String line) {
        return line.contains("panicked at") || line.contains("The application panicked");
    }

    /**
     * Strips ANSI escape sequences (color codes, bold, etc.) from a string.
     * Kiro's Rust stderr output includes ANSI codes that would appear as garbled text in the UI.
     */
    static String stripAnsi(@NotNull String s) {
        return ANSI_ESCAPE.matcher(s).replaceAll("");
    }

    /**
     * When Kiro crashes (Rust panic), the process writes the panic message to stderr and the
     * transport stops. The generic "Transport stopped" message is unhelpful; this override
     * inspects the eagerly-captured panic line (or falls back to the rolling buffer) and surfaces
     * the actual panic reason to the UI.
     *
     * <p><b>Why eager capture:</b> With {@code RUST_BACKTRACE=1}, Kiro emits 50+ backtrace lines
     * after the panic header, evicting it from the 30-line rolling buffer before this method runs.
     * {@link #capturedPanicLine} stores the first panic line the moment it arrives so it is never
     * lost regardless of backtrace length.</p>
     */
    @Override
    protected @Nullable PromptResponse
    tryRecoverPromptException(Exception cause) {
        // Prefer the eagerly-captured panic line; fall back to a scan of the rolling buffer.
        String panicLine = capturedPanicLine;
        if (panicLine == null) {
            synchronized (recentStderr) {
                panicLine = recentStderr.stream()
                    .filter(l -> l.contains("panicked") || l.contains("Message:"))
                    .reduce((first, second) -> second) // keep last matching line
                    .map(l -> stripAnsi(l.trim()))
                    .orElse(null);
            }
        }
        if (panicLine == null) return null;
        // Throw an unchecked exception whose message surfaces in the UI via handlePromptError.
        throw new UncheckedIOException(
            new IOException("Kiro crashed: " + panicLine.trim(), cause));
    }

    private SessionUpdate.ToolCall extractPurpose(SessionUpdate.ToolCall tc) {
        String purpose = extractPurposeFromArgs(tc.arguments());
        if (purpose != null) {
            return new SessionUpdate.ToolCall(
                tc.toolCallId(), tc.title(), tc.acpName(), tc.kind(), tc.arguments(),
                tc.locations(), tc.agentType(), tc.subAgentDescription(),
                tc.subAgentPrompt(), purpose
            );
        }
        return tc;
    }

    /**
     * Extracts the {@code __tool_use_purpose} value from a JSON arguments string.
     * Uses index-based parsing to avoid a full JSON parse for every tool call.
     *
     * @param args raw tool arguments JSON string
     * @return the purpose string, or {@code null} if not found
     */
    @Nullable
    static String extractPurposeFromArgs(@Nullable String args) {
        if (args == null || !args.contains("__tool_use_purpose")) {
            return null;
        }
        int start = args.indexOf("\"__tool_use_purpose\"");
        if (start < 0) return null;
        int colonIdx = args.indexOf(':', start);
        if (colonIdx < 0) return null;
        int quoteStart = args.indexOf('"', colonIdx + 1);
        if (quoteStart < 0) return null;
        int quoteEnd = args.indexOf('"', quoteStart + 1);
        if (quoteEnd > quoteStart) {
            return args.substring(quoteStart + 1, quoteEnd);
        }
        return null;
    }
}
