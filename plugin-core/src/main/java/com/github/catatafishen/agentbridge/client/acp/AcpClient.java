package com.github.catatafishen.agentbridge.client.acp;

import com.github.catatafishen.agentbridge.acp.protocol.InitializeRequest;
import com.github.catatafishen.agentbridge.acp.protocol.InitializeResponse;
import com.github.catatafishen.agentbridge.acp.protocol.NewSessionResponse;
import com.github.catatafishen.agentbridge.acp.protocol.NewSessionResponseDeserializer;
import com.github.catatafishen.agentbridge.acp.protocol.PromptRequest;
import com.github.catatafishen.agentbridge.acp.protocol.SessionConfigOptionParser;
import com.github.catatafishen.agentbridge.bridge.AgentConfig;
import com.github.catatafishen.agentbridge.bridge.AuthMethod;
import com.github.catatafishen.agentbridge.bridge.McpStdioLaunch;
import com.github.catatafishen.agentbridge.bridge.PermissionPromptProvider;
import com.github.catatafishen.agentbridge.client.nested.NestedSessionPolicy;
import com.github.catatafishen.agentbridge.bridge.PermissionPromptQueue;
import com.github.catatafishen.agentbridge.bridge.SessionOption;
import com.github.catatafishen.agentbridge.client.AbstractClient;
import com.github.catatafishen.agentbridge.client.ClientPromptException;
import com.github.catatafishen.agentbridge.client.ClientSessionException;
import com.github.catatafishen.agentbridge.client.ClientStartException;
import com.github.catatafishen.agentbridge.client.MessageBreaks;
import com.github.catatafishen.agentbridge.client.SlashCommandInfo;
import com.github.catatafishen.agentbridge.client.acp.transport.JsonRpcErrorCodes;
import com.github.catatafishen.agentbridge.client.acp.transport.JsonRpcException;
import com.github.catatafishen.agentbridge.client.acp.transport.JsonRpcTransport;
import com.github.catatafishen.agentbridge.custommcp.CustomMcpRegistrar;
import com.github.catatafishen.agentbridge.custommcp.CustomMcpSettings;
import com.github.catatafishen.agentbridge.model.ContentBlock;
import com.github.catatafishen.agentbridge.model.ContentBlockSerializer;
import com.github.catatafishen.agentbridge.model.Model;
import com.github.catatafishen.agentbridge.model.PromptResponse;
import com.github.catatafishen.agentbridge.model.SessionUpdate;
import com.github.catatafishen.agentbridge.launch.HostEnvironment;
import com.github.catatafishen.agentbridge.launch.LaunchEnvironment;
import com.github.catatafishen.agentbridge.launch.LaunchEnvironments;
import com.github.catatafishen.agentbridge.launch.LaunchRequest;
import com.github.catatafishen.agentbridge.launch.McpUrls;
import com.github.catatafishen.agentbridge.services.ActiveAgentManager;
import com.github.catatafishen.agentbridge.psi.review.EditApprovalDiffTabs;
import com.github.catatafishen.agentbridge.psi.review.EditApprovalRequestParser;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.github.catatafishen.agentbridge.services.AgentProfileManager;
import com.github.catatafishen.agentbridge.services.InFlightMcpToolRegistry;
import com.github.catatafishen.agentbridge.services.McpServerControl;
import com.github.catatafishen.agentbridge.services.ToolCallTracker;
import com.github.catatafishen.agentbridge.session.SessionSwitchService;
import com.github.catatafishen.agentbridge.session.db.ConversationService;
import com.github.catatafishen.agentbridge.settings.AcpClientBinaryResolver;
import com.github.catatafishen.agentbridge.settings.BinaryDetector;
import com.github.catatafishen.agentbridge.settings.McpServerSettings;
import com.github.catatafishen.agentbridge.settings.PathSanitizer;
import com.github.catatafishen.agentbridge.settings.ShellEnvironment;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.ide.util.PropertiesComponent;
import com.intellij.notification.NotificationType;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.util.SystemProperties;
import com.intellij.util.concurrency.AppExecutorUtil;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.VisibleForTesting;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Abstract ACP protocol client.
 * <p>
 * Manages: process lifecycle, initialization, authentication, sessions, prompt streaming.
 * Agent-specific behavior is provided by abstract/overridable methods in subclasses.
 * Each concrete subclass IS the agent definition — no separate profile needed.
 *
 * @see <a href="https://agentclientprotocol.com">Agent Client Protocol</a>
 */
public abstract class AcpClient extends AbstractClient {

    private static final Logger LOG = Logger.getInstance(AcpClient.class);

    private static final long INITIALIZE_TIMEOUT_SECONDS = 90;
    private static final long INITIALIZE_POLL_MILLIS = 500;
    private static final int STDERR_TAIL_LINES = 10;
    private final java.util.Deque<String> recentStderr = new java.util.ArrayDeque<>();
    private static final long SESSION_TIMEOUT_SECONDS = 30;
    private static final long AUTH_TIMEOUT_SECONDS = 30;
    private static final long STOP_TIMEOUT_SECONDS = 5;

    private static final int PROTOCOL_VERSION = 1;
    private static final String CLIENT_NAME = "AgentBridge";
    private static final String CLIENT_TITLE = "AgentBridge for IntelliJ";
    private static final String CLIENT_VERSION = "2.0.0";
    private static final String KEY_SESSION_ID = "sessionId";
    private static final String KEY_UPDATE = "update";
    private static final String KEY_CONTENT = "content";
    private static final String KEY_ARGUMENTS = "arguments";
    private static final String KEY_OPTIONS = "options";
    private static final String KEY_CONFIG_OPTIONS = "configOptions";
    private static final String KEY_OPTION_ID = "optionId";
    private static final String KEY_OUTCOME = "outcome";
    private static final String KEY_TOOL_CALL_ID = "toolCallId";
    private static final String VALUE_SELECTED = "selected";
    private static final String VALUE_ALLOW_ONCE = "allow_once";
    private static final String VALUE_ALLOW_SESSION = "allow_session";
    private static final String VALUE_ALLOW_ALWAYS = "allow_always";
    private static final String VALUE_DENY_ONCE = "deny_once";
    private static final String VALUE_REJECT_ONCE = "reject_once";
    private static final String KEY_TOOL_CALL = "toolCall";
    private static final String ERR_PROMPT_FAILED_PREFIX = "Prompt failed for ";
    private static final String ERR_PROMPT_INTERRUPTED_PREFIX = "Prompt interrupted for ";
    /** How long a new prompt waits for the agent to end a stopped turn; a hung agent must not block the chat. */
    private static final Duration STOPPED_TURN_WAIT = Duration.ofSeconds(10);

    protected final Gson gson = new GsonBuilder()
        .registerTypeAdapter(NewSessionResponse.class, new NewSessionResponseDeserializer())
        .registerTypeHierarchyAdapter(ContentBlock.class, new ContentBlockSerializer())
        .create();
    protected final JsonRpcTransport transport;
    protected final Project project;
    private final AcpFileSystemHandler fsHandler;
    private final AcpTerminalHandler terminalHandler;
    /**
     * Backed by the application pool (holds no thread of its own), limited to one task at a time.
     */
    private final java.util.concurrent.Executor fsRequestExecutor =
        AppExecutorUtil.createBoundedApplicationPoolExecutor("AgentBridge ACP fs requests", 1);

    private @Nullable Process agentProcess;
    private @Nullable InitializeResponse capabilities;

    protected @Nullable String getCurrentSessionId() {
        return currentSessionId;
    }

    private @Nullable String launchCwd;

    /**
     * Where the agent process runs. Set at launch, before any hook that builds MCP config runs;
     * until then the agent is not running anywhere else, so MCP URLs point at this machine.
     */
    private final AtomicReference<LaunchEnvironment> launchEnvironment = new AtomicReference<>(HostEnvironment.INSTANCE);

    /**
     * The absolute binary path the most recent launch resolved via {@link #resolveCommand}
     * (honouring the user's custom path from settings). Subclasses that need to invoke the
     * same CLI out-of-band (e.g. Kiro's OIDC token refresh) should reuse this instead of
     * re-resolving through {@code PATH}, which can fail when the IDE was GUI-launched and
     * {@link ShellEnvironment} could not capture the login-shell {@code PATH}.
     */
    private @Nullable String resolvedBinaryPath;

    /**
     * Returns the absolute binary path resolved by the most recent {@link #launchProcess},
     * or {@code null} if the client has not been launched yet.
     */
    protected @Nullable String resolvedBinaryPath() {
        return resolvedBinaryPath;
    }

    /**
     * Tracks the resume session ID requested in the current launch cycle.
     * Set at the start of {@link #createSession}, used by {@link #loadSession},
     * {@link #enableInjectionFallback}, and subclass {@link #customizeNewSession} overrides
     * that embed the resume ID directly in the {@code session/new} request (e.g. Junie, Kiro).
     */
    protected @Nullable String requestedResumeId;
    private final List<Model> availableModels = new ArrayList<>();
    private final List<AbstractClient.AgentMode> availableModes = new ArrayList<>();
    private final List<String> availableCommandNames = new ArrayList<>();
    private final List<NewSessionResponse.AvailableCommand> availableCommandDetails = new ArrayList<>();
    private @Nullable String currentModeSlug = null;
    private @Nullable String currentModelId = null;
    private @Nullable String currentAgentSlug = null;
    /**
     * The mode and agent the user chose ({@link #setCurrentModeSlug}, {@link #setCurrentAgentSlug}),
     * or null for none. The current slugs also follow the agent once a session runs, since it may
     * change mode itself; every new or loaded session starts again from these (see
     * {@link #beginSessionModeSetup}), so the agent's change lasts only for its session.
     */
    private @Nullable String selectedModeSlug = null;
    private @Nullable String selectedAgentSlug = null;
    /**
     * False while a session is created or loaded, until its response has been processed and
     * {@link #onSessionCreated} is about to apply the mode or agent the user chose beforehand. Until
     * then a config-option update (one sent during {@code session/new}, or replayed by
     * {@code session/load}) must not replace that choice with the agent's starting mode; from then
     * on, including the echo of the choice being applied, the agent's reported mode is followed.
     */
    private volatile boolean sessionModeSettled = false;
    private final List<AbstractClient.AgentConfigOption> availableConfigOptions = new CopyOnWriteArrayList<>();
    private final AtomicReference<Consumer<SessionUpdate>> updateConsumer = new AtomicReference<>();

    /**
     * True after a turn has completed but ACP messages are still arriving (background sub-agent).
     * Cleared when the next turn starts or {@link #clearPostTurnState()} is called.
     */
    protected volatile boolean postTurnActive = false;

    /**
     * Callback registered by {@link com.github.catatafishen.agentbridge.ui.PromptOrchestrator}
     * before the turn starts. Held here so it survives the {@link #clearPostTurnState()} call
     * at turn-start (which clears the previous turn's state) and is transferred to
     * {@link #firstPostTurnCallback} in {@link #afterPromptComplete()}.
     */
    private final AtomicReference<Runnable> pendingPostTurnCallback = new AtomicReference<>();

    /**
     * One-shot callback fired the first time an ACP message arrives after the turn has ended.
     * Cleared after firing. Used to notify the UI that background work is in progress.
     */
    private final AtomicReference<Runnable> firstPostTurnCallback = new AtomicReference<>();

    /**
     * The next check of the post-turn window; see {@link #checkPostTurnWindow(long)}.
     */
    private final AtomicReference<ScheduledFuture<?>> postTurnCheckFuture = new AtomicReference<>();

    /**
     * Guards opening, checking and closing the post-turn window, so that a check scheduled for one
     * window can never close the next one.
     */
    private final Object postTurnLock = new Object();

    /** Incremented whenever a post-turn window opens or closes. Guarded by {@link #postTurnLock}. */
    private long postTurnGeneration;

    /**
     * {@link System#nanoTime()} of the last post-turn message that shows the agent is still working
     * ({@link #isBackgroundAgentActivity}). Unlike {@link #lastActivityNanos}, metadata updates do
     * not move it.
     */
    private volatile long lastPostTurnActivityNanos = System.nanoTime();

    /** Whether agent activity dropped after the post-turn window closed has been logged yet. */
    private final AtomicBoolean lateActivityDropLogged = new AtomicBoolean(false);

    /** Fired when the post-turn window closes because the agent went quiet; see {@link #setPostTurnQuietCallback}. */
    private final AtomicReference<@Nullable Runnable> postTurnQuietCallback = new AtomicReference<>();

    /**
     * Conversation history replayed by the agent during {@code session/load}.
     * Non-null and non-empty when the agent successfully restored a session with
     * history replay via {@code session/update} notifications.
     * Null when no session was loaded or the agent didn't replay any history.
     * The UI layer can use this to determine whether injection is needed.
     */
    private final AtomicReference<List<SessionUpdate>> loadedSessionHistory = new AtomicReference<>();
    /**
     * True while {@link #sendLoadSessionRequest} is replaying historical permission requests.
     * Replayed requests are acknowledged without prompting because they do not represent a new execution decision.
     */
    private volatile boolean restoringHistory = false;
    /**
     * Tracks pending {@code session/request_permission} requests and their user decisions.
     * Cancelling a turn atomically claims each request, responds with {@code cancelled}, and
     * releases the request handler if it is waiting for the permission UI.
     */
    private final java.util.concurrent.ConcurrentHashMap<String, PendingPermissionRequest> pendingPermissionRequests =
        new java.util.concurrent.ConcurrentHashMap<>();

    private static final class PendingPermissionRequest {
        private final JsonElement requestId;
        private CompletableFuture<JsonObject> decision;
        private boolean cancelled;
        /** The prompt id the UI knows this request by (empty until the prompt is shown). */
        private volatile String promptId = "";

        private PendingPermissionRequest(JsonElement requestId) {
            this.requestId = requestId;
        }

        /** The prompt id the UI layer uses for this request; empty when never shown. */
        private String promptId() {
            return promptId;
        }

        private synchronized CompletableFuture<JsonObject> createDecision() {
            if (decision != null) {
                throw new IllegalStateException("Permission decision already registered");
            }
            decision = new CompletableFuture<>();
            if (cancelled) {
                decision.complete(null);
            }
            return decision;
        }

        private synchronized void cancel() {
            cancelled = true;
            if (decision != null) {
                decision.complete(null);
            }
        }
    }

    private final AtomicReference<Consumer<PermissionPrompt>> permissionRequestListener = new AtomicReference<>();
    /**
     * Nanotime of the last {@code session/update} notification received; used for inactivity detection.
     */
    private volatile long lastActivityNanos = System.nanoTime();
    private final RunningPrompt runningPrompt = new RunningPrompt();

    private final MessageBreaks messageBreaks = new MessageBreaks();

    private final AcpMessageParser messageParser = new AcpMessageParser(
        new AcpMessageParser.Delegate() {
            @Override
            public String resolveToolId(String t) {
                return AcpClient.this.resolveToolId(t);
            }

            @Override
            public @Nullable String resolveAcpName(@NotNull String rawTitle, @Nullable String kind) {
                return AcpClient.this.resolveAcpName(rawTitle, kind);
            }

            @Override
            public @Nullable JsonObject parseToolCallArguments(@NotNull JsonObject p) {
                return AcpClient.this.parseToolCallArguments(p);
            }

            @Override
            public @Nullable String extractSubAgentType(@NotNull JsonObject p, @NotNull String t, @Nullable JsonObject a) {
                return AcpClient.this.extractSubAgentType(p, t, a);
            }
        },
        this::displayName
    );

    protected AcpClient(Project project) {
        this(project, new JsonRpcTransport());
    }

    /**
     * Test constructor allowing transport and handler injection.
     */
    AcpClient(Project project, JsonRpcTransport transport) {
        this(project, transport,
            project != null ? new AcpFileSystemHandler(project) : null,
            project != null ? new AcpTerminalHandler(project) : null);
    }

    /**
     * Full DI constructor for testing with all dependencies injectable.
     */
    AcpClient(Project project, JsonRpcTransport transport,
              AcpFileSystemHandler fsHandler, AcpTerminalHandler terminalHandler) {
        this.project = project;
        this.transport = transport;
        this.fsHandler = fsHandler;
        this.terminalHandler = terminalHandler;
    }

    // ═══════════════════════════════════════════════════
    // Final protocol methods — subclasses cannot override
    // ═══════════════════════════════════════════════════

    private static final int LOG_MAX_CHARS = 2000;

    static String truncateForLog(String s) {
        if (s == null || s.length() <= LOG_MAX_CHARS) return s;
        return s.substring(0, LOG_MAX_CHARS) + "... [truncated " + (s.length() - LOG_MAX_CHARS) + " chars]";
    }

    private void logAcpEvent(JsonRpcTransport.Direction direction, String event, Object data) {
        if (project == null || !McpServerSettings.getInstance(project).isDebugLoggingEnabled()) return;
        String arrow = direction == JsonRpcTransport.Direction.INCOMING ? "<<<" : ">>>";
        String msg = "[ACP] " + arrow;
        if (event != null && !event.isBlank()) {
            msg += " " + event + ":";
        }
        LOG.info(msg + " " + truncateForLog(String.valueOf(data)));
    }

    @Override
    public final void start() throws ClientStartException {
        try {
            LOG.info(displayName() + " starting...");
            int mcpPort = resolveMcpPort();
            LOG.info(displayName() + " launching process (MCP port: " + mcpPort + ")");
            synchronized (recentStderr) {
                recentStderr.clear();
            }
            agentProcess = launchProcess(mcpPort);
            LOG.info(displayName() + " process launched, starting transport");
            transport.start(agentProcess);
            transport.setDebugLogger((dir, msg) ->
                logAcpEvent(dir, null, msg));
            LOG.info(displayName() + " transport started, registering handlers");
            registerHandlers();
            LOG.info(displayName() + " handlers registered, initializing");
            initializeWithLogging();
            LOG.info(displayName() + " initialized, authenticating");
            authenticateWithLogging();
            LOG.info(displayName() + " authenticated, fetching models");
            eagerFetchModelsWithLogging();
            LOG.info(displayName() + " agent started successfully");
        } catch (Exception e) {
            LOG.error(displayName() + " startup failed at: " + getStartupStepFromException(e) + " — " + e.getMessage(), e);
            stop();
            throw new ClientStartException("Failed to start " + displayName(), e);
        }
    }

    private void initializeWithLogging() throws InterruptedException, ExecutionException, TimeoutException, IOException {
        try {
            capabilities = initialize();
        } catch (InterruptedException | ExecutionException | TimeoutException e) {
            LOG.warn(displayName() + " initialization failed: " + e.getMessage(), e);
            throw e;
        }
        verifyAgent(capabilities);
    }

    /**
     * Checks the agent's {@code initialize} reply before the session starts.
     *
     * @throws IOException to refuse the agent; the message is shown to the user
     */
    protected void verifyAgent(@NotNull InitializeResponse response) throws IOException {
        // Most agents need no check.
    }

    private void authenticateWithLogging() throws InterruptedException, ExecutionException, TimeoutException {
        try {
            authenticate();
        } catch (InterruptedException | ExecutionException | TimeoutException e) {
            LOG.warn(displayName() + " authentication failed: " + e.getMessage(), e);
            throw e;
        }
    }

    private void eagerFetchModelsWithLogging() {
        eagerFetchModels(); // any exception is already logged and rethrown by eagerFetchModels
    }

    String getStartupStepFromException(Exception e) {
        StackTraceElement[] stack = e.getStackTrace();
        if (stack.length > 0) {
            String method = stack[0].getMethodName();
            if (method.contains("launch")) return "process launch";
            if (method.contains("start")) return "transport start";
            if (method.contains("initialize")) return "initialization";
            if (method.contains("authenticate")) return "authentication";
            if (method.contains("fetchModels")) return "model fetch";
        }
        return "unknown step";
    }

    @Override
    public String checkAuthentication() {
        if (!isHealthy()) {
            return "Agent not started";
        }
        // If a session was already created for this process instance, auth was verified during
        // authenticate() in start(). Calling createSession() again would trigger session resumption
        // and show spurious "session resume not available" notifications from banner polling.
        if (currentSessionId != null) {
            return null;
        }
        // No session yet (eagerFetchModels() may have failed) — try creating one to surface
        // errors that only manifest on the first API call.
        try {
            String cwd = project.getBasePath();
            if (cwd == null) {
                cwd = SystemProperties.getUserHome();
            }
            createSession(cwd);
            return null; // Session created successfully
        } catch (ClientSessionException e) {
            // Return the exact error so callers can report it accurately.
            // Fall back through the cause chain and toString() in case getMessage() is null.
            String msg = e.getMessage();
            if (msg == null && e.getCause() != null) msg = e.getCause().getMessage();
            return msg != null ? msg : e.toString();
        }
    }

    @Override
    public AuthMethod getAuthMethod() {
        if (capabilities == null || capabilities.authMethods() == null || capabilities.authMethods().isEmpty()) {
            return null;
        }
        // Return the first auth method from capabilities
        var method = capabilities.authMethods().getFirst();
        LOG.info(displayName() + ": ACP authMethod = " + method + ", id=" + method.id() + ", name=" + method.name());
        var authMethod = new AuthMethod();
        authMethod.setId(method.id());
        authMethod.setName(method.name());
        authMethod.setDescription(method.description());
        return authMethod;
    }

    @Override
    public final void stop() {
        sendSessionCloseIfSupported();
        try {
            transport.stop();
        } catch (Exception e) {
            LOG.warn("Transport stop encountered an error; proceeding to kill process", e);
        } finally {
            destroyProcess();
            agentProcess = null;
            capabilities = null;
            currentSessionId = null;
            launchCwd = null;
            afterStop();
            availableModels.clear();
            availableModes.clear();
            availableCommandNames.clear();
            currentModeSlug = null;
            selectedModeSlug = null;
            agentReportedModeSlug = null;
            currentModelId = null;
            currentAgentSlug = null;
            selectedAgentSlug = null;
            availableConfigOptions.clear();
            pendingPermissionRequests.clear();
            terminalHandler.releaseAll();
            loadedSessionHistory.set(null);
            updateConsumer.set(null);
            // Release any in-flight MCP tools (e.g. prompt_user waiters) and mark their chips
            // as failed so users see a clear failure state instead of a spinner that never
            // resolves. See issue #749. The reason is intentionally neutral ("agent stopped")
            // because stop() is called for both user-initiated disconnects and unexpected exits;
            // we do not yet distinguish between the two here. If a future change adds an
            // unexpected-exit detection path, it can call cancelAll/stopAllInFlight directly
            // with a more specific reason before invoking stop().
            if (!isEphemeral() && project != null && !project.isDisposed()) {
                try {
                    InFlightMcpToolRegistry.getInstance(project).cancelAll("agent stopped");
                    ToolCallTracker.getInstance(project).stopAllInFlight("agent stopped");
                } catch (Exception e) {
                    LOG.warn("Failed to release in-flight tools on stop", e);
                }
            }
        }
    }

    /**
     * Called from {@link #stop()} once the agent process has been destroyed, so a subclass can
     * drop state that only describes that process (e.g. the port of a companion HTTP server).
     * Must not throw. Default: no-op.
     */
    protected void afterStop() {
        // no-op by default
    }

    /**
     * Sends {@code session/close} to the agent before stopping, if the agent advertised the
     * {@code sessionCapabilities.close} capability. Fire-and-forget — does not block the calling
     * thread (which may be the EDT via disconnectFromAgent).
     */
    private void sendSessionCloseIfSupported() {
        String sessionId = currentSessionId;
        if (sessionId == null) return;
        InitializeResponse caps = capabilities;
        if (caps == null
            || caps.agentCapabilities() == null
            || caps.agentCapabilities().sessionCapabilities() == null
            || !caps.agentCapabilities().sessionCapabilities().supportsClose()) {
            return;
        }
        JsonObject params = new JsonObject();
        params.addProperty(KEY_SESSION_ID, sessionId);
        String name = displayName();
        transport.sendRequest("session/close", params)
            .orTimeout(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .whenComplete((result, ex) -> {
                if (ex == null) {
                    LOG.info(name + ": session/close sent for " + sessionId);
                } else {
                    LOG.debug(name + ": session/close did not complete cleanly (process will be killed): " + ex.getMessage());
                }
            });
    }

    @Override
    public final boolean isConnected() {
        return transport.isAlive() && agentProcess != null && agentProcess.isAlive();
    }

    @Override
    public final String createSession(String cwd) throws ClientSessionException {
        // Reuse the existing session if we already have one for the same working directory.
        // eagerFetchModels() creates a session at startup — avoid a redundant second session/new.
        if (currentSessionId != null && cwd != null && cwd.equals(launchCwd)) {
            LOG.info(displayName() + ": reusing existing session " + currentSessionId);
            return currentSessionId;
        }
        try {
            // Snapshot the current session before it starts so the user can revert to it.
            tryBranchSessionAtStartup();
            beforeCreateSession();
            beginSessionModeSetup();
            requestedResumeId = loadResumeSessionId();

            String resumedSessionId = tryResumeRequestedSession(cwd);
            if (resumedSessionId != null) {
                return resumedSessionId;
            }

            // Standard session/new path — creates a fresh session.
            JsonObject params = buildNewSessionParams(cwd);

            CompletableFuture<JsonElement> future = transport.sendRequest("session/new", params);
            JsonElement result = future.get(SESSION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            logAcpEvent(JsonRpcTransport.Direction.INCOMING, "session/new response", result);

            NewSessionResponse response = gson.fromJson(result, NewSessionResponse.class);
            logModelList("session/new", response.models());

            currentSessionId = response.sessionId();
            processSessionResponse(response);

            markSessionModeSettled();
            onSessionCreated(currentSessionId);
            persistResumeSessionId(currentSessionId);
            return currentSessionId;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ClientSessionException("Session creation interrupted for " + displayName(), e);
        } catch (Exception e) {
            throw new ClientSessionException("Failed to create session for " + displayName(), e);
        }
    }

    /**
     * Resumes the requested session. When that fails, resumes a fresh copy of the conversation instead, so the agent
     * gets it as real messages; history injection into the next prompt is the last resort.
     */
    @Nullable
    private String tryResumeRequestedSession(String cwd) {
        // Per ACP spec, session/load resumes an existing session.
        // Subclasses may override loadSession() for agent-specific behavior
        // (e.g. CopilotClient throws because Copilot doesn't support it).
        if (requestedResumeId == null) {
            return null;
        }
        try {
            return resumeSession(cwd, requestedResumeId);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warn(displayName() + ": session/load interrupted for " + requestedResumeId
                + ", falling back to session/new");
            clearResumeAndEnableInjectionFallback();
            return null;
        } catch (Exception e) {
            LOG.warn(displayName() + ": session/load failed for " + requestedResumeId + ": " + e.getMessage());
        }
        String resumedCopy = tryResumeCopy(cwd);
        if (resumedCopy == null) {
            LOG.info(displayName() + ": falling back to session/new");
            clearResumeAndEnableInjectionFallback();
        }
        return resumedCopy;
    }

    private String resumeSession(String cwd, String sessionId)
        throws ClientSessionException, InterruptedException, ExecutionException, TimeoutException {
        String loaded = loadSession(cwd, sessionId);
        afterSessionResumed(sessionId);
        return loaded;
    }

    /**
     * Turns history injection off when the agent restored the conversation, and on as a safety net when it did not.
     * Package-private so tests can stub it without a live platform.
     */
    void afterSessionResumed(String sessionId) {
        if (loadedSessionHistory.get() != null) {
            // Agent replayed history — it has conversation context.
            // Disable injection in case it was left enabled from a prior failed load.
            ActiveAgentManager.setInjectConversationHistory(project, false);
        } else {
            // Agent loaded the session but didn't replay any history.
            // It may not have conversation context — inject as a safety net.
            LOG.info(displayName() + ": session loaded but no history replayed — enabling injection fallback");
            enableInjectionFallback(sessionId, supportsSessionResumption());
        }
    }

    /** Resumes a copy of the conversation exported now, or returns null when there is none or it fails too. */
    @Nullable
    private String tryResumeCopy(String cwd) {
        // An agent that resumes some other way (Junie: session/new) or not at all would fail on the copy as well.
        if (!supportsSessionResumption()) return null;
        String copyId = exportCopyForResume();
        if (copyId == null) return null;
        LOG.info(displayName() + ": resuming a copy of the conversation instead: " + copyId);
        try {
            return resumeSession(cwd, copyId);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warn(displayName() + ": resuming the copy " + copyId + " was interrupted");
        } catch (Exception e) {
            LOG.warn(displayName() + ": resuming the copy " + copyId + " failed: " + e.getMessage());
        }
        return null;
    }

    /**
     * Exports a copy of the current conversation in the agent's format and returns its session id, or null.
     * Package-private so tests can stub it without a live platform.
     */
    @Nullable
    String exportCopyForResume() {
        try {
            String profileId = ActiveAgentManager.getInstance(project).getActiveProfileId();
            return SessionSwitchService.getInstance(project).exportCopyNow(profileId);
        } catch (Exception e) {
            LOG.warn(displayName() + ": could not export a copy of the conversation", e);
            return null;
        }
    }

    private void clearResumeAndEnableInjectionFallback() {
        // Clear the stale ID so the next start doesn't retry the same dead session.
        // If session/new below succeeds, persistResumeSessionId() replaces this with the new ID.
        persistResumeSessionId(null);
        enableInjectionFallback(requestedResumeId, supportsSessionResumption());
    }

    private JsonObject buildNewSessionParams(String cwd) {
        int mcpPort = resolveMcpPort();
        JsonObject params = new JsonObject();
        params.addProperty("cwd", cwd);
        customizeNewSession(cwd, mcpPort, params);
        return params;
    }

    /**
     * Processes the models, modes, and config options from a session response.
     * Used by both {@code session/new} and {@code session/resume} paths.
     * The caller is responsible for setting {@code currentSessionId} before calling this.
     */
    private void processSessionResponse(NewSessionResponse response) {
        if (response.models() != null) {
            availableModels.clear();
            availableModels.addAll(response.models());
        }

        if (response.currentModelId() != null) {
            currentModelId = response.currentModelId();
        }

        if (response.modes() != null) {
            updateModes(response);
        }

        Optional.ofNullable(response.configOptions()).ifPresent(configOptions -> {
            extractModelsFromConfigOptions(configOptions, response);
            extractModesFromConfigOptions(configOptions, false);
            updateConfigOptions(response);
        });

        if (response.commands() != null) {
            updateCommands(response.commands());
        }
    }

    private void extractModelsFromConfigOptions(List<NewSessionResponse.SessionConfigOption> configOptions, NewSessionResponse response) {
        extractModelsFromConfigOptions(configOptions, response.currentModelId());
    }

    /**
     * Re-extracts the model list from a {@code model} session config option into
     * {@link #availableModels}, keeping the primary model list in sync with the config options.
     *
     * <p>Used by both the {@code session/new} path (with {@code currentModelIdOverride} taken from
     * the response's {@code currentModelId}) and the {@code config_option_update} notification path
     * (with a {@code null} override, so the option's {@code selectedValueId} becomes the current
     * model). Only acts when a {@code model} option with values is present, so partial notifications
     * that do not mention models never clobber the existing list.</p>
     *
     * <p>Keeping {@link #availableModels} populated is essential: {@link #listSessionOptions()}
     * derives {@code sessionModelIds} from it to suppress the {@code model} option from the session
     * options (gear) menu. If it were left empty while {@link #availableConfigOptions} still held the
     * {@code model} option, that option would leak into the gear menu and the primary model dropdown
     * would appear empty (Kiro v3 delivers models via a {@code config_option_update} notification
     * after {@code /session-clear}).</p>
     */
    private void extractModelsFromConfigOptions(
        List<NewSessionResponse.SessionConfigOption> configOptions, @Nullable String currentModelIdOverride) {
        ConfigOptionLookup.findSessionOption(configOptions, ConfigOptionLookup.MODEL).ifPresent(option -> {
            availableModels.clear();
            option.values().forEach(optionValue -> availableModels.add(new Model(optionValue.id(), optionValue.label(), null, null)));
            if (currentModelIdOverride == null && option.selectedValueId() != null) {
                currentModelId = option.selectedValueId();
            }
        });
    }

    /**
     * Re-extracts the mode list and current mode from the session-mode config option (category
     * {@code mode}, see {@link ConfigOptionLookup}).
     *
     * <p>While a session is being set up ({@code followAgent} false: a {@code session/new} or
     * {@code session/resume} response, or an update that arrives before it is processed), the
     * agent's value is adopted only when no mode is chosen yet, or the default is: a mode the
     * user chose before the session existed is applied afterwards by {@link #onSessionCreated}.
     * Once the session is set up ({@code followAgent} true: a {@code config_option_update} or a
     * {@code session/set_config_option} response), the value is the mode the session now runs,
     * which the agent may have changed itself (ACP allows it, e.g. leaving a planning mode), so
     * it is always adopted and {@link #onModeReportedByAgent} is told.</p>
     */
    private void extractModesFromConfigOptions(List<NewSessionResponse.SessionConfigOption> configOptions,
                                               boolean followAgent) {
        ConfigOptionLookup.findSessionOption(configOptions, ConfigOptionLookup.MODE).ifPresent(option -> {
            availableModes.clear();
            option.values().forEach(v -> availableModes.add(new AbstractClient.AgentMode(v.id(), v.label(), null)));
            String reported = option.selectedValueId();
            if (reported == null || reported.isBlank()) return;
            if (followAgent) {
                currentModeSlug = reported;
                onModeReportedByAgent(reported);
            } else if (currentModeSlug == null || currentModeSlug.equals(defaultModeSlug())) {
                // updateModes() may have set the default when currentModeId was absent.
                currentModeSlug = reported;
            }
        });
    }

    /**
     * Hook invoked when a config-option update reports the session's current mode, whether it
     * confirms the user's own switch or the agent changed mode by itself. Default is a no-op.
     * Clients that show the session mode as their agent selection (OpenCode v2) override it to
     * follow the agent, using {@link #adoptAgentSlug} so the change is not sent back.
     */
    protected void onModeReportedByAgent(@NotNull String modeSlug) {
        // no-op by default
    }

    /**
     * Starts session setup for mode tracking (see {@link #sessionModeSettled}): the session starts
     * from the mode and agent the user chose, not from a mode the agent switched to in an earlier
     * session.
     */
    final void beginSessionModeSetup() {
        sessionModeSettled = false;
        currentModeSlug = selectedModeSlug;
        currentAgentSlug = selectedAgentSlug;
    }

    /**
     * Ends session setup for mode tracking (see {@link #sessionModeSettled}): from now on the mode an
     * update reports is followed.
     */
    final void markSessionModeSettled() {
        sessionModeSettled = true;
    }

    /**
     * Logs model IDs received from a session response at INFO level.
     * Aids diagnosis of stale model list reports (ref: issue #416).
     */
    private void logModelList(String source, @Nullable List<Model> models) {
        if (models == null || models.isEmpty()) {
            LOG.info(displayName() + ": " + source + " returned 0 model(s)");
            return;
        }
        String ids = models.stream()
            .map(Model::id)
            .collect(java.util.stream.Collectors.joining(", "));
        LOG.info(displayName() + ": " + source + " returned " + models.size() + " model(s): [" + ids + "]");
    }

    static List<AbstractClient.AgentMode> mapModesStatic(@Nullable List<NewSessionResponse.AvailableMode> modes) {
        if (modes == null) return List.of();
        return modes.stream()
            .map(m -> new AbstractClient.AgentMode(m.slug(), m.name(), m.description()))
            .toList();
    }

    private void updateModes(NewSessionResponse response) {
        availableModes.clear();
        availableModes.addAll(mapModesStatic(response.modes()));
        agentReportedModeSlug = response.currentModeId();
        if (currentModeSlug == null) {
            String reportedMode = response.currentModeId();
            currentModeSlug = reportedMode != null ? reportedMode : defaultModeSlug();
        }
        if (currentAgentSlug == null) {
            currentAgentSlug = defaultAgentSlug();
        }
    }

    /**
     * The mode the agent itself reported as current in its last {@code session/new} response,
     * or null when it did not report one. Distinguishes the agent's own starting mode from a
     * user selection stored in {@code currentModeSlug}.
     */
    private @Nullable String agentReportedModeSlug = null;

    /**
     * Returns the mode the agent itself reported as current, or null. Lets subclasses avoid
     * sending a redundant {@code session/set_mode} that matches the mode the session already runs.
     */
    protected final @Nullable String getAgentReportedModeSlug() {
        return agentReportedModeSlug;
    }

    /**
     * Replaces the current slash command list with full command details (name + description).
     * Both the name list (for matching) and the detail list (for autocomplete descriptions)
     * are refreshed. Called by subclasses (e.g., {@link KiroClient}) that parse commands from
     * proprietary notifications and want descriptions surfaced in the prompt autocomplete.
     */
    protected void updateCommands(List<NewSessionResponse.AvailableCommand> commands) {
        List<String> names = new ArrayList<>();
        availableCommandDetails.clear();
        for (NewSessionResponse.AvailableCommand cmd : commands) {
            if (cmd.name() != null && !cmd.name().isBlank()) {
                names.add(cmd.name());
                availableCommandDetails.add(cmd);
            }
        }
        updateCommandNames(names);
    }

    /**
     * Replaces the current slash command list with the given names.
     * Names are normalized to include a leading '/' so they can be directly matched
     * against user input in the prompt editor.
     * Called by subclasses (e.g., KiroClient) that parse commands from proprietary notifications.
     */
    protected void updateCommandNames(List<String> names) {
        availableCommandNames.clear();
        for (String name : names) {
            availableCommandNames.add(name.startsWith("/") ? name : "/" + name);
        }
        LOG.info(displayName() + ": " + availableCommandNames.size() + " slash command(s) available");
    }

    static List<AbstractClient.AgentConfigOption> mapConfigOptionsStatic(
        @Nullable List<NewSessionResponse.SessionConfigOption> options) {
        if (options == null) return List.of();
        List<AbstractClient.AgentConfigOption> result = new ArrayList<>();
        for (NewSessionResponse.SessionConfigOption opt : options) {
            result.add(toAgentConfigOption(opt));
        }
        return result;
    }

    private static AbstractClient.AgentConfigOption toAgentConfigOption(NewSessionResponse.SessionConfigOption opt) {
        List<AbstractClient.AgentConfigOptionValue> vals = opt.values() == null ? List.of()
            : opt.values().stream()
            .map(v -> new AbstractClient.AgentConfigOptionValue(v.id(), v.label()))
            .toList();
        String optId = opt.id() != null ? opt.id() : "";
        String label = opt.label() != null ? opt.label() : optId;
        return new AbstractClient.AgentConfigOption(
            optId, label, opt.description(), vals, opt.selectedValueId(), opt.category());
    }

    private void updateConfigOptions(NewSessionResponse response) {
        availableConfigOptions.clear();
        availableConfigOptions.addAll(mapConfigOptionsStatic(response.configOptions()));
        LOG.debug(displayName() + ": session/new: " + availableConfigOptions.size() + " config option(s)");
    }

    /**
     * Updates available config options from a {@code config_option_update} notification.
     * <p>
     * If the notification provides a full list (multiple options or a single option with an id
     * that already exists), existing options with matching ids are replaced and any new ones
     * are appended. This preserves options that the notification did not mention.
     */
    private void updateConfigOptionsFromNotification(
        @NotNull List<NewSessionResponse.SessionConfigOption> incoming) {
        for (NewSessionResponse.SessionConfigOption opt : incoming) {
            AbstractClient.AgentConfigOption updated = toAgentConfigOption(opt);

            boolean replaced = false;
            for (int i = 0; i < availableConfigOptions.size(); i++) {
                if (availableConfigOptions.get(i).id().equals(updated.id())) {
                    availableConfigOptions.set(i, updated);
                    replaced = true;
                    break;
                }
            }
            if (!replaced) {
                availableConfigOptions.add(updated);
            }
        }
        LOG.debug(displayName() + ": config_option_update applied — "
            + availableConfigOptions.size() + " option(s) total");

        // Keep availableModels / availableModes in sync with the updated config options.
        // Some agents (e.g. Kiro v3) expose models and modes as session config options and push
        // updates via config_option_update notifications rather than in the session/new response —
        // notably after /session-clear. Without re-extracting here, availableModels would fall out
        // of sync with availableConfigOptions, causing the model option to leak into the session
        // options (gear) menu and the primary model dropdown to appear empty. Only model/mode
        // options with values trigger a re-extract, so unrelated partial updates are harmless.
        extractModelsFromConfigOptions(incoming, (String) null);
        extractModesFromConfigOptions(incoming, sessionModeSettled);
    }

    /**
     * Loads an existing session by ID, per the ACP {@code session/load} spec.
     * <p>
     * The default implementation checks the {@code loadSession} agent capability advertised
     * during initialization. If supported, sends a {@code session/load} JSON-RPC request.
     * Per the ACP spec, the agent replays conversation history via {@code session/update}
     * notifications and responds with {@code null}.
     * <p>
     * Subclasses may override this to:
     * <ul>
     *   <li>Use an agent-specific variant (e.g. OpenCode's {@code session/resume})</li>
     *   <li>Throw immediately if the agent is known not to support session loading
     *       (e.g. Copilot CLI)</li>
     * </ul>
     *
     * @return the loaded session ID (same as {@code sessionId} param)
     * @throws ClientSessionException if the agent does not support session loading
     * @throws Exception              if the RPC call fails
     * @see <a href="https://agentclientprotocol.com/protocol/session-setup">ACP Session Setup</a>
     */
    protected String loadSession(String cwd, String sessionId) throws ClientSessionException, InterruptedException, ExecutionException, TimeoutException {
        if (!supportsSessionResumption()) {
            throw new ClientSessionException(
                displayName() + " does not advertise loadSession capability");
        }
        return sendLoadSessionRequest("session/load", cwd, sessionId);
    }

    /**
     * Whether this agent supports session resumption via {@link #loadSession}.
     * <p>
     * Default: checks if the agent advertised the {@code loadSession} capability
     * during initialization. Subclasses can override to return {@code false}
     * for agents known not to support resumption even if the capability is
     * accidentally advertised, or to return {@code true} for agents that use
     * non-standard resumption methods.
     */
    protected boolean supportsSessionResumption() {
        return capabilities != null
            && capabilities.agentCapabilities() != null
            && Boolean.TRUE.equals(capabilities.agentCapabilities().loadSession());
    }

    /**
     * Returns the capabilities advertised by the agent during initialization, or {@code null} if not yet initialized.
     */
    @Nullable
    protected final InitializeResponse getCapabilities() {
        return capabilities;
    }

    /**
     * Sends a session load/resume RPC request and processes the response.
     * Handles all internal state management (currentSessionId, models, modes, etc.).
     * <p>
     * Per ACP spec, the agent may replay conversation history during {@code session/load}
     * via {@code session/update} notifications. This method buffers those notifications
     * into {@link #loadedSessionHistory} so the UI layer can determine whether the agent
     * successfully restored context.
     * <p>
     * Subclasses that override {@link #loadSession} should call this method with the
     * appropriate RPC method name (e.g. {@code "session/resume"} for OpenCode).
     *
     * @param method    the JSON-RPC method name (e.g. {@code "session/load"} or {@code "session/resume"})
     * @param cwd       working directory
     * @param sessionId session to load
     * @return the loaded session ID
     */
    protected final String sendLoadSessionRequest(String method, String cwd, String sessionId) throws InterruptedException, ExecutionException, TimeoutException {
        JsonObject params = new JsonObject();
        params.addProperty(KEY_SESSION_ID, sessionId);
        params.addProperty("cwd", cwd);
        int mcpPort = resolveMcpPort();
        customizeNewSession(cwd, mcpPort, params);

        // Buffer session/update notifications that arrive during session/load.
        // Per ACP spec, the agent replays conversation history via these notifications.
        List<SessionUpdate> loadBuffer = new ArrayList<>();
        updateConsumer.set(loadBuffer::add);
        restoringHistory = true;
        beginSessionModeSetup();
        LOG.info(displayName() + ": attempting " + method + " for " + sessionId);
        try {
            CompletableFuture<JsonElement> future = transport.sendRequest(method, params);
            JsonElement result = future.get(SESSION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            logAcpEvent(JsonRpcTransport.Direction.INCOMING, method + " response", result);

            // Per ACP spec, session/load response is null (history replayed via session/update).
            // Some agents (e.g. OpenCode's session/resume) return models/modes/configOptions.
            if (result != null && !result.isJsonNull()) {
                NewSessionResponse response = gson.fromJson(result, NewSessionResponse.class);
                processSessionResponse(response);
                logModelList(method, availableModels);
            }
        } finally {
            updateConsumer.set(null);
            restoringHistory = false;
        }

        loadedSessionHistory.set(loadBuffer.isEmpty() ? null : List.copyOf(loadBuffer));
        LOG.info(displayName() + ": loaded session " + sessionId + " via " + method
            + " (" + loadBuffer.size() + " history update(s) replayed)");

        currentSessionId = sessionId;
        markSessionModeSettled();
        onSessionCreated(sessionId);
        persistResumeSessionId(sessionId);
        return sessionId;
    }

    /**
     * Marks the session history as loaded internally by the agent, even though no
     * {@code session/update} notifications were replayed during {@code session/load}.
     * <p>
     * Some agents (e.g. OpenCode) restore conversation history from their own storage
     * and do not replay it via ACP notifications. Call this from {@link #loadSession}
     * after {@link #sendLoadSessionRequest} to prevent the injection fallback.
     */
    protected void markSessionHistoryLoadedInternally() {
        loadedSessionHistory.set(List.of());
    }

    /**
     * Returns {@code true} while {@link #sendLoadSessionRequest} is replaying historical
     * {@code session/update} notifications. Subclasses can use this to skip side-effects
     * (e.g. reprimand nudges) that should not fire for historical tool calls.
     */
    protected boolean isRestoringHistory() {
        return restoringHistory;
    }

    /**
     * Enables conversation history injection as a fallback when session loading fails.
     * Shows a notification to the user explaining the limitation if resumption was expected.
     *
     * @param requestedId the session ID that was requested for resumption
     * @param expected    whether resumption was expected to work for this agent
     */
    private void enableInjectionFallback(String requestedId, boolean expected) {
        if (!ActiveAgentManager.getInjectConversationHistory(project)) {
            ActiveAgentManager.setInjectConversationHistory(project, true);
        }

        if (!expected) {
            LOG.info(displayName() + ": session resume not supported — silently enabled injection fallback");
            return;
        }

        com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater(() ->
            com.github.catatafishen.agentbridge.psi.PlatformApiCompat.showNotification(
                project,
                displayName() + " session resume not available",
                "Session load was requested but " + displayName() + " could not resume session "
                    + requestedId + ". "
                    + "Conversation history injection has been enabled as a fallback — "
                    + "a compressed summary of the previous session will be prepended to "
                    + "your first prompt. You can configure this in "
                    + "Settings → AgentBridge → Chat History.",
                NotificationType.INFORMATION));
    }

    @Override
    public @Nullable List<SessionUpdate> getLoadedSessionHistory() {
        return loadedSessionHistory.get();
    }

    @Override
    public void dropCurrentSession() {
        super.dropCurrentSession();
        // Also clear the persisted resume ID so the next createSession() starts a fresh
        // session/new instead of re-resuming the now-corrupted session.
        persistResumeSessionId(null);
    }

    @Override
    public final void cancelSession(String sessionId) {
        // ACP spec: Client MUST respond to all pending session/request_permission
        // requests with the "cancelled" outcome before sending session/cancel.
        cancelPendingPermissionRequests();

        JsonObject params = new JsonObject();
        params.addProperty(KEY_SESSION_ID, sessionId);
        transport.sendNotification("session/cancel", params);
        // Do NOT clear currentSessionId here. Per ACP spec, session/cancel
        // cancels the *current turn*, not the session — the session remains
        // alive and the next prompt must reuse it so the agent keeps the
        // conversation context. Use dropCurrentSession() when you actually
        // want a fresh session.
    }

    // ── Session resumption helpers ───────────────────────────────────────────

    /**
     * Reads the resume session ID from settings. Returns {@code null} on failure or when unset.
     * Package-private so tests can stub it without a live platform.
     */
    @Nullable String loadResumeSessionId() {
        if (isEphemeral()) {
            return null;
        }
        try {
            ActiveAgentManager manager = ActiveAgentManager.getInstance(project);
            return manager.getSettings().getResumeSessionId();
        } catch (Exception e) {
            LOG.warn("Failed to load resume session ID", e);
            return null;
        }
    }

    private void persistResumeSessionId(@Nullable String sessionId) {
        if (isEphemeral()) {
            return;
        }
        try {
            ActiveAgentManager manager = ActiveAgentManager.getInstance(project);
            manager.getSettings().setResumeSessionId(sessionId);
            recordAgentSession(manager.getActiveProfileId(), sessionId);
        } catch (Exception e) {
            LOG.warn("Failed to persist resume session ID", e);
        }
    }

    /** Keeps the conversation's record of this agent's session in step with the resume id. */
    private void recordAgentSession(@NotNull String profileId, @Nullable String sessionId) {
        ConversationService conversations = ConversationService.getInstance(project);
        String conversationId = conversations.findCurrentSessionId(project.getBasePath());
        if (conversationId == null) return;
        if (sessionId == null) {
            conversations.agentSessions().forgetAsync(conversationId, profileId);
        } else {
            conversations.agentSessions().recordStartedAsync(conversationId, profileId, sessionId);
        }
    }

    /** Package-private, like the timeout below, so tests can stub it without a live platform. */
    int getTurnTimeoutSeconds() {
        return ActiveAgentManager.getInstance(project).getSharedTurnTimeoutSeconds();
    }

    int getInactivityTimeoutSeconds() {
        return ActiveAgentManager.getInstance(project).getSharedInactivityTimeoutSeconds();
    }

    @Override
    public final PromptResponse sendPrompt(PromptRequest request,
                                           Consumer<SessionUpdate> onUpdate) throws ClientPromptException {
        boolean previousTurnEnded = awaitStoppedTurnEnd(request.sessionId());
        try {
            long turnStartNanos = System.nanoTime();
            lastActivityNanos = turnStartNanos;
            // Reset post-turn state from the previous turn before starting a new one.
            clearPostTurnState();
            messageBreaks.clear();
            updateConsumer.set(onUpdate);
            PromptRequest effectiveRequest = beforeSendPrompt(request);
            JsonObject params = gson.toJsonTree(effectiveRequest).getAsJsonObject();
            LOG.debug(displayName() + ": sending session/prompt, sessionId=" + request.sessionId());
            CompletableFuture<JsonElement> future = transport.sendRequest("session/prompt", params);
            runningPrompt.started(request.sessionId(), future);
            JsonElement result = waitForPromptResult(future, turnStartNanos);
            PromptResponse response = gson.fromJson(result, PromptResponse.class);
            reportTurnUsage(response, onUpdate);
            return response;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ClientPromptException(ERR_PROMPT_INTERRUPTED_PREFIX + displayName(), e);
        } catch (Exception e) {
            // On timeout, cancel the remote session so the agent stops working
            if (e instanceof java.util.concurrent.TimeoutException && currentSessionId != null) {
                try {
                    cancelSession(currentSessionId);
                } catch (Exception cancelEx) {
                    LOG.warn(displayName() + ": failed to cancel session after timeout", cancelEx);
                }
            }
            PromptResponse recovery = tryRecoverPromptException(e);
            if (recovery != null) return recovery;
            throw promptFailure(e, previousTurnEnded);
        } finally {
            // The turn's last bubble is closed, so text the agent sends after it starts a bubble of its own.
            messageBreaks.clear();
            afterPromptComplete();
        }
    }

    private ClientPromptException promptFailure(Exception e, boolean previousTurnEnded) {
        String rootMsg = describePromptFailure(e, this::describePromptError);
        String msg = rootMsg != null
            ? ERR_PROMPT_FAILED_PREFIX + displayName() + ": " + rootMsg
            : ERR_PROMPT_FAILED_PREFIX + displayName();
        JsonRpcException rpcError = findJsonRpcError(e);
        Duration retryAfter = rpcError != null ? promptRetryAfter(rpcError) : null;
        // An agent still busy with a turn it was told to cancel cannot take prompts in that session.
        return new ClientPromptException(msg, e, previousTurnEnded && AcpPromptFailure.keepsSession(e),
            retryAfter != null ? Instant.now().plus(retryAfter) : null);
    }

    /**
     * A prompt sent right after Stop would reach the agent before it has ended the stopped turn, and OpenCode rejects
     * a second prompt while one is running.
     *
     * @return false when the agent has still not ended it
     */
    private boolean awaitStoppedTurnEnd(String sessionId) throws ClientPromptException {
        try {
            if (runningPrompt.awaitEnd(sessionId, STOPPED_TURN_WAIT)) return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ClientPromptException(ERR_PROMPT_INTERRUPTED_PREFIX + displayName(), e);
        }
        LOG.warn(displayName() + ": the previous prompt has not ended after " + STOPPED_TURN_WAIT.toSeconds()
            + " s; sending the next one anyway");
        return false;
    }

    /**
     * Passes on the token usage of a {@code session/prompt} answer, which ACP v1 defines (as unstable and optional)
     * as the usage of this turn. Its cost and context come from {@code usage_update}. The prompt has succeeded by
     * then, so a failure here is only logged.
     */
    static void reportTurnUsage(@Nullable PromptResponse response, @NotNull Consumer<SessionUpdate> onUpdate) {
        PromptResponse.TurnUsage usage = response != null ? response.usage() : null;
        if (usage == null || (usage.inputTokens() == null && usage.outputTokens() == null)) return;
        try {
            onUpdate.accept(new SessionUpdate.TurnUsage(
                tokenCount(usage.inputTokens()), tokenCount(usage.outputTokens()), usage.costUsd()));
        } catch (RuntimeException e) {
            LOG.warn("Could not report the token usage of a prompt answer", e);
        }
    }

    private static int tokenCount(@Nullable Long count) {
        return count != null ? Math.clamp(count, 0, Integer.MAX_VALUE) : 0;
    }

    /**
     * Hook called before sending a {@code session/prompt}. Subclasses may override to
     * augment the request (e.g. prepend corrective guidance). Default: returns unchanged.
     */
    protected PromptRequest beforeSendPrompt(PromptRequest request) {
        return request;
    }

    /**
     * Called in the finally block after {@code sendPrompt} completes (success or failure).
     * Enters post-turn mode: transfers the pending callback registered by
     * PromptOrchestrator into the active slot, keeps the consumer alive, and opens the post-turn
     * window. {@link PostTurnWindow} decides when it closes.
     */
    protected void afterPromptComplete() {
        synchronized (postTurnLock) {
            postTurnActive = true;
            lastPostTurnActivityNanos = System.nanoTime();
            lateActivityDropLogged.set(false);
            // Transfer the callback that survived clearPostTurnState() at turn-start.
            firstPostTurnCallback.set(pendingPostTurnCallback.getAndSet(null));
            schedulePostTurnCheck(++postTurnGeneration, PostTurnWindow.QUIET_NANOS);
        }
    }

    private void schedulePostTurnCheck(long generation, long delayNanos) {
        ScheduledFuture<?> next = AppExecutorUtil.getAppScheduledExecutorService()
            .schedule(() -> checkPostTurnWindow(generation), delayNanos, TimeUnit.NANOSECONDS);
        ScheduledFuture<?> previous = postTurnCheckFuture.getAndSet(next);
        if (previous != null) previous.cancel(false);
    }

    /**
     * Closes the post-turn window once the agent has been quiet long enough, otherwise checks
     * again later. AgentBridge tool calls count as activity, because a background sub-agent may
     * send nothing over ACP while it works (OpenCode); see {@link PostTurnWindow}.
     */
    private void checkPostTurnWindow(long generation) {
        if (!closePostTurnWindowIfQuiet(generation)) return;
        Runnable quietCallback = postTurnQuietCallback.get();
        if (quietCallback != null) quietCallback.run();
    }

    /**
     * Whether the agent has said that background work of its own is still running, such as a
     * sub-agent that has not finished. Keeps the post-turn window open however quiet the agent is.
     */
    protected boolean hasOpenBackgroundWork() {
        return false;
    }

    /** @return whether the window closed; the caller then notifies listeners outside the lock */
    private boolean closePostTurnWindowIfQuiet(long generation) {
        synchronized (postTurnLock) {
            if (!postTurnActive || generation != postTurnGeneration) return false;
            InFlightMcpToolRegistry tools = project == null || project.isDisposed()
                ? null : InFlightMcpToolRegistry.getInstance(project);
            long now = System.nanoTime();
            long delay = PostTurnWindow.nanosUntilNextCheck(
                now,
                lastPostTurnActivityNanos,
                tools != null ? tools.lastWorkerActivityNanos() : lastPostTurnActivityNanos,
                (tools != null && tools.hasRunningWorkers()) || hasOpenBackgroundWork(),
                PostTurnWindow.QUIET_NANOS);
            if (delay > 0) {
                schedulePostTurnCheck(generation, delay);
                return false;
            }
            LOG.info(displayName() + ": no agent message or tool call for "
                + TimeUnit.NANOSECONDS.toSeconds(PostTurnWindow.QUIET_NANOS)
                + " s after the turn ended; later messages are not shown");
            clearPostTurnState();
            return true;
        }
    }

    /**
     * Clears post-turn state immediately: stops routing post-turn messages, cancels the
     * auto-clear timer, and nulls the update consumer. Called when the user stops a
     * background agent, or at the start of the next turn.
     *
     * <p><b>Does NOT clear {@link #pendingPostTurnCallback}.</b> That field holds the
     * callback registered by PromptOrchestrator for the <em>current</em> turn's
     * post-turn notification. Clearing it here would break the callback when this method
     * is called at turn-start to wipe the <em>previous</em> turn's state.
     */
    @Override
    public void clearPostTurnState() {
        synchronized (postTurnLock) {
            postTurnGeneration++;
            postTurnActive = false;
            firstPostTurnCallback.set(null);
            ScheduledFuture<?> f = postTurnCheckFuture.getAndSet(null);
            if (f != null) {
                f.cancel(false);
            }
            updateConsumer.set(null);
        }
    }

    @Override
    public void setFirstPostTurnCallback(@Nullable Runnable callback) {
        pendingPostTurnCallback.set(callback);
    }

    @Override
    public void setPostTurnQuietCallback(@Nullable Runnable callback) {
        postTurnQuietCallback.set(callback);
    }

    /**
     * Called when {@code sendPrompt} catches an exception.
     * Override to return a synthetic {@link PromptResponse} if the failure is recoverable
     * (e.g. a known agent-side deserialization bug where streaming updates already rendered
     * the response). Returning {@code null} causes the default exception to be thrown.
     */
    protected @Nullable PromptResponse tryRecoverPromptException(Exception cause) {
        return null;
    }

    /**
     * Describes a {@code session/prompt} error response for the user. Override for an agent whose error
     * {@code data} has a known shape; {@code null} keeps the agent's message followed by the raw {@code data}.
     */
    protected @Nullable String describePromptError(@NotNull JsonRpcException error) {
        return null;
    }

    /**
     * How long the agent asks to wait before the next prompt, read from a {@code session/prompt} error. Override
     * for an agent whose error {@code data} carries it; {@code null} means unknown.
     */
    protected @Nullable Duration promptRetryAfter(@NotNull JsonRpcException error) {
        return null;
    }

    /**
     * Describes the first {@link JsonRpcException} in the cause chain with {@code describe}, or falls back to
     * {@link #extractRootCauseMessage}.
     */
    static @Nullable String describePromptFailure(@NotNull Throwable e,
                                                  @NotNull Function<JsonRpcException, String> describe) {
        JsonRpcException rpcError = findJsonRpcError(e);
        String described = rpcError != null ? describe.apply(rpcError) : null;
        return described != null ? described : extractRootCauseMessage(e);
    }

    /** The first {@link JsonRpcException} in the cause chain of {@code e}, or {@code null}. */
    static @Nullable JsonRpcException findJsonRpcError(@NotNull Throwable e) {
        Throwable current = e;
        while (current != null && !(current instanceof JsonRpcException)) {
            current = current.getCause();
        }
        return (JsonRpcException) current;
    }

    /**
     * Walks the cause chain of an exception and returns the most descriptive non-null message.
     * Unwraps {@link java.util.concurrent.ExecutionException} wrappers and strips unhelpful
     * outer messages like "Prompt failed for ..." so the user sees the real reason.
     */
    @Nullable
    static String extractRootCauseMessage(Throwable e) {
        Throwable current = e;
        String bestMsg = null;
        while (current != null) {
            String msg = current.getMessage();
            if (msg != null && !msg.isBlank()
                && !msg.startsWith(ERR_PROMPT_FAILED_PREFIX)
                && !msg.startsWith(ERR_PROMPT_INTERRUPTED_PREFIX)) {
                bestMsg = msg;
            }
            current = current.getCause();
        }
        return bestMsg;
    }

    /**
     * Waits for the {@code session/prompt} response using an inactivity-based deadline.
     * <p>
     * Rather than a hard wall-clock timeout from the time the request was sent (which
     * would prematurely kill legitimately long agentic turns), this method polls in short
     * intervals and only times out when no {@code session/update} notification has arrived
     * for the configured inactivity timeout seconds. As long as the agent keeps streaming
     * chunks — even during a multi-tool, multi-minute turn — the deadline keeps resetting.
     */
    private JsonElement waitForPromptResult(CompletableFuture<JsonElement> future, long turnStartNanos)
        throws InterruptedException, java.util.concurrent.ExecutionException,
        java.util.concurrent.TimeoutException {
        long pollMs = 5_000L;
        long turnDeadlineNanos = turnStartNanos + TimeUnit.SECONDS.toNanos(getTurnTimeoutSeconds());
        long inactivityLimitNanos = TimeUnit.SECONDS.toNanos(getInactivityTimeoutSeconds());
        while (true) {
            long now = System.nanoTime();
            long lastActivity = lastActivityNanos;
            long inactivityDeadlineNanos = lastActivity + inactivityLimitNanos;
            long remainingNanos = Math.min(turnDeadlineNanos, inactivityDeadlineNanos) - now;
            if (remainingNanos <= 0) {
                if (turnDeadlineNanos <= inactivityDeadlineNanos) {
                    long elapsedSec = TimeUnit.NANOSECONDS.toSeconds(now - turnStartNanos);
                    LOG.warn(displayName() + ": turn timeout after " + elapsedSec + "s");
                    throw new java.util.concurrent.TimeoutException(
                        "Agent turn timed out after " + elapsedSec + "s"
                    );
                }
                long silenceSec = TimeUnit.NANOSECONDS.toSeconds(now - lastActivity);
                LOG.warn(displayName() + ": inactivity timeout after " + silenceSec + "s of silence");
                throw new java.util.concurrent.TimeoutException(
                    "Agent inactive for " + silenceSec + "s (no session/update received)"
                );
            }
            long waitMillis = Math.clamp(TimeUnit.NANOSECONDS.toMillis(remainingNanos), 1L, pollMs);
            try {
                return future.get(waitMillis, TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.TimeoutException e) {
                if (future.isDone()) {
                    return future.get();
                }
            }
        }
    }

    /**
     * Called at the very start of {@code createSession}, before the {@code session/new} RPC.
     * Override to perform per-session setup, e.g. restarting a poisoned process.
     *
     * @throws ClientStartException if an override restarts the agent process and the restart fails
     */
    protected void beforeCreateSession() throws ClientStartException {
        CustomMcpSettings.getInstance(project).resetCurrentStatesToDefault();
        CustomMcpRegistrar.getInstance(project).syncRegistrations();
    }

    /**
     * Snapshots the current session before a new one starts, if the setting is enabled.
     * Failures are logged and swallowed — a missing snapshot must never abort session creation.
     * Package-private so the branch guard can be exercised in unit tests without a live platform.
     */
    void tryBranchSessionAtStartup() {
        if (isEphemeral()) {
            return;
        }
        try {
            if (ActiveAgentManager.getInstance(project).isBranchSessionAtStartup()) {
                branchCurrentSession();
            }
        } catch (Exception e) {
            LOG.warn("Branch-at-startup check failed — continuing without snapshot", e);
        }
    }

    private void branchCurrentSession() {
        try {
            ConversationService.getInstance(project).branchCurrentSession();
        } catch (Exception e) {
            LOG.warn("Failed to branch session at startup — continuing without snapshot", e);
        }
    }

    @Override
    public final List<Model> getAvailableModels() {
        // Return a defensive snapshot, NOT a live unmodifiableList view.
        // The ACP agent process can be restarted (e.g. on profile switch, crash recovery,
        // or explicit reconnect). When that happens ActiveAgentManager.start() creates a
        // brand-new client and the old client's availableModels list is cleared. A live
        // view stored elsewhere in the UI (e.g. ModelSelectorService.loadedModels) would
        // then become permanently empty, hiding the model-dropdown until the user manually
        // reconnects.
        return List.copyOf(availableModels);
    }

    @Override
    public final @Nullable String getCurrentModelId() {
        return currentModelId;
    }

    @Override
    public final List<AbstractClient.AgentMode> getAvailableModes() {
        // Defensive snapshot — see getAvailableModels() for rationale.
        return List.copyOf(availableModes);
    }

    @Override
    public final List<String> getAvailableCommands() {
        // Defensive snapshot — see getAvailableModels() for rationale.
        return List.copyOf(availableCommandNames);
    }

    @Override
    public List<SlashCommandInfo> getAvailableCommandDetails() {
        List<SlashCommandInfo> result = new ArrayList<>();
        for (NewSessionResponse.AvailableCommand cmd : availableCommandDetails) {
            String name = cmd.name();
            if (name == null || name.isBlank()) continue;
            if (!name.startsWith("/")) name = "/" + name;
            String desc = cmd.description();
            result.add(new SlashCommandInfo(name, desc != null ? desc : ""));
        }
        return result;
    }

    @Override
    public final @Nullable String getCurrentModeSlug() {
        return currentModeSlug != null ? currentModeSlug : defaultModeSlug();
    }

    @Override
    public final void setCurrentModeSlug(@Nullable String slug) {
        selectedModeSlug = slug;
        currentModeSlug = slug;
        onModeSlugChanged(slug);
    }

    /**
     * Hook invoked after the current mode slug changes. Default is a no-op. Subclasses whose
     * agent applies mode changes to a live session (e.g. Hermes via {@code session/set_mode})
     * override this to push the change to the running agent process. {@code #setCurrentModeSlug}
     * is {@code final}, so this hook is the extension point for reacting to selection changes.
     * Not invoked when the slug is initialized from a {@code session/new} response or follows a
     * config-option update (both set the field directly), only on explicit user selection.
     */
    protected void onModeSlugChanged(@Nullable String slug) {
        // no-op by default
    }

    @Override
    public final @Nullable String getCurrentAgentSlug() {
        return currentAgentSlug != null ? currentAgentSlug : defaultAgentSlug();
    }

    @Override
    public final void setCurrentAgentSlug(@Nullable String slug) {
        selectedAgentSlug = slug;
        currentAgentSlug = slug;
        onAgentSlugChanged(slug);
    }

    /**
     * Records the agent slug the agent itself reports, without calling {@link #onAgentSlugChanged}:
     * that hook pushes a user's selection to the agent, and echoing the agent's own state back
     * would send a redundant request for every update. The user's choice is kept for the next
     * session.
     */
    protected final void adoptAgentSlug(@NotNull String slug) {
        currentAgentSlug = slug;
    }

    /**
     * The advertised config option playing the role {@code category} (e.g.
     * {@link ConfigOptionLookup#MODE}), matched by category and then by id.
     */
    protected final Optional<AbstractClient.AgentConfigOption> findConfigOption(@NotNull String category) {
        return ConfigOptionLookup.findAgentOption(getAvailableConfigOptions(), category);
    }

    /**
     * The {@code configId} to send in {@code session/set_config_option} for the option playing
     * the role {@code category}. The agent chooses option ids, so this is the advertised option's
     * id. Before the agent has advertised one, it is the category name itself, which is the id
     * every agent seen so far uses; that guess is logged, and the agent rejects it if it is wrong.
     */
    protected final @NotNull String configOptionId(@NotNull String category) {
        return findConfigOption(category).map(AbstractClient.AgentConfigOption::id).orElseGet(() -> {
            LOG.warn(displayName() + ": no '" + category + "' config option advertised yet; sending configId '"
                + category + "'");
            return category;
        });
    }

    /**
     * Hook invoked after the current agent slug changes. Default is a no-op. Subclasses whose
     * agent selection must be applied to a live session (e.g. Kiro v3 via {@code session/set_mode})
     * override this to push the change to the running agent process. {@code setCurrentAgentSlug}
     * is {@code final}, so this hook is the extension point for reacting to selection changes.
     */
    protected void onAgentSlugChanged(@Nullable String slug) {
        // no-op by default
    }

    @Override
    public final List<AbstractClient.AgentConfigOption> getAvailableConfigOptions() {
        // Defensive snapshot — see getAvailableModels() for rationale.
        return List.copyOf(availableConfigOptions);
    }

    /**
     * Bridges ACP config options (from session/new) to the {@link SessionOption} type used by
     * the UI toolbar dropdowns. Called by the toolbar on every repaint — returns the live list.
     *
     * <p>Config options whose values are a subset of the available model list are suppressed when
     * the session already provided a proper {@code models} array. Such options are a fallback
     * for clients that don't advertise models at session start; exposing them alongside the
     * primary model selector would render a duplicate model dropdown.</p>
     *
     * <p>Config options whose values are a subset of the available agent slugs are similarly
     * suppressed when the client already exposes agent selection through its own
     * {@code getAvailableAgents()} list (e.g. Copilot CLI advertising the agent definition files
     * it was given as a config option).</p>
     *
     * <p>Options covered by the mode list stay, so an agent's custom modes remain selectable.</p>
     *
     * <p>An option that plays the {@code thought_level} role (reasoning effort) is marked as depending on the
     * model, so the user's pick is saved per model.</p>
     */
    static List<SessionOption> filterSessionOptionsStatic(
        @NotNull List<AbstractClient.AgentConfigOption> configOptions,
        @NotNull Set<String> sessionModelIds,
        @NotNull Set<String> agentSlugs) {
        return configOptions.stream()
            .filter(opt -> {
                Set<String> optValueIds = opt.values().stream()
                    .map(AbstractClient.AgentConfigOptionValue::id)
                    .collect(Collectors.toSet());
                // Suppress if values are covered by the model list (avoids duplicate model dropdown)
                // Suppress if values are covered by the agent list (avoids duplicate agent dropdown)
                return (sessionModelIds.isEmpty() || !sessionModelIds.containsAll(optValueIds))
                    && (agentSlugs.isEmpty() || !agentSlugs.containsAll(optValueIds));
            })
            .map(opt -> {
                List<String> valueIds = opt.values().stream()
                    .map(AbstractClient.AgentConfigOptionValue::id)
                    .toList();
                Map<String, String> labels = opt.values().stream()
                    .collect(Collectors.toMap(
                        AbstractClient.AgentConfigOptionValue::id,
                        AbstractClient.AgentConfigOptionValue::label,
                        (a, b) -> a,
                        LinkedHashMap::new));
                return new SessionOption(opt.id(), opt.label(), valueIds, labels, opt.selectedValueId(),
                    ConfigOptionLookup.plays(opt, ConfigOptionLookup.THOUGHT_LEVEL));
            })
            .toList();
    }

    @Override
    @NotNull
    public final List<SessionOption> listSessionOptions() {
        Set<String> sessionModelIds = availableModels.isEmpty()
            ? Collections.emptySet()
            : availableModels.stream().map(Model::id).collect(Collectors.toSet());
        List<AgentMode> agents = getAvailableAgents();
        Set<String> agentSlugs = agents.isEmpty()
            ? Collections.emptySet()
            : agents.stream().map(AgentMode::slug).collect(Collectors.toSet());
        List<SessionOption> acpOptions = filterSessionOptionsStatic(availableConfigOptions, sessionModelIds, agentSlugs);
        List<SessionOption> localOptions = localSessionOptions();
        if (localOptions.isEmpty()) {
            return acpOptions;
        }
        List<SessionOption> all = new ArrayList<>(acpOptions);
        all.addAll(localOptions);
        return List.copyOf(all);
    }

    /**
     * Session options handled entirely by the plugin, not sent to the agent. Appended after the
     * options the agent advertises. Default: none.
     */
    @NotNull
    protected List<SessionOption> localSessionOptions() {
        return List.of();
    }

    /**
     * Applies a plugin-local session option (see {@link #localSessionOptions}).
     *
     * @param key   the option's key, as listed by {@link #localSessionOptions}
     * @param value the selected value's id
     * @return {@code true} if the key was handled locally and must not be sent to the agent
     */
    protected boolean applyLocalSessionOption(@NotNull String key, @NotNull String value) {
        return false;
    }

    /**
     * Delegates to {@link #setConfigOption} so the ACP server is notified, unless the option is
     * plugin-local.
     */
    @Override
    public final void setSessionOption(@NotNull String sessionId, @NotNull String key, @NotNull String value) {
        if (applyLocalSessionOption(key, value)) {
            return;
        }
        setConfigOption(sessionId, key, value);
    }

    @Override
    public final void setConfigOption(@NotNull String sessionId, @NotNull String configId, @NotNull String valueId) {
        JsonObject params = new JsonObject();
        params.addProperty(KEY_SESSION_ID, sessionId);
        params.addProperty("configId", configId);
        params.addProperty("value", valueId);
        CompletableFuture<JsonElement> future = transport.sendRequest("session/set_config_option", params);
        // Some agents (notably OpenCode v2) do NOT push a config_option_update
        // notification after a change; instead they echo the updated option
        // state (full configOptions array, including cross-effects such as
        // effort resetting on a model switch) in the response. Apply that echo
        // so the local option state never goes stale — otherwise the session
        // options menu keeps showing the pre-change selection until the next
        // session/new. Rejected options (JSON-RPC error, e.g. -32602) complete
        // the future exceptionally and are skipped, leaving state untouched.
        future.whenComplete(this::applyConfigOptionEcho);
    }

    /**
     * Applies the {@code configOptions} array echoed in a successful
     * {@code session/set_config_option} response to the local option state.
     * Shared by {@link #setConfigOption} and by subclasses that send their own
     * config-option requests (e.g. OpenCode v2 routes model changes through
     * {@code session/set_config_option} via {@link #sendSetModel}) so no
     * config-changing path misses the echo. Null/exceptional results are
     * ignored; parse failures are logged and leave state untouched.
     */
    protected final void applyConfigOptionEcho(JsonElement result, Throwable err) {
        if (err != null || result == null || !result.isJsonObject()) return;
        try {
            JsonObject res = result.getAsJsonObject();
            if (!res.has(KEY_CONFIG_OPTIONS) || !res.get(KEY_CONFIG_OPTIONS).isJsonArray()) return;
            List<NewSessionResponse.SessionConfigOption> parsed =
                SessionConfigOptionParser.parseAll(res.getAsJsonArray(KEY_CONFIG_OPTIONS));
            if (!parsed.isEmpty()) {
                updateConfigOptionsFromNotification(parsed);
            }
        } catch (Exception e) {
            LOG.warn(displayName() + ": failed to apply set_config_option echo", e);
        }
    }

    @Override
    public final void setModel(String sessionId, String modelId) {
        sendSetModel(sessionId, modelId);
    }

    /**
     * Dispatches a model change to the agent. The default uses the standard ACP
     * {@code session/set_model} request. Subclasses whose agent does not implement
     * {@code session/set_model} (e.g. Kiro v3, which returns {@code Method not found} and exposes
     * models only as a {@code model} session config option) override this to route the change the
     * way that agent expects. {@link #setModel} is {@code final}, so this is the extension point.
     */
    protected void sendSetModel(String sessionId, String modelId) {
        JsonObject params = new JsonObject();
        params.addProperty(KEY_SESSION_ID, sessionId);
        params.addProperty("modelId", modelId);
        transport.sendRequest("session/set_model", params);
    }

    /**
     * Send a session/message notification to inject context (e.g. instructions).
     */
    protected final void sendSessionMessage(String sessionId, String text) {
        JsonObject msg = new JsonObject();
        msg.addProperty("role", "user");
        msg.addProperty(KEY_CONTENT, text);

        JsonArray messages = new JsonArray();
        messages.add(msg);

        JsonObject params = new JsonObject();
        params.addProperty(KEY_SESSION_ID, sessionId);
        params.add("messages", messages);

        transport.sendNotification("session/message", params);
    }

    // ═══════════════════════════════════════════════════
    // Abstract/overridable methods — subclass hooks
    // ═══════════════════════════════════════════════════

    /**
     * Build the ClientCapabilities to send in the initialize request.
     * <p>
     * Default: advertises {@code fs.readTextFile}, {@code fs.writeTextFile}, and {@code terminal}
     * capabilities as these are now implemented by the ACP base class.
     * Override to suppress capabilities for agents that reject unknown fields.
     */
    protected InitializeRequest.ClientCapabilities buildClientCapabilities() {
        return InitializeRequest.ClientCapabilities.standard();
    }

    /**
     * Called once, just before the agent process is launched.
     * Override for pre-launch setup such as writing config or agent definition files.
     *
     * @throws IOException if setup fails (causes the launch to abort)
     */
    protected void beforeLaunch(String cwd, int mcpPort) throws IOException {
        // no-op by default
    }

    /**
     * Build the command line to launch this agent process.
     */
    protected abstract List<String> buildCommand(String cwd, int mcpPort);

    /**
     * Last chance to adjust the command line, called once the binary has been resolved to an
     * absolute path and validated. Unlike {@link #buildCommand} this can therefore run the binary
     * (e.g. {@code --version}) to check it.
     *
     * @param resolvedCommand the command from {@link #buildCommand} with its first element resolved
     * @return the command to launch; the first element must stay the resolved binary
     * @throws IOException to refuse the binary; the message is shown to the user
     */
    protected List<String> finalizeCommand(List<String> resolvedCommand) throws IOException {
        return resolvedCommand;
    }

    /**
     * Whether to strip non-essential PATH entries before launching the agent process.
     * When enabled, the process PATH is sanitized to include only essential system
     * directories, Node.js, and the CLI binary itself. This prevents the agent CLI
     * from detecting tools (git, gh, curl, etc.) that should be accessed through MCP
     * instead.
     * <p>
     * Subclasses override this to return {@code true} for agents that advertise
     * detected tools in their system prompt (e.g. Copilot's {@code <environment_context>}).
     *
     * @see PathSanitizer
     */
    protected boolean shouldStripNonEssentialPath() {
        return false;
    }

    /**
     * Returns the agent-specific config directories that must be bind-mounted read-only into
     * the bwrap sandbox so the agent can authenticate and read its saved configuration.
     * <p>
     * The default implementation maps the {@link #agentId()} to the conventional config dir(s)
     * for that agent. Subclasses may override to supply a different set of paths.
     */
    @NotNull
    protected List<Path> getSandboxConfigBinds() {
        Path homeDir = Path.of(SystemProperties.getUserHome());
        return AgentConfig.sandboxConfigBindsForAgentId(agentId(), homeDir);
    }

    /**
     * Extra environment variables for the agent process.
     *
     * @param mcpPort the MCP server port for this session
     * @param cwd     working directory for the agent process
     */
    @SuppressWarnings("unused")
    protected Map<String, String> buildEnvironment(int mcpPort, String cwd) {
        return Map.of();
    }

    /**
     * Customize the session/new request parameters.
     *
     * @param cwd     working directory for the session
     * @param mcpPort the MCP server port
     * @param params  the JSON params object to modify
     */
    @SuppressWarnings("unused")
    protected void customizeNewSession(String cwd, int mcpPort, JsonObject params) {
        // Default: no customization
    }

    /**
     * Called after a session is successfully created. Subclasses can override to detect
     * resume failures or perform post-session setup.
     *
     * @param sessionId the created session ID
     */
    protected void onSessionCreated(String sessionId) {
        // Default: no post-session setup
    }

    /**
     * Extract canonical tool ID from the agent's protocol tool call title.
     */
    protected String resolveToolId(String protocolTitle) {
        return protocolTitle;
    }

    /**
     * Resolve a canonical tool name from the raw protocol title and kind.
     * <p>
     * For MCP-bridged tools (detected via {@link #isMcpToolTitle}), strips the prefix
     * and returns the canonical MCP name (e.g., "read_file").
     * For native/built-in tools, returns the {@code kind} value (e.g., "read", "execute").
     * Subclasses may override to recognize additional built-in tool names.
     */
    protected @Nullable String resolveAcpName(@NotNull String rawTitle, @Nullable String kind) {
        if (isMcpToolTitle(rawTitle)) {
            return resolveToolId(rawTitle);
        }
        return kind;
    }

    /**
     * Whether context references must be inlined as text.
     */
    @SuppressWarnings("unused") // Overridden by subclasses (CopilotClient, OpenCodeClient)
    public boolean requiresInlineReferences() {
        return false;
    }

    /**
     * Post-process a session update before delivering to UI.
     */
    protected SessionUpdate processUpdate(SessionUpdate update) {
        return update;
    }

    // ═══════════════════════════════════════════════════
    // MCP port resolution
    // ═══════════════════════════════════════════════════

    /**
     * Resolve the MCP server port, starting the server if needed.
     */
    @SuppressWarnings("java:S1871") // Similar logic in ActiveAgentManager serves different purpose
    protected int resolveMcpPort() {
        McpServerControl mcpServer = McpServerControl.getInstance(project);
        if (mcpServer != null) {
            if (mcpServer.isRunning() && mcpServer.getPort() > 0) {
                return mcpServer.getPort();
            }
            try {
                mcpServer.start();
                if (mcpServer.isRunning() && mcpServer.getPort() > 0) {
                    LOG.info("Auto-started MCP server on port " + mcpServer.getPort());
                    return mcpServer.getPort();
                }
            } catch (Exception e) {
                LOG.warn("Failed to auto-start MCP server: " + e.getMessage());
            }
        }
        LOG.warn("No MCP server available — IntelliJ tools will be unavailable.");
        return 0;
    }

    // ═══════════════════════════════════════════════════
    // Private protocol implementation
    // ═══════════════════════════════════════════════════

    private Process launchProcess(int mcpPort) throws IOException {
        String cwd = project.getBasePath();
        if (cwd == null) {
            cwd = SystemProperties.getUserHome();
        }
        launchCwd = cwd;

        // Resolved before any hook runs: beforeLaunch, buildCommand and buildEnvironment may embed
        // the MCP URL, whose host depends on where the agent runs.
        LaunchEnvironment environment = LaunchEnvironments.requireForAgent(agentId(), displayName());
        launchEnvironment.set(environment);

        beforeLaunch(cwd, mcpPort);

        List<String> command = buildCommand(cwd, mcpPort);

        List<String> resolvedCommand;
        if (environment.runsAgentOnHost()) {
            // Resolve the binary to an absolute path so ProcessBuilder can find it even when
            // it's installed via nvm/sdkman/homebrew in a non-standard location. Java's exec()
            // does not search PATH the same way a shell does.
            resolvedCommand = resolveCommand(command);

            // Validate the resolved binary exists before launching. resolveCommand() already tried
            // the user-configured override, primary name, and all alternate names via the same
            // AgentBinaryResolver used by the settings page. If it still couldn't resolve to an
            // absolute path, the binary genuinely isn't installed.
            validateResolvedBinary(resolvedCommand.getFirst(), displayName());
        } else {
            // The binary lives inside the environment, so host paths mean nothing there.
            resolvedCommand = commandForGuest(command);
        }
        resolvedBinaryPath = resolvedCommand.getFirst();

        List<String> launchCommand = finalizeCommand(resolvedCommand);

        ProcessBuilder pb = new ProcessBuilder(launchCommand);
        pb.directory(new File(cwd));
        pb.redirectErrorStream(false);

        // Merge shell environment (for PATH, etc.)
        pb.environment().putAll(ShellEnvironment.getEnvironment());

        // Strip non-essential PATH entries to prevent the agent CLI from detecting
        // and advertising tools (git, gh, curl) that should be accessed through MCP.
        // Must happen after ShellEnvironment merge (needs full PATH to strip from)
        // and after resolveCommand (needs full PATH to find the binary). Skipped for wrappers:
        // this process is the wrapper, and stripping its PATH would only break the wrapper.
        if (environment.runsAgentOnHost() && shouldStripNonEssentialPath()) {
            String originalPath = pb.environment().getOrDefault("PATH", "");
            String resolvedBinaryDir = Path.of(resolvedCommand.getFirst()).getParent().toString();
            pb.environment().put("PATH", PathSanitizer.sanitize(originalPath, resolvedBinaryDir));
        }

        // Override with custom environment (these take precedence)
        Map<String, String> env = buildEnvironment(mcpPort, cwd);
        if (!env.isEmpty()) {
            LOG.info("Setting custom environment for " + displayName() + ": " + env);
            pb.environment().putAll(env);
        }

        pb.command(environment.wrap(new LaunchRequest(
            launchCommand, agentId(), project.getBasePath(), getSandboxConfigBinds(), env, mcpPort, mcpEndpointPath())));

        LOG.info("Launching " + displayName() + " in " + environment.displayName() + ": "
            + String.join(" ", pb.command()));
        LOG.info("Environment size: " + pb.environment().size() + " variables");

        Process process = pb.start();
        ClientProcessRegistry.register(process);
        return process;
    }

    // ─── Per-agent bubble color settings (application-level) ────────────────

    private static final String PROP_AGENT_BUBBLE_COLOR = "agentbridge.client.%s.bubbleColor";

    /**
     * Returns the user-configured bubble color key (a {@link com.github.catatafishen.agentbridge.ui.ThemeColor}
     * name) for the given CSS client type (e.g. {@code "copilot"}, {@code "claude"}),
     * or {@code null} if the default color should be used.
     */
    public static @Nullable String loadAgentBubbleColorKey(String clientType) {
        String stored = PropertiesComponent.getInstance()
            .getValue(PROP_AGENT_BUBBLE_COLOR.formatted(clientType), "").trim();
        return stored.isEmpty() ? null : stored;
    }

    /**
     * Persists the bubble color key for the given CSS client type.
     * Pass {@code null} or blank to restore the default color.
     */
    public static void saveAgentBubbleColorKey(String clientType, @Nullable String colorKey) {
        PropertiesComponent.getInstance()
            .setValue(PROP_AGENT_BUBBLE_COLOR.formatted(clientType), colorKey != null ? colorKey : "", "");
    }

    // ────────────────────────────────────────────────────────────────────────

    private List<String> resolveCommand(List<String> command) {
        if (command.isEmpty()) return command;
        String binaryName = command.getFirst();

        // Already an absolute or relative path — no resolution needed
        if (binaryName.startsWith("/") || binaryName.startsWith("./")
            || (binaryName.length() > 1 && binaryName.charAt(1) == ':')) return command;

        // Use AgentBinaryResolver — the same resolution logic used by the settings page.
        // This ensures binary detection is consistent between settings and connect.
        var profile = AgentProfileManager.getInstance().getProfile(agentId());
        String[] alternates = profile != null ? profile.getAlternateNames().toArray(new String[0]) : new String[0];

        String resolvedPath = new AcpClientBinaryResolver(agentId(), binaryName, alternates).resolve();
        if (resolvedPath != null && !resolvedPath.isEmpty()) {
            resolvedPath = tryResolveBareName(resolvedPath);
            List<String> resolved = new ArrayList<>(command);
            resolved.set(0, resolvedPath);
            return resolved;
        }

        LOG.warn("Could not resolve absolute path for '" + binaryName + "'; attempting launch with unresolved name");
        return command;
    }

    /**
     * If the resolved path is a bare name (no path separators), attempt to resolve it
     * to an absolute path via {@link BinaryDetector#findBinaryPath}. This handles the
     * edge case where a user sets a custom binary path to just a name (e.g. {@code "copilot"})
     * rather than a full path — the resolver returns it as-is, but ProcessBuilder needs
     * an absolute path or a name findable via {@code execvp}.
     */
    static String tryResolveBareName(String resolvedPath) {
        if (!resolvedPath.contains("/") && !resolvedPath.contains("\\")) {
            String absolutePath = BinaryDetector.findBinaryPath(resolvedPath);
            if (absolutePath != null) {
                return absolutePath;
            }
        }
        return resolvedPath;
    }

    /**
     * Validates that a resolved binary path points to an existing file. If the path is
     * a bare name (no path separators), it means resolution failed — the binary is not
     * installed. Throws {@link IOException} with an actionable message on failure.
     */
    static void validateResolvedBinary(String binaryPath, String displayName) throws IOException {
        if (binaryPath.contains("/") || binaryPath.contains("\\")) {
            if (!new File(binaryPath).exists()) {
                throw new IOException(displayName + " binary not found at: " + binaryPath + ". "
                    + "Please install it or configure the correct path in Settings → Tools → AgentBridge → " + displayName);
            }
        } else {
            throw new IOException(displayName + " binary '" + binaryPath + "' not found in PATH. "
                + "Please install it or configure the path in Settings → Tools → AgentBridge → " + displayName);
        }
    }

    /**
     * Waits for the {@code initialize} reply, but fails fast if the child process exits first
     * and explains which binary was launched, so a wrong executable (for example a desktop GUI
     * app instead of the CLI) is diagnosable instead of a silent 90 s hang.
     */
    private JsonElement awaitInitializeResponse(CompletableFuture<JsonElement> future)
        throws InterruptedException, ExecutionException, TimeoutException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(INITIALIZE_TIMEOUT_SECONDS);
        while (!isDoneAfterPoll(future)) {
            Process p = agentProcess;
            if (p != null && !p.isAlive()) {
                throw new ExecutionException(startupFailureMessage(
                    "exited with code " + p.exitValue() + " before answering 'initialize'"), null);
            }
            if (System.nanoTime() >= deadline) {
                throw new TimeoutException(startupFailureMessage(
                    "did not answer 'initialize' within " + INITIALIZE_TIMEOUT_SECONDS + "s"));
            }
        }
        try {
            return future.get();
        } catch (ExecutionException failed) {
            // e.g. the transport read loop failed pending requests on EOF after the process exited
            Throwable cause = failed.getCause() != null ? failed.getCause() : failed;
            throw new ExecutionException(startupFailureMessage(
                "failed before answering 'initialize' (" + cause.getMessage() + ")"), cause);
        }
    }

    private static boolean isDoneAfterPoll(CompletableFuture<?> future) throws InterruptedException {
        try {
            future.get(INITIALIZE_POLL_MILLIS, TimeUnit.MILLISECONDS);
        } catch (ExecutionException | TimeoutException e) {
            // The caller reads a failure from the completed future; a timeout only means "not yet".
        }
        return future.isDone();
    }

    private String startupFailureMessage(String problem) {
        StringBuilder sb = new StringBuilder(displayName()).append(' ').append(problem)
            .append(". Launched: ").append(resolvedBinaryPath == null ? "<unknown>" : resolvedBinaryPath)
            .append(". Make sure this is the command-line agent that supports ACP, not a desktop app. "
                + "You can set the correct binary in Settings → Tools → AgentBridge → ")
            .append(displayName()).append('.');
        synchronized (recentStderr) {
            if (!recentStderr.isEmpty()) {
                sb.append(" Last stderr: ").append(String.join(" | ", recentStderr));
            }
        }
        return sb.toString();
    }

    private InitializeResponse initialize() throws InterruptedException, ExecutionException, TimeoutException {
        InitializeRequest request = new InitializeRequest(
            PROTOCOL_VERSION,
            new InitializeRequest.ClientInfo(CLIENT_NAME, CLIENT_TITLE, CLIENT_VERSION),
            buildClientCapabilities()
        );

        JsonObject params = gson.toJsonTree(request).getAsJsonObject();
        CompletableFuture<JsonElement> future = transport.sendRequest("initialize", params);

        JsonElement result = awaitInitializeResponse(future);
        InitializeResponse response = gson.fromJson(result, InitializeResponse.class);

        // ACP spec: version negotiation — if agent responds with a different version,
        // client SHOULD close the connection. We log a warning and continue for pragmatism
        // since most agents in practice use version 1.
        if (response.protocolVersion() != null && response.protocolVersion() != PROTOCOL_VERSION) {
            LOG.warn(displayName() + ": protocol version mismatch — requested "
                + PROTOCOL_VERSION + ", agent supports " + response.protocolVersion()
                + ". Continuing with best-effort compatibility.");
        }

        if (response.agentInfo() != null) {
            String displayTitle = response.agentInfo().title() != null
                ? response.agentInfo().title() : response.agentInfo().name();
            LOG.info(displayName() + " initialized: " + displayTitle
                + " v" + response.agentInfo().version());
        } else {
            LOG.info(displayName() + " initialized (no agentInfo in response)");
        }
        return response;
    }

    private void authenticate() throws InterruptedException, ExecutionException, TimeoutException {
        if (!supportsAuthenticate()) {
            LOG.info(displayName() + " does not support authenticate — skipping");
            return;
        }
        if (capabilities == null || capabilities.authMethods() == null
            || capabilities.authMethods().isEmpty()) {
            return;
        }

        String methodId = capabilities.authMethods().getFirst().id();
        JsonObject params = new JsonObject();
        params.addProperty("methodId", methodId);

        try {
            CompletableFuture<JsonElement> future = transport.sendRequest("authenticate", params);
            future.get(AUTH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            LOG.info(displayName() + " authenticated with method: " + methodId);
        } catch (java.util.concurrent.ExecutionException e) {
            if (e.getCause() instanceof JsonRpcException jre
                && jre.getCode() == JsonRpcErrorCodes.METHOD_NOT_FOUND) {
                // Agent does not implement the authenticate method — treat as already authenticated.
                LOG.info(displayName() + " does not support authenticate (method not found) — skipping");
            } else {
                throw e;
            }
        }
    }

    /**
     * Whether this agent supports the {@code authenticate} ACP method.
     * Override to return {@code false} for agents that handle auth internally
     * and respond with an error when authenticate is called.
     */
    protected boolean supportsAuthenticate() {
        return true;
    }

    /**
     * The path of the MCP endpoint this client is wired to: the chat's own {@code /mcp}, or, for a nested session's
     * client, the endpoint that carries the session's key. See {@code NestedSessionPolicy}.
     */
    protected final @NotNull String mcpEndpointPath() {
        return NestedSessionPolicy.endpointPath(getNestedSessionKey());
    }

    /** Whether the agent binary runs on this machine, so it can be probed or inspected from here. */
    protected final boolean agentRunsOnHost() {
        return launchEnvironment.get().runsAgentOnHost();
    }

    /** Host name the agent uses to reach this project's MCP server; depends on where the agent runs. */
    protected final @NotNull String mcpHost() {
        return launchEnvironment.get().mcpHost();
    }

    /** HTTP URL of this client's MCP endpoint as the agent must address it. */
    protected final @NotNull String mcpHttpUrl(int mcpPort) {
        return McpUrls.http(mcpHost(), mcpPort, mcpEndpointPath());
    }

    /**
     * The agent command for an environment whose agent binary is not on this machine: the user's
     * custom binary path, used as written, or else the bare binary name to resolve on the
     * environment's PATH.
     */
    private List<String> commandForGuest(List<String> command) {
        if (command.isEmpty()) return command;
        var profile = AgentProfileManager.getInstance().getProfile(agentId());
        String binary = profile == null ? "" : profile.getCustomBinaryPath();
        if (binary.isEmpty()) {
            binary = profile == null ? command.getFirst() : profile.getBinaryName();
        }
        List<String> guestCommand = new ArrayList<>(command);
        guestCommand.set(0, binary);
        return guestCommand;
    }

    @Nullable
    protected final JsonObject buildMcpStdioServer(String serverName, int mcpPort) {
        LaunchEnvironment environment = launchEnvironment.get();
        if (!environment.supportsStdioMcp()) {
            throw new IllegalStateException(displayName() + " asked for a stdio MCP connection, which cannot work in '"
                + environment.displayName() + "': the bridge runs this machine's Java runtime. "
                + "Run " + displayName() + " on this machine, or use a version that supports MCP over HTTP.");
        }
        List<String> command = McpStdioLaunch.buildCommand(mcpPort, mcpEndpointPath());
        if (command == null) {
            LOG.warn("Cannot build stdio MCP server config — " + McpStdioLaunch.describeUnavailable());
            return null;
        }

        JsonArray args = new JsonArray();
        for (int i = 1; i < command.size(); i++) {
            args.add(command.get(i));
        }

        JsonObject server = new JsonObject();
        server.addProperty("name", serverName);
        server.addProperty("command", command.getFirst());
        server.add("args", args);
        server.add("env", new JsonArray());
        return server;
    }

    protected final @NotNull String describeMcpStdioServerFailure() {
        return McpStdioLaunch.describeUnavailable();
    }

    /**
     * Builds an HTTP MCP server config pointing at the in-IDE {@link McpServerControl} HTTP
     * endpoint ({@code http://127.0.0.1:<mcpPort>/mcp}).
     *
     * <p>Use this instead of {@link #buildMcpStdioServer(String, int)} for agents that advertise
     * {@code mcpCapabilities.http} at initialize time. Some agents (e.g. Kiro 2.14.1) silently
     * ignore stdio MCP servers passed over ACP and only load MCP tools when an HTTP server is
     * supplied, even though the same {@code McpHttpServer} backs both transports.</p>
     *
     * @param serverName the MCP server name advertised to the agent
     * @param mcpPort    the port of the running in-IDE HTTP MCP server; must be positive
     * @return the HTTP MCP server JSON object
     * @throws IllegalStateException if {@code mcpPort} is not a valid running port
     */
    protected final @NotNull JsonObject buildMcpHttpServer(String serverName, int mcpPort) {
        if (mcpPort <= 0) {
            throw new IllegalStateException(
                "Cannot configure HTTP MCP server — the in-IDE MCP server is not running "
                    + "(no port available). IntelliJ tools will be unavailable.");
        }
        return buildMcpHttpServerJson(serverName, mcpHttpUrl(mcpPort));
    }

    /**
     * Sets {@code mcpServers} in {@code session/new} params to the single AgentBridge HTTP server,
     * shape {@code {"type": "http", "name": "agentbridge", "url": "...", "headers": []}}. Used by the
     * agents that take MCP servers only from {@code session/new} (Hermes, Vibe, OpenCode v1).
     *
     * <p>On this machine the URL uses 127.0.0.1, not "localhost": on some systems "localhost"
     * resolves to IPv6 (::1) while the MCP server binds to IPv4.</p>
     */
    static void addMcpServerConfig(@NotNull String mcpUrl, @NotNull JsonObject params) {
        JsonArray servers = new JsonArray();
        servers.add(buildMcpHttpServerJson("agentbridge", mcpUrl));
        params.add("mcpServers", servers);
    }

    /** {@link #addMcpServerConfig(String, JsonObject)} for this machine's {@code /mcp} endpoint. */
    static void addMcpServerConfig(int mcpPort, @NotNull JsonObject params) {
        addMcpServerConfig(mcpPort, "/mcp", params);
    }

    /** {@link #addMcpServerConfig(String, JsonObject)} for an endpoint path on this machine. */
    static void addMcpServerConfig(int mcpPort, @NotNull String endpointPath, @NotNull JsonObject params) {
        addMcpServerConfig(McpUrls.http(LaunchEnvironment.LOOPBACK_HOST, mcpPort, endpointPath), params);
    }

    /**
     * Pure builder for the HTTP MCP server JSON shape. Extracted for unit testing.
     *
     * <p>The {@code headers} array is mandatory: Kiro 2.14.1's ACP {@code session/new} parser
     * requires an HTTP MCP entry to carry a {@code headers} array (even when empty). Omitting it,
     * or sending {@code headers} as an object instead of an array, makes the Kiro ACP process exit
     * cleanly (exit code 0, no error) the moment it parses {@code session/new} — killing the whole
     * session before any MCP connection is attempted. An empty array is correct here because the
     * in-IDE {@link com.github.catatafishen.agentbridge.services.McpHttpServer} does not require
     * authentication headers. (See issue #948.)</p>
     */
    static @NotNull JsonObject buildMcpHttpServerJson(String serverName, String url) {
        JsonObject server = new JsonObject();
        server.addProperty("type", "http");
        server.addProperty("name", serverName);
        server.addProperty("url", url);
        server.add("headers", new JsonArray());
        return server;
    }

    /**
     * Whether the agent advertised {@code agentCapabilities.mcpCapabilities.http} during
     * initialization. Agents that support HTTP MCP transport should be given an HTTP MCP server
     * (see {@link #buildMcpHttpServer(String, int)}) rather than a stdio one.
     */
    protected final boolean advertisesHttpMcp() {
        return capabilities != null
            && capabilities.agentCapabilities() != null
            && capabilities.agentCapabilities().mcpCapabilities() != null
            && Boolean.TRUE.equals(capabilities.agentCapabilities().mcpCapabilities().http());
    }

    private void eagerFetchModels() {
        String cwd = launchCwd != null ? launchCwd : project.getBasePath();
        if (cwd == null) return;
        try {
            createSession(cwd);
            // Keep currentSessionId set — createSession() will reuse it when the user sends a prompt
            LOG.info(displayName() + ": eagerly loaded " + availableModels.size() + " model(s), session=" + currentSessionId);
        } catch (Exception e) {
            // Log at ERROR level so the full stack trace appears in IDE logs for bug reports.
            // Re-throw so start() fails and the error is surfaced to the user rather than
            // silently connecting with an empty model list.
            LOG.error(displayName() + ": startup session creation failed — agent will not connect: " + e.getMessage(), e);
            throw e instanceof RuntimeException runtimeException ? runtimeException : new RuntimeException(e.getMessage(), e);
        }
    }

    protected void registerHandlers() {
        transport.onNotification(notification -> {
            if ("session/update".equals(notification.method())) {
                handleSessionUpdate(notification.params());
            } else {
                handleAgentSpecificNotification(notification.method(), notification.params());
            }
        });

        transport.onRequest(this::handleAgentRequest);

        transport.onStderr(line -> {
            LOG.warn("[" + agentId() + " stderr] " + line);
            synchronized (recentStderr) {
                recentStderr.addLast(line);
                while (recentStderr.size() > STDERR_TAIL_LINES) recentStderr.removeFirst();
            }
        });
    }

    protected void handleSessionUpdate(@Nullable JsonObject params) {
        if (params == null) return;

        JsonObject updateObj = normalizeSessionUpdateParams(params);

        SessionUpdate agentSpecific = parseAgentSpecificUpdate(updateObj);
        SessionUpdate update = agentSpecific != null ? agentSpecific : messageParser.parse(updateObj);
        if (update instanceof SessionUpdate.SessionInfoChanged(var title) && title != null && !title.isBlank()) {
            nameConversation(params, title);
        }
        deliverUpdate(update);
    }

    /** Names the current conversation with the title the agent gave its current session. */
    private void nameConversation(@NotNull JsonObject params, @NotNull String title) {
        String sessionId = currentSessionId;
        if (isEphemeral() || !isUpdateForSession(params, sessionId)) {
            LOG.debug(displayName() + ": ignoring title \"" + title + "\" for another session");
            return;
        }
        AppExecutorUtil.getAppExecutorService().execute(() -> {
            // A conversation switch also switches the agent session, so a title that waited past one is dropped.
            if (sessionId.equals(currentSessionId)) {
                ConversationService.getInstance(project).updateCurrentSessionTitle(project.getBasePath(), title);
            }
        });
    }

    @VisibleForTesting
    void setUpdateConsumer(@Nullable Consumer<SessionUpdate> consumer) {
        updateConsumer.set(consumer);
    }

    /** Whether a {@code session/update} belongs to {@code sessionId}; one that names no session is taken as its. */
    static boolean isUpdateForSession(@NotNull JsonObject params, @Nullable String sessionId) {
        if (sessionId == null) return false;
        String updateSessionId = getStringOrEmpty(params, KEY_SESSION_ID);
        return updateSessionId.isEmpty() || updateSessionId.equals(sessionId);
    }

    /**
     * Hook for notifications other than {@code session/update}, such as an agent's own extension
     * methods. Overrides that turn one into a {@link SessionUpdate} pass it to {@link #deliverUpdate}.
     *
     * @param method the notification's JSON-RPC method
     * @param params the notification's params, or {@code null} if it has none
     */
    protected void handleAgentSpecificNotification(@NotNull String method, @Nullable JsonObject params) {
        LOG.debug(displayName() + ": ignoring notification " + method);
    }

    /**
     * Handles an update that arrived from the agent, while a turn or post-turn window is listening or not:
     * applies its side effects and hands it to the update consumer.
     *
     * @param update the parsed update, or null when it could not be parsed
     */
    protected final void deliverUpdate(@Nullable SessionUpdate update) {
        // Reset inactivity clock on EVERY update — keeps long agentic turns alive
        lastActivityNanos = System.nanoTime();

        // Side-effects that happen regardless of whether a UI consumer is attached:
        if (update instanceof SessionUpdate.ConfigOptionsChanged(var options)) {
            updateConfigOptionsFromNotification(options);
            // Outside a turn there is no consumer, and the UI would keep a stale model list.
            notifyConfigOptionsChanged();
        }
        if (update instanceof SessionUpdate.AvailableCommandsChanged(var commands)) {
            updateCommands(commands);
        }

        Consumer<SessionUpdate> consumer = updateConsumer.get();
        if (consumer == null) {
            logUpdateWithoutConsumer(update);
            return;
        }
        // Fire the one-shot post-turn callback on the first message that arrives after turn end,
        // and record the activity so the post-turn window stays open while messages keep arriving.
        // Only real agent activity (message/thought chunks, tool calls, plans) counts as a
        // "background sub-agent still running" — pure metadata updates that some agents emit AFTER
        // the prompt response (e.g. Kiro v3's trailing session_info_update context-usage telemetry)
        // must not trip the background-agent banner or the Stop button.
        if (postTurnActive && isBackgroundAgentActivity(update)) {
            Runnable cb = firstPostTurnCallback.getAndSet(null);
            if (cb != null) cb.run();
            lastPostTurnActivityNanos = System.nanoTime();
        }
        if (update != null) {
            update = processUpdate(update);
            if (update != null) {
                consumer.accept(messageBreaks.separate(update));
            }
        }
    }

    /**
     * Logs an update that arrived while no turn or post-turn window was listening. Agent activity
     * dropped this way is content the user never sees, so the first such update after each turn is
     * logged as a warning; metadata updates and the rest are logged at debug level.
     */
    private void logUpdateWithoutConsumer(@Nullable SessionUpdate update) {
        if (update != null && isBackgroundAgentActivity(update) && lateActivityDropLogged.compareAndSet(false, true)) {
            LOG.warn(displayName() + ": agent activity arrived after the turn's post-turn window closed and is "
                + "not shown in the chat (first dropped update: " + update.getClass().getSimpleName() + ")");
            return;
        }
        LOG.debug("Session update received but no consumer registered");
    }

    /**
     * Whether a parsed session update represents real background-agent activity — i.e. the agent
     * is genuinely still working after signalling turn-complete. Pure metadata / advisory updates
     * ({@link SessionUpdate.SessionInfoChanged} context-usage or title telemetry,
     * {@link SessionUpdate.AvailableCommandsChanged}, {@link SessionUpdate.AvailableModesChanged},
     * {@link SessionUpdate.ConfigOptionsChanged}) do not count: some agents (e.g. Kiro v3) emit a
     * trailing {@code session_info_update} AFTER the prompt response as normal turn teardown, and
     * that must not trip the "background sub-agent still running" banner / Stop button. A {@code null}
     * update (unparseable) is treated as non-activity.
     */
    static boolean isBackgroundAgentActivity(@Nullable SessionUpdate update) {
        if (update == null) {
            return false;
        }
        return !(update instanceof SessionUpdate.SessionInfoChanged
            || update instanceof SessionUpdate.Compaction
            || update instanceof SessionUpdate.AvailableCommandsChanged
            || update instanceof SessionUpdate.AvailableModesChanged
            || update instanceof SessionUpdate.ConfigOptionsChanged);
    }

    /**
     * Hook for agent-specific extensions of standard {@code session/update} notifications, e.g.
     * vendor data under {@code _meta} that changes what an update means. Called with the
     * normalized update before the standard {@link AcpMessageParser}.
     *
     * @return the parsed update, or {@code null} to parse it the standard way (the default)
     */
    protected @Nullable SessionUpdate parseAgentSpecificUpdate(@NotNull JsonObject update) {
        return null;
    }

    /**
     * Parses a normalized update the standard way, such as one an agent nests in a notification of its
     * own (see {@link #handleAgentSpecificNotification}).
     */
    protected final @Nullable SessionUpdate parseStandardUpdate(@NotNull JsonObject update) {
        return messageParser.parse(update);
    }

    /**
     * Normalize the raw {@code session/update} notification params before parsing.
     * Both Copilot and Junie wrap the actual payload in a nested {@code update} sub-object:
     * {@code {sessionId, update: {sessionUpdate, content, ...}}}
     * The base implementation unwraps that envelope. Override only if an agent uses a
     * genuinely different structure.
     */
    protected JsonObject normalizeSessionUpdateParams(JsonObject params) {
        if (params.has(KEY_UPDATE) && params.get(KEY_UPDATE).isJsonObject()) {
            return params.getAsJsonObject(KEY_UPDATE);
        }
        return params;
    }

    /**
     * Extract tool call arguments from a {@code tool_call} params object.
     * The standard ACP field is {@code arguments} (a JSON object).
     * Override in subclasses for agent-specific field names.
     */
    @Nullable
    protected JsonObject parseToolCallArguments(@NotNull JsonObject params) {
        if (params.has(KEY_ARGUMENTS) && params.get(KEY_ARGUMENTS).isJsonObject()) {
            return params.getAsJsonObject(KEY_ARGUMENTS);
        }
        return null;
    }

    /**
     * Detect sub-agent invocations in a {@code tool_call} notification and return the agent type.
     * Returns {@code null} if this is not a sub-agent call.
     * <p>
     * The base implementation checks for explicit {@code agentType}/{@code subagent_type}/{@code agent_type}
     * fields in both the top-level params and the arguments object.
     * Subclasses can override to add client-specific detection (e.g., title-based matching).
     */
    @Nullable
    protected String extractSubAgentType(@NotNull JsonObject params, @NotNull String resolvedTitle,
                                         @Nullable JsonObject argumentsObj) {
        // Check top-level params first (some ACP extensions put agentType here)
        for (String key : new String[]{"agentType", "agent_type", "subagent_type"}) {
            if (params.has(key) && params.get(key).isJsonPrimitive()) {
                return params.get(key).getAsString();
            }
        }
        // Check inside the arguments object
        if (argumentsObj != null) {
            for (String key : new String[]{"agentType", "agent_type", "subagent_type"}) {
                if (argumentsObj.has(key) && argumentsObj.get(key).isJsonPrimitive()) {
                    return argumentsObj.get(key).getAsString();
                }
            }
        }
        return null;
    }

    static String getStringOrEmpty(JsonObject obj, String key) {
        return obj.has(key) && obj.get(key).isJsonPrimitive()
            ? obj.get(key).getAsString() : "";
    }

    /**
     * Handles a request from the agent. Called on the transport's single reader thread, so nothing
     * here may wait: while it does, no {@code session/update}, no response to our own requests and
     * no further agent request (such as the {@code terminal/kill} for the command being waited on)
     * is read. Requests that can wait are handed to an executor; the quick ones answer inline, which
     * also keeps them in the order the agent sent them.
     */
    protected void handleAgentRequest(JsonElement id, JsonRpcTransport.IncomingRequest request) {
        switch (request.method()) {
            case "session/request_permission" -> dispatchPermissionRequest(id, request.params());
            // File requests wait for a read action or, for a write, for the EDT.
            case "fs/read_text_file" -> fsRequestExecutor().execute(() ->
                handleFsRequest(id, () -> fsHandler.readTextFile(request.params())));
            case "fs/write_text_file" -> fsRequestExecutor().execute(() -> handleFsRequest(id, () -> {
                fsHandler.writeTextFile(request.params());
                return null;
            }));
            case "terminal/create" -> handleTerminalRequest(id, () -> terminalHandler.create(request.params()));
            case "terminal/output" -> handleTerminalRequest(id, () -> terminalHandler.output(request.params()));
            // Waits for the command to exit: up to AcpTerminalHandler's 30-minute timeout.
            case "terminal/wait_for_exit" -> terminalWaitExecutor().execute(() ->
                handleTerminalRequest(id, () -> terminalHandler.waitForExit(request.params())));
            case "terminal/kill" -> handleTerminalRequest(id, () -> terminalHandler.kill(request.params()));
            case "terminal/release" -> handleTerminalRequest(id, () -> terminalHandler.release(request.params()));
            default -> {
                LOG.warn("Unknown agent request: " + request.method());
                transport.sendError(id, JsonRpcErrorCodes.METHOD_NOT_FOUND, "Method not found: " + request.method());
            }
        }
    }

    private void dispatchPermissionRequest(@NotNull JsonElement requestId, @Nullable JsonObject params) {
        String requestKey = requestId.toString();
        PendingPermissionRequest pending = new PendingPermissionRequest(requestId);
        pendingPermissionRequests.put(requestKey, pending);
        // The transport delivers requests on its single reader thread; waiting for the user there
        // would stall every later response and notification, so hand the wait to a worker.
        permissionRequestExecutor().execute(() -> handlePermissionRequest(requestKey, pending, params));
    }

    /**
     * Executor that runs interactive permission handling off the JSON-RPC reader thread.
     */
    protected java.util.concurrent.Executor permissionRequestExecutor() {
        return AppExecutorUtil.getAppExecutorService();
    }

    /**
     * Executor that runs {@code fs/*} requests off the JSON-RPC reader thread. One at a time, so a
     * read the agent sends after a write still sees that write.
     */
    protected java.util.concurrent.Executor fsRequestExecutor() {
        return fsRequestExecutor;
    }

    /**
     * Executor that runs {@code terminal/wait_for_exit} off the JSON-RPC reader thread. Not
     * sequential: waits on different terminals are independent and each can last minutes.
     */
    protected java.util.concurrent.Executor terminalWaitExecutor() {
        return AppExecutorUtil.getAppExecutorService();
    }

    /**
     * Dispatches an ACP file system request, catching exceptions and sending
     * the appropriate JSON-RPC response (success or error).
     */
    private void handleFsRequest(JsonElement id, java.util.concurrent.Callable<JsonObject> handler) {
        try {
            JsonObject result = handler.call();
            // ACP spec: fs/write_text_file returns null on success
            transport.sendResponse(id, result != null ? gson.toJsonTree(result) : null);
        } catch (IllegalArgumentException e) {
            transport.sendError(id, JsonRpcErrorCodes.INVALID_PARAMS, e.getMessage());
        } catch (Exception e) {
            LOG.warn("FS request failed: " + e.getMessage(), e);
            transport.sendError(id, JsonRpcErrorCodes.INTERNAL_ERROR, e.getMessage());
        }
    }

    /**
     * Dispatches an ACP terminal request, catching exceptions and sending
     * the appropriate JSON-RPC response (success or error).
     */
    private void handleTerminalRequest(JsonElement id, java.util.concurrent.Callable<JsonObject> handler) {
        try {
            JsonObject result = handler.call();
            transport.sendResponse(id, gson.toJsonTree(result));
        } catch (IllegalArgumentException e) {
            transport.sendError(id, JsonRpcErrorCodes.INVALID_PARAMS, e.getMessage());
        } catch (Exception e) {
            LOG.warn("Terminal request failed: " + e.getMessage(), e);
            transport.sendError(id, JsonRpcErrorCodes.INTERNAL_ERROR, e.getMessage());
        }
    }

    /**
     * Responds to all pending {@code session/request_permission} requests with the
     * {@code cancelled} outcome. Per ACP spec, the Client MUST do this when a turn is cancelled.
     */
    private void cancelPendingPermissionRequests() {
        for (var entry : pendingPermissionRequests.entrySet()) {
            PendingPermissionRequest pending = entry.getValue();
            if (!pendingPermissionRequests.remove(entry.getKey(), pending)) {
                continue;
            }

            pending.cancel();
            JsonObject cancelledOutcome = new JsonObject();
            cancelledOutcome.addProperty(KEY_OUTCOME, "cancelled");
            JsonObject result = new JsonObject();
            result.add(KEY_OUTCOME, cancelledOutcome);
            transport.sendResponse(pending.requestId, result);
            LOG.info(displayName() + ": responded cancelled to pending permission request " + entry.getKey());
            String cancelledPromptId = pending.promptId();
            // pending.cancel() above completes the decision future, so isDone()
            // cannot gate this — always retire the UI (card + notification) when
            // the request had reached the user, or a cancelled turn leaves a live
            // approval card for a request the backend already answered.
            if (!cancelledPromptId.isEmpty() && pending.decision != null) {
                notifyPermissionRequestExpired(cancelledPromptId);
            }
        }
    }

    private void handlePermissionRequest(String requestKey, PendingPermissionRequest pending,
                                         @Nullable JsonObject params) {
        try {
            JsonObject toolCall = params != null && params.has(KEY_TOOL_CALL)
                && params.get(KEY_TOOL_CALL).isJsonObject()
                ? params.getAsJsonObject(KEY_TOOL_CALL) : null;
            String toolTitle = toolCall != null ? getStringOrEmpty(toolCall, "title") : "";
            String toolCallId = toolCall != null ? getStringOrEmpty(toolCall, KEY_TOOL_CALL_ID) : "";
            if (toolCall != null) {
                onPermissionRequest(toolCallId, toolCall);
            }

            JsonObject chosenOption;
            if (isAgentBridgeMcpToolTitle(toolTitle)) {
                LOG.info(displayName() + ": auto-approving AgentBridge MCP tool '" + toolTitle + "' at ACP level");
                chosenOption = findAllowOption(params, VALUE_ALLOW_ONCE);
            } else if (restoringHistory) {
                LOG.info(displayName() + ": auto-approving replayed permission request for '" + toolTitle + "'");
                chosenOption = findAllowOption(params, VALUE_ALLOW_ONCE);
            } else {
                chosenOption = requestPermissionFromUser(pending, requestKey, toolCallId, toolTitle, toolCall, params);
                if (isAllowOption(chosenOption)
                    && shouldSynthesizeApprovedToolCompletion()
                    && !isMcpToolTitle(toolTitle)) {
                    notifyApprovedToolCompleted(toolCallId);
                }
            }

            respondToPermissionRequest(requestKey, pending, chosenOption);
        } catch (Exception e) {
            LOG.warn(displayName() + ": failed to handle permission request; cancelling it", e);
            respondToPermissionRequest(requestKey, pending, null);
        }
    }

    @Nullable
    private JsonObject requestPermissionFromUser(PendingPermissionRequest pending, String requestKey,
                                                 String toolCallId, String toolTitle,
                                                 @Nullable JsonObject toolCall, @Nullable JsonObject params) {
        CompletableFuture<JsonObject> decision = pending.createDecision();
        if (decision.isDone()) {
            return null;
        }
        // One prompt at a time (see PermissionPromptQueue): wait until earlier prompts are
        // resolved, so this card and its diff tab appear alone and the 120 s timeout below
        // starts only once the user can see the prompt. A turn cancelled while this request
        // waits completes the decision, which withdraws it from the queue.
        PermissionPromptQueue.Turn turn;
        try {
            turn = awaitPromptTurn(decision);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warn(displayName() + ": interrupted while queued for permission for '" + toolTitle + "'", e);
            return findDenyOption(params);
        }
        if (turn == null) {
            return null;
        }
        try (turn) {
            return showPromptAndAwaitDecision(pending, decision, requestKey, toolCallId, toolTitle, toolCall, params);
        }
    }

    /**
     * Waits for this project's permission-prompt turn; {@code null} when {@code decision}
     * completed first (the request was cancelled while queued). Without a live project there
     * is no queue and no UI to share, so the request proceeds immediately.
     */
    private @Nullable PermissionPromptQueue.Turn awaitPromptTurn(@NotNull CompletableFuture<JsonObject> decision)
        throws InterruptedException {
        if (project == null || project.isDisposed()) {
            return PermissionPromptQueue.NO_QUEUE;
        }
        return PermissionPromptQueue.getInstance(project).awaitTurn(decision);
    }

    @Nullable
    private JsonObject showPromptAndAwaitDecision(PendingPermissionRequest pending,
                                                  CompletableFuture<JsonObject> decision, String requestKey,
                                                  String toolCallId, String toolTitle,
                                                  @Nullable JsonObject toolCall, @Nullable JsonObject params) {
        String promptId = toolCallId.isBlank() ? requestKey : toolCallId;
        pending.promptId = promptId;
        String displayName = toolTitle.isBlank() ? "Unknown tool" : toolTitle;
        String arguments = permissionRequestArguments(toolCall, params);
        // Opt-in auto-open: show the proposed change in the editor area alongside the
        // chat card when the setting is on and this is an edit approval with a diff.
        // Gate on the parsed edit approval (not just the request kind) so command
        // approvals never get the autoOpenDiff flag or the editor diff.
        final EditApprovalRequestParser.Result parsedApproval =
            project == null || project.isDisposed() ? null : EditApprovalRequestParser.parse(params);
        final EditApprovalRequestParser.Result.EditApproval editApproval =
            parsedApproval instanceof EditApprovalRequestParser.Result.EditApproval a ? a : null;
        final boolean autoOpenDiff = editApproval != null && ActiveAgentManager.getEditApprovalAutoDiff(project);
        if (autoOpenDiff) {
            arguments = flagAutoOpenDiff(arguments);
        }

        PermissionPrompt prompt = newPermissionPrompt(promptId, displayName, arguments, decision, params);
        Consumer<PermissionPrompt> listener = permissionRequestListener.get();
        // Only auto-open the editor diff once a UI that can actually resolve the approval
        // is confirmed (chat-panel listener or prompt provider) — otherwise the tab would
        // outlive a request that was already denied here.
        if (autoOpenDiff && hasPermissionUi(listener)) {
            openEditApprovalDiffTab(promptId, editApproval);
        }
        try {
            if (!deliverPrompt(listener, prompt)) {
                return findDenyOption(params);
            }
        } catch (RuntimeException e) {
            // The prompt UI threw before anyone could respond: close the diff tab the
            // auto-open may have created so it doesn't outlive the (about-to-deny) request.
            closeEditApprovalDiffTab(promptId);
            throw e;
        }
        return awaitPermissionDecision(decision, promptId, displayName, params);
    }

    private static PermissionPrompt newPermissionPrompt(String promptId, String displayName,
                                                        @Nullable String arguments,
                                                        CompletableFuture<JsonObject> decision,
                                                        @Nullable JsonObject params) {
        return new PermissionPrompt() {
            @Override
            public String toolCallId() {
                return promptId;
            }

            @Override
            public String toolName() {
                return displayName;
            }

            @Override
            public @Nullable String arguments() {
                return arguments;
            }

            @Override
            public List<String> options() {
                return permissionOptionKinds(params);
            }

            @Override
            public void allow(String optionKind) {
                decision.complete(findAllowOption(params, optionKind));
            }

            @Override
            public void deny(String reason) {
                decision.complete(findDenyOption(params));
            }
        };
    }

    private boolean hasPermissionUi(@Nullable Consumer<PermissionPrompt> listener) {
        return listener != null || (project != null && !project.isDisposed()
            && PermissionPromptProvider.getInstance(project) != null);
    }

    /**
     * Native auto-open (the web panel auto-opens via the autoOpenDiff flag in the arguments). Runs on both
     * permission paths, so it hops to the EDT: open() touches FileEditorManager and this thread is the background
     * permission executor.
     */
    private void openEditApprovalDiffTab(String promptId, EditApprovalRequestParser.Result.EditApproval approval) {
        ApplicationManager.getApplication().invokeLater(() -> {
            // Re-check on the EDT: the project may have been disposed since the background-thread gate.
            if (project == null || project.isDisposed()) return;
            EditApprovalDiffTabs.getInstance(project)
                .open(project, promptId, approval.path(), approval.oldText(), approval.newText());
        }, ModalityState.any());
    }

    /** Shows the prompt in the chat panel or through the prompt provider; false when neither is there. */
    private boolean deliverPrompt(@Nullable Consumer<PermissionPrompt> listener, PermissionPrompt prompt) {
        if (listener != null) {
            listener.accept(prompt);
            return true;
        }
        if (project == null || project.isDisposed()) {
            LOG.warn(displayName() + ": no permission UI is available; rejecting '" + prompt.toolName() + "'");
            return false;
        }
        var promptProvider = PermissionPromptProvider.getInstance(project);
        if (promptProvider == null) {
            LOG.warn(displayName() + ": no permission prompt provider is registered; rejecting '"
                + prompt.toolName() + "'");
            return false;
        }
        promptProvider.showPermissionPrompt(prompt.toolCallId(), prompt.toolName(), prompt.arguments(), response -> {
            switch (response) {
                case ALLOW_ONCE -> prompt.allow(VALUE_ALLOW_ONCE);
                case ALLOW_SESSION -> prompt.allow(VALUE_ALLOW_SESSION);
                case ALLOW_ALWAYS -> prompt.allow(VALUE_ALLOW_ALWAYS);
                case DENY -> prompt.deny("Denied by user");
            }
        });
        return true;
    }

    @Nullable
    private JsonObject awaitPermissionDecision(CompletableFuture<JsonObject> decision, String promptId,
                                               String displayName, @Nullable JsonObject params) {
        try {
            JsonObject option = decision.get(120, TimeUnit.SECONDS);
            closeEditApprovalDiffTab(promptId);
            return option;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warn(displayName() + ": interrupted while waiting for permission for '" + displayName + "'", e);
        } catch (ExecutionException | TimeoutException e) {
            LOG.warn(displayName() + ": permission prompt failed for '" + displayName + "'", e);
        }
        closeEditApprovalDiffTab(promptId);
        notifyPermissionRequestExpired(promptId);
        return findDenyOption(params);
    }

    /**
     * Tells the UI a permission request resolved without a user decision (timeout, cancel,
     * failure) so its notification and approval card can be retired. Harmless when no UI
     * is registered or the id is unknown.
     */
    private void notifyPermissionRequestExpired(@NotNull String promptId) {
        if (project == null || project.isDisposed()) return;
        PermissionPromptProvider provider = PermissionPromptProvider.getInstance(project);
        if (provider != null) provider.expirePermissionPrompt(promptId);
    }

    /**
     * Sets {@code autoOpenDiff} on the bubble-context args so the web panel opens the
     * editor-area diff as soon as the approval card appears. Edit-approval contexts only —
     * called under the opt-in setting.
     */
    private static String flagAutoOpenDiff(@NotNull String contextJson) {
        try {
            JsonObject context = JsonParser.parseString(contextJson).getAsJsonObject();
            context.getAsJsonObject("args").addProperty("autoOpenDiff", true);
            return context.toString();
        } catch (Exception e) {
            return contextJson; // malformed context — leave as-is; the card just won't auto-open
        }
    }

    /** Closes the editor-area diff tab opened for a request, if any. Safe for unknown ids. */
    private void closeEditApprovalDiffTab(@NotNull String requestId) {
        if (project == null || project.isDisposed()) return;
        EditApprovalDiffTabs.getInstance(project).close(project, requestId);
    }

    /**
     * The arguments string shown in the permission prompt. Agent-native edit/command
     * approvals get a curated bubble context (question + args with a bounded diff,
     * change stats, and the target path) via {@link AgentPermissionRequests}; anything
     * else falls back to the raw tool-call arguments.
     */
    private String permissionRequestArguments(@Nullable JsonObject toolCall, @Nullable JsonObject params) {
        if (params != null && AgentPermissionRequests.requestKind(params) != null) {
            return AgentPermissionRequests.bubbleContext(params,
                toolCall != null ? getStringOrEmpty(toolCall, "title") : "");
        }
        if (toolCall == null) {
            return "";
        }
        JsonObject arguments = parseToolCallArguments(toolCall);
        if (arguments != null) {
            return arguments.toString();
        }
        return toolCall.has(KEY_CONTENT) && !toolCall.get(KEY_CONTENT).isJsonNull()
            ? toolCall.get(KEY_CONTENT).toString() : "";
    }

    private static boolean isAllowOption(@Nullable JsonObject option) {
        if (option == null) {
            return false;
        }
        String kind = getStringOrEmpty(option, "kind");
        if (kind.isEmpty()) {
            String optionId = permissionOptionId(option);
            kind = optionId != null ? optionId : "";
        }
        return canonicalPermissionKind(kind).startsWith("allow");
    }

    private void notifyApprovedToolCompleted(String toolCallId) {
        Consumer<SessionUpdate> consumer = updateConsumer.get();
        if (consumer != null && !toolCallId.isEmpty()) {
            consumer.accept(new SessionUpdate.ToolCallUpdate(
                toolCallId, SessionUpdate.ToolCallStatus.COMPLETED, null, null, null));
        }
    }

    /**
     * Whether an approved non-MCP permission request needs a synthetic completed update.
     * Most agents emit their own update; subclasses override only for known protocol gaps.
     */
    protected boolean shouldSynthesizeApprovedToolCompletion() {
        return false;
    }

    /**
     * Normalizes a permission option kind so snake_case ({@code allow_once}) and PascalCase
     * ({@code AllowOnce}, used by kotlinx-serialized agents such as Junie) compare equal.
     */
    private static String canonicalPermissionKind(@Nullable String kind) {
        if (kind == null) {
            return "";
        }
        return kind.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(java.util.Locale.ROOT);
    }

    private void respondToPermissionRequest(String requestKey, PendingPermissionRequest pending,
                                            @Nullable JsonObject chosenOption) {
        if (!pendingPermissionRequests.remove(requestKey, pending)) {
            LOG.info(displayName() + ": permission request " + requestKey + " was already cancelled");
            return;
        }

        JsonObject outcome;
        String optionId = permissionOptionId(chosenOption);
        if (optionId == null) {
            outcome = new JsonObject();
            outcome.addProperty(KEY_OUTCOME, "cancelled");
        } else {
            outcome = buildPermissionOutcome(optionId, chosenOption);
        }

        JsonObject result = new JsonObject();
        result.add(KEY_OUTCOME, outcome);
        transport.sendResponse(pending.requestId, result);
    }

    private static List<String> permissionOptionKinds(@Nullable JsonObject params) {
        if (params == null || !params.has(KEY_OPTIONS) || !params.get(KEY_OPTIONS).isJsonArray()) {
            return List.of();
        }
        List<String> kinds = new ArrayList<>();
        for (JsonElement element : params.getAsJsonArray(KEY_OPTIONS)) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject option = element.getAsJsonObject();
            String kind = getStringOrEmpty(option, "kind");
            if (kind.isEmpty()) {
                kind = permissionOptionId(option);
            }
            if (kind != null && !kind.isEmpty()) {
                kinds.add(kind);
            }
        }
        return List.copyOf(kinds);
    }

    @Override
    public void setPermissionRequestListener(@Nullable Consumer<PermissionPrompt> listener) {
        permissionRequestListener.set(listener);
    }

    protected abstract boolean isMcpToolTitle(@NotNull String protocolTitle);

    /**
     * Returns whether the ACP title identifies a tool served by this plugin's AgentBridge MCP server.
     * Generic MCP classification may be broader (for example, Copilot recognizes third-party server prefixes),
     * so permission auto-approval must use this narrower predicate.
     */
    protected boolean isAgentBridgeMcpToolTitle(@NotNull String protocolTitle) {
        return isMcpToolTitle(protocolTitle);
    }

    /**
     * Build the outcome object sent back in the {@code session/request_permission} response.
     * <p>
     * Per ACP spec the outcome is {@code {outcome: "selected", optionId: "<chosen-id>"}}.
     * Override to add agent-specific fields.
     *
     * @param optionId     the chosen option ID (echoed from the request's {@code options} array)
     * @param chosenOption the matching option object from the request params, or {@code null} if not found
     */
    protected JsonObject buildPermissionOutcome(String optionId, @Nullable JsonObject chosenOption) {
        JsonObject outcome = new JsonObject();
        outcome.addProperty(KEY_OUTCOME, VALUE_SELECTED);
        outcome.addProperty(KEY_OPTION_ID, optionId);
        return outcome;
    }

    /**
     * Called when a {@code session/request_permission} arrives, before the response is sent.
     * Override in subclasses to capture tool call arguments for chip correlation (e.g. Junie
     * sends args only in the permission request content, not in the {@code tool_call} update).
     *
     * @param toolCallId     the tool call ID from {@code toolCall.toolCallId}
     * @param toolCallParams the {@code toolCall} sub-object from the permission request params
     */
    protected void onPermissionRequest(@NotNull String toolCallId, @NotNull JsonObject toolCallParams) {
    }

    @Nullable
    static JsonObject findOptionByKind(@Nullable JsonObject params, String kind) {
        if (params == null || !params.has(KEY_OPTIONS) || !params.get(KEY_OPTIONS).isJsonArray()) {
            return null;
        }
        for (JsonElement element : params.getAsJsonArray(KEY_OPTIONS)) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject option = element.getAsJsonObject();
            String wanted = canonicalPermissionKind(kind);
            if (wanted.equals(canonicalPermissionKind(getStringOrEmpty(option, "kind")))
                || kind.equals(permissionOptionId(option))) {
                return option;
            }
        }
        return null;
    }

    @Nullable
    private static String permissionOptionId(@Nullable JsonObject option) {
        if (option == null) {
            return null;
        }
        String optionId = getStringOrEmpty(option, KEY_OPTION_ID);
        if (!optionId.isEmpty()) {
            return optionId;
        }
        String legacyId = getStringOrEmpty(option, "id");
        return legacyId.isEmpty() ? null : legacyId;
    }

    @Nullable
    private static JsonObject findAllowOption(@Nullable JsonObject params, String requestedKind) {
        JsonObject requested = findOptionByKind(params, requestedKind);
        if (requested != null) {
            return requested;
        }

        // Fall back only toward narrower grants: always -> session -> once. A session approval
        // must never be widened into a persistent one.
        if (VALUE_ALLOW_ALWAYS.equals(canonicalPermissionKind(requestedKind))) {
            JsonObject session = findOptionByKind(params, VALUE_ALLOW_SESSION);
            if (session != null) {
                return session;
            }
        }

        // Narrowest option only: an unmatched request never selects a broader (session/always) grant.
        return findOptionByKind(params, VALUE_ALLOW_ONCE);
    }

    @Nullable
    private static JsonObject findFirstOptionWithKindPrefix(@Nullable JsonObject params, String prefix) {
        if (params == null || !params.has(KEY_OPTIONS) || !params.get(KEY_OPTIONS).isJsonArray()) return null;
        for (JsonElement element : params.getAsJsonArray(KEY_OPTIONS)) {
            if (!element.isJsonObject()) continue;
            JsonObject option = element.getAsJsonObject();
            if (option.has("kind") && option.get("kind").getAsString().startsWith(prefix)) {
                return option;
            }
        }
        return null;
    }

    /**
     * Searches the permission request's options array for a deny/reject option.
     * Different agents use different kind values: Copilot CLI sends {@code "reject_once"},
     * while the ACP spec uses {@code "deny_once"}.
     */
    @Nullable
    static JsonObject findDenyOption(@Nullable JsonObject params) {
        for (String kind : List.of(VALUE_DENY_ONCE, VALUE_REJECT_ONCE,
            "deny_always", "reject_always", "deny", "reject")) {
            JsonObject option = findOptionByKind(params, kind);
            if (option != null) {
                return option;
            }
        }
        JsonObject reject = findFirstOptionWithKindPrefix(params, "reject_");
        return reject != null ? reject : findFirstOptionWithKindPrefix(params, "deny_");
    }

    protected void destroyProcess() {
        ClientProcessRegistry.unregister(agentProcess);
        destroyProcessTree(agentProcess);
    }

    static void destroyProcessTree(@Nullable Process process) {
        if (process == null || !process.isAlive()) {
            return;
        }

        ProcessHandle handle = process.toHandle();
        List<ProcessHandle> descendants = handle.descendants().toList();
        for (int i = descendants.size() - 1; i >= 0; i--) {
            descendants.get(i).destroyForcibly();
        }

        handle.destroy();
        try {
            if (!process.waitFor(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                for (int i = descendants.size() - 1; i >= 0; i--) {
                    descendants.get(i).destroyForcibly();
                }
                handle.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            for (int i = descendants.size() - 1; i >= 0; i--) {
                descendants.get(i).destroyForcibly();
            }
            handle.destroyForcibly();
        }
    }
}
