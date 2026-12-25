package com.github.catatafishen.agentbridge.services;

import com.github.catatafishen.agentbridge.BuildInfo;
import com.github.catatafishen.agentbridge.client.AbstractClient;
import com.github.catatafishen.agentbridge.client.BuiltInSlashCommands;
import com.github.catatafishen.agentbridge.client.SlashCommandInfo;
import com.github.catatafishen.agentbridge.psi.PlatformApiCompat;
import com.github.catatafishen.agentbridge.psi.review.AgentEditSession;
import com.github.catatafishen.agentbridge.psi.review.EditApprovalDiffTabs;
import com.github.catatafishen.agentbridge.psi.review.ReviewItem;
import com.github.catatafishen.agentbridge.psi.review.ReviewSessionTopic;
import com.github.catatafishen.agentbridge.services.web.IdeActivitySource;
import com.github.catatafishen.agentbridge.services.web.IdeAppearance;
import com.github.catatafishen.agentbridge.services.web.IdeHistorySource;
import com.github.catatafishen.agentbridge.services.web.IdeProjectFiles;
import com.github.catatafishen.agentbridge.services.web.IdeSettingsSource;
import com.github.catatafishen.agentbridge.services.web.PasswordSafeSessionPersistence;
import com.github.catatafishen.agentbridge.services.web.WebActivityRoutes;
import com.github.catatafishen.agentbridge.services.web.WebAppRoutes;
import com.github.catatafishen.agentbridge.services.web.WebAppearanceRoutes;
import com.github.catatafishen.agentbridge.services.web.WebAuth;
import com.github.catatafishen.agentbridge.services.web.WebChatFeed;
import com.github.catatafishen.agentbridge.services.web.WebCommandRoutes;
import com.github.catatafishen.agentbridge.services.web.WebEventBus;
import com.github.catatafishen.agentbridge.services.web.WebFileRoutes;
import com.github.catatafishen.agentbridge.services.web.WebHistoryRoutes;
import com.github.catatafishen.agentbridge.services.web.WebIcons;
import com.github.catatafishen.agentbridge.services.web.WebNotifier;
import com.github.catatafishen.agentbridge.services.web.WebPairingCodes;
import com.github.catatafishen.agentbridge.services.web.WebPromptRoutes;
import com.github.catatafishen.agentbridge.services.web.WebPushRoutes;
import com.github.catatafishen.agentbridge.services.web.WebReviewRoutes;
import com.github.catatafishen.agentbridge.services.web.WebSessionStore;
import com.github.catatafishen.agentbridge.services.web.WebSettingsRoutes;
import com.github.catatafishen.agentbridge.session.ContextUsageService;
import com.github.catatafishen.agentbridge.session.PastedFiles;
import com.github.catatafishen.agentbridge.settings.ChatWebServerSettings;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import com.intellij.util.concurrency.AppExecutorUtil;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.net.ssl.SSLContext;
import javax.swing.event.ChangeListener;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.ObjIntConsumer;

/**
 * Optional HTTP(S) server that serves the AgentBridge web UI to a browser on the LAN, such as a phone.
 *
 * <p>Every route is behind {@link WebAuth}: a browser must be paired with the code shown on the
 * Web Access settings page before it can read or do anything. The web UI and its versioned API
 * are registered by {@link WebAppRoutes} and the {@code Web*Routes} classes; this class owns the
 * server's lifecycle and TLS, and the action endpoints the chat posts to.</p>
 *
 * <ul>
 *   <li>{@code GET /}: redirects to the web UI at {@code /app}</li>
 *   <li>{@code POST /prompt}, {@code /nudge}, {@code /stop}, {@code /cancel-nudge}, {@code /permission},
 *       {@code /connect}, {@code /disconnect}, {@code /set-model}: chat actions, answered with 204</li>
 *   <li>{@code GET /cert.crt}: the CA certificate, for installing on a device</li>
 *   <li>{@code GET /manifest.json}, {@code /sw.js} and the icons: what installing the UI needs</li>
 * </ul>
 */
@Service(Service.Level.PROJECT)
public final class ChatWebServer implements Disposable {

    private static final Logger LOG = Logger.getInstance(ChatWebServer.class);
    private static final Gson GSON = new Gson();
    private static final String JS_CONTENT_TYPE = "text/javascript; charset=utf-8";
    private static final String MANIFEST_CONTENT_TYPE = "application/manifest+json; charset=utf-8";
    private static final String HDR_CONTENT_TYPE = "Content-Type";
    private static final String HDR_CACHE_CONTROL = "Cache-Control";
    private static final String CACHE_NO_CACHE = "no-cache";
    private static final String BIND_ALL_INTERFACES = "0.0.0.0";
    private static final String GET = "GET";

    private final Project project;
    private HttpsServer httpsServer;
    private HttpServer httpServer;
    private volatile boolean running;
    /**
     * PEM-encoded CA certificate served at {@code /cert.crt} for device installation.
     */
    private volatile String caCertPem;

    private ExecutorService serverExecutor;

    // ── State shown by the web UI ─────────────────────────────────────────────
    private volatile String currentModel = "";
    private final String projectName;
    private volatile boolean agentRunning = false;
    private volatile boolean connected = false;
    private volatile String modelsJson = "[]";
    private volatile String profilesJson = "[]";

    // ── Action callbacks (wired by ChatToolWindowContent) ─────────────────────
    // Set from the EDT, read on the server's threads.
    private final AtomicReference<Consumer<WebPromptRoutes.Prompt>> onSendPrompt = new AtomicReference<>();
    private final AtomicReference<Consumer<String>> onNudge = new AtomicReference<>();
    private final AtomicReference<Runnable> onStop = new AtomicReference<>();
    private final AtomicReference<Consumer<String>> onCancelNudge = new AtomicReference<>();
    /**
     * Permission response: "reqId:deny" / "reqId:once" / "reqId:session"
     */
    private final AtomicReference<Consumer<String>> onPermissionResponse = new AtomicReference<>();
    private final AtomicReference<Runnable> onDisconnect = new AtomicReference<>();
    private final AtomicReference<Consumer<String>> onConnect = new AtomicReference<>();
    private final AtomicReference<BiConsumer<String, String>> onResumeSession = new AtomicReference<>();
    private final AtomicReference<Consumer<String>> onSelectModel = new AtomicReference<>();
    private final AtomicReference<Consumer<String>> onQueue = new AtomicReference<>();
    private final AtomicReference<Consumer<String>> onCancelQueued = new AtomicReference<>();
    /**
     * Called with {@code (reqId, index)} when a question's action button is pressed in a browser.
     */
    private final AtomicReference<ObjIntConsumer<String>> onQuestionAction = new AtomicReference<>();

    private final WebAuth webAuth;
    private final WebAppRoutes webApp;
    private final WebChatFeed chatFeed;
    private final WebReviewRoutes reviewRoutes;
    private final WebActivityRoutes activityRoutes;
    private final WebHistoryRoutes historyRoutes;
    private final WebSettingsRoutes settingsRoutes;
    private final WebPushRoutes pushRoutes;
    private final WebCommandRoutes commandRoutes;
    private final WebAppearanceRoutes appearanceRoutes;
    private final WebPromptRoutes promptRoutes;
    private final WebFileRoutes fileRoutes;
    private final WebNotifier notifier;

    public ChatWebServer(@NotNull Project project) {
        this.project = project;
        projectName = project.getName();
        webAuth = new WebAuth(
            new WebSessionStore(new PasswordSafeSessionPersistence(project.getLocationHash())),
            new WebPairingCodes(),
            this::isHttps);
        WebEventBus events = new WebEventBus();
        WebChatFeed.Scheduler scheduler = (task, delayMillis) -> AppExecutorUtil.getAppScheduledExecutorService()
            .schedule(task, delayMillis, TimeUnit.MILLISECONDS);
        WebPushService push = new WebPushService(project);
        pushRoutes = new WebPushRoutes(push);
        notifier = new WebNotifier(push);
        chatFeed = new WebChatFeed(events, this::isRunning, scheduler, System::currentTimeMillis, notifier::notify);
        webApp = new WebAppRoutes(webAuth, events, this::isRunning, this::buildWebState, chatFeed::snapshot);
        reviewRoutes = new WebReviewRoutes(events, this::isRunning, new SessionReview(project),
            task -> ApplicationManager.getApplication().invokeLater(task));
        project.getMessageBus().connect(this).subscribe(ReviewSessionTopic.TOPIC, reviewRoutes::publish);
        activityRoutes = new WebActivityRoutes(events, this::isRunning, new IdeActivitySource(project), scheduler);
        ChangeListener toolCallListener = e -> activityRoutes.toolCallsChanged();
        LiveToolCallService toolCalls = LiveToolCallService.getInstance(project);
        toolCalls.addChangeListener(toolCallListener);
        Disposer.register(this, () -> toolCalls.removeChangeListener(toolCallListener));
        historyRoutes = new WebHistoryRoutes(new IdeHistorySource(project), new WebHistoryRoutes.Resumer() {
            @Override
            public boolean agentConnected() {
                return connected;
            }

            @Override
            public void resume(@NotNull String profileId, @NotNull String sessionId) {
                BiConsumer<String, String> handler = onResumeSession.get();
                if (handler == null) {
                    LOG.warn("Resume requested from the web UI before the chat tool window registered a handler");
                    return;
                }
                handler.accept(profileId, sessionId);
            }
        });
        settingsRoutes = new WebSettingsRoutes(new IdeSettingsSource(project));
        commandRoutes = new WebCommandRoutes(this::slashCommands);
        appearanceRoutes = new WebAppearanceRoutes(new IdeAppearance(project));
        IdeProjectFiles projectFiles = new IdeProjectFiles(project);
        fileRoutes = new WebFileRoutes(projectFiles);
        promptRoutes = new WebPromptRoutes(new WebPromptRoutes.Host() {
            @Override
            public @NotNull Path attachmentDirectory() throws IOException {
                return PastedFiles.directory(project);
            }

            @Override
            public boolean isProjectFile(@NotNull String path) {
                return projectFiles.file(path) != null;
            }

            @Override
            public void send(@NotNull WebPromptRoutes.Prompt prompt) {
                Consumer<WebPromptRoutes.Prompt> callback = onSendPrompt.get();
                if (callback == null) {
                    LOG.warn("Prompt sent from the web UI before the chat tool window registered a handler");
                    return;
                }
                callback.accept(prompt);
            }
        });
        ContextUsageService.getInstance(project).addChatListener(webApp::publishState, this);
    }

    /**
     * {@link WebReviewRoutes.Review} over the project's {@link AgentEditSession}.
     */
    private record SessionReview(@NotNull Project project) implements WebReviewRoutes.Review {
        private AgentEditSession session() {
            return AgentEditSession.getInstance(project);
        }

        @Override
        public @NotNull List<ReviewItem> items() {
            return session().getReviewItems();
        }

        @Override
        public boolean gateActive() {
            return session().isGateActive();
        }

        @Override
        public @Nullable String currentContent(@NotNull String absolutePath) {
            return session().currentContent(absolutePath);
        }

        @Override
        public void approve(@NotNull String absolutePath) {
            session().acceptFile(absolutePath);
        }

        @Override
        public void unapprove(@NotNull String absolutePath) {
            session().unapproveFile(absolutePath);
        }

        @Override
        public void approveAll() {
            session().acceptAll();
        }

        @Override
        public void revert(@NotNull String absolutePath, @Nullable String reason,
                           AgentEditSession.@NotNull RevertGateAction action) {
            session().revertFile(absolutePath, reason, action);
        }
    }

    /**
     * Where the chat panel reports the conversation for the web UI.
     */
    public @NotNull WebChatFeed getChatFeed() {
        return chatFeed;
    }

    /**
     * The model the agent runs, shown in the web UI.
     */
    public void setCurrentModel(@NotNull String modelId) {
        currentModel = modelId;
        webApp.publishState();
    }

    /**
     * Pairing codes and paired devices, for the Web Access settings page.
     */
    public @NotNull WebAuth getWebAuth() {
        return webAuth;
    }

    public static ChatWebServer getInstance(@NotNull Project project) {
        return PlatformApiCompat.getService(project, ChatWebServer.class);
    }

    // ── Action callbacks (called by ChatToolWindowContent) ─────────────────────

    /**
     * Called with a new prompt, the files uploaded for it and the project files it references.
     */
    public void setOnSendPrompt(Consumer<WebPromptRoutes.Prompt> onSendPrompt) {
        this.onSendPrompt.set(onSendPrompt);
    }

    public void setOnNudge(Consumer<String> onNudge) {
        this.onNudge.set(onNudge);
    }

    public void setOnStop(Runnable onStop) {
        this.onStop.set(onStop);
    }

    public void setOnCancelNudge(Consumer<String> onCancelNudge) {
        this.onCancelNudge.set(onCancelNudge);
    }

    public void setOnPermissionResponse(Consumer<String> onPermissionResponse) {
        this.onPermissionResponse.set(onPermissionResponse);
    }

    public void setOnDisconnect(Runnable onDisconnect) {
        this.onDisconnect.set(onDisconnect);
    }

    public void setOnConnect(Consumer<String> onConnect) {
        this.onConnect.set(onConnect);
    }

    /**
     * Called with {@code (profileId, sessionId)} when the History view asks to continue a session.
     */
    public void setOnResumeSession(BiConsumer<String, String> onResumeSession) {
        this.onResumeSession.set(onResumeSession);
    }

    public void setOnSelectModel(Consumer<String> onSelectModel) {
        this.onSelectModel.set(onSelectModel);
    }

    /**
     * Called with a message to send when the current turn ends.
     */
    public void setOnQueue(Consumer<String> onQueue) {
        this.onQueue.set(onQueue);
    }

    /**
     * Called with the id of a queued message the user took back.
     */
    public void setOnCancelQueued(Consumer<String> onCancelQueued) {
        this.onCancelQueued.set(onCancelQueued);
    }

    public void setOnQuestionAction(ObjIntConsumer<String> onQuestionAction) {
        this.onQuestionAction.set(onQuestionAction);
    }

    // ── State setters (called by ChatToolWindowContent) ───────────────────────

    public void setConnected(boolean value) {
        this.connected = value;
        webApp.publishState();
    }

    public void setAgentRunning(boolean value) {
        agentRunning = value;
        webApp.publishState();
        if (running) notifier.runningChanged(value);
    }

    public void setModelsJson(String json) {
        this.modelsJson = json != null ? json : "[]";
        webApp.publishState();
    }

    public void setProfilesJson(String json) {
        this.profilesJson = json != null ? json : "[]";
        webApp.publishState();
    }

    /**
     * What the web UI needs to draw its shell: which project this is and whether an agent is
     * connected and working.
     */
    private JsonObject buildWebState() {
        JsonObject state = new JsonObject();
        state.addProperty("project", projectName);
        state.addProperty("version", BuildInfo.getVersion());
        state.addProperty("connected", connected);
        // Which agent is connected, by the name the connect card lists it under; empty while none is.
        state.addProperty("agent", connected ? ActiveAgentManager.getInstance(project).getActiveProfile()
            .getDisplayName() : "");
        state.addProperty("running", agentRunning);
        state.addProperty("model", currentModel);
        // Lists of {id, name}: the models the connected agent offers, and the agents to connect to.
        state.add("models", JsonParser.parseString(modelsJson));
        state.add("profiles", JsonParser.parseString(profilesJson));
        // The chat's context window as the title-bar gauge shows it, or null before the agent reports it.
        ContextUsageService.Usage usage = ContextUsageService.getInstance(project).current();
        if (usage == null) {
            state.add("context", JsonNull.INSTANCE);
        } else {
            JsonObject context = new JsonObject();
            context.addProperty("used", usage.used());
            context.addProperty("size", usage.size());
            state.add("context", context);
        }
        return state;
    }

    /**
     * The commands the IDE's prompt editor completes: none until an agent runs, then the plugin's
     * own followed by the agent's.
     */
    private List<SlashCommandInfo> slashCommands() {
        // The non-starting accessor: asking for completions must not launch an agent.
        AbstractClient client = ActiveAgentManager.getInstance(project).getClientIfRunning();
        return client == null ? List.of() : BuiltInSlashCommands.withAgentCommands(client.getAvailableCommandDetails());
    }

    /**
     * Populates profilesJson with all available agent profiles from the IDE.
     */
    private void refreshAvailableProfiles() {
        try {
            List<Map<String, String>> profileList = new ArrayList<>();
            for (AgentProfile p : AgentProfileManager.getInstance().getAllProfiles()) {
                Map<String, String> m = new LinkedHashMap<>();
                m.put("id", p.getId());
                m.put("name", p.getDisplayName());
                profileList.add(m);
            }
            this.profilesJson = GSON.toJson(profileList);
        } catch (Exception e) {
            LOG.warn("[ChatWebServer] Failed to refresh profiles: " + e.getMessage());
            this.profilesJson = "[]";
        }
    }

    /**
     * Tells subscribed devices that agent edits wait for review before the agent can go on.
     */
    public void notifyReviewRequired() {
        if (running) notifier.notify(WebNotifier.Kind.REVIEW);
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    public synchronized void start() throws IOException {
        if (running) return;
        ChatWebServerSettings settings = ChatWebServerSettings.getInstance(project);
        int port = settings.getPort();
        boolean isStatic = settings.isStaticPort();
        boolean https = settings.isHttpsEnabled();

        SSLContext sslContext = https ? createSslContextOrThrow() : null;

        var executor = Executors.newCachedThreadPool();
        serverExecutor = executor;

        bindServers(port, isStatic, https, settings);
        configureAndStartServers(executor, sslContext, https);

        refreshAvailableProfiles();
        running = true;
    }

    private SSLContext createSslContextOrThrow() throws IOException {
        try {
            WebTlsCertificates.Material material = WebTlsCertificates.load();
            caCertPem = material.caCertificatePem();
            return material.context();
        } catch (Exception e) {
            throw new IOException("Failed to create TLS context for Chat Web Server", e);
        }
    }

    private void bindServers(int port, boolean isStatic, boolean https,
                             ChatWebServerSettings settings) throws IOException {
        JdkHttpServerConfig.ensureNoDelay();
        if (isStatic) {
            bindStaticPort(port, https);
        } else {
            bindDynamicPort(port, https, settings);
        }
    }

    private void bindStaticPort(int port, boolean https) throws IOException {
        try {
            if (https) {
                httpsServer = HttpsServer.create(new InetSocketAddress(BIND_ALL_INTERFACES, port), 0);
            }
            httpServer = HttpServer.create(new InetSocketAddress(BIND_ALL_INTERFACES, port + (https ? 1 : 0)), 0);
        } catch (IOException e) {
            cleanupPartialBind();
            throw new IOException("Chat Web Server port " + port + " is already in use. "
                + "Disable 'Static Port' in settings to allow automatic port allocation, "
                + "or free port " + port + " and try again.", e);
        }
    }

    private void bindDynamicPort(int port, boolean https,
                                 ChatWebServerSettings settings) throws IOException {
        IOException lastError = null;
        for (int attempt = 0; attempt < 10; attempt++) {
            int tryPort = port + attempt;
            try {
                if (https) {
                    httpsServer = HttpsServer.create(new InetSocketAddress(BIND_ALL_INTERFACES, tryPort), 0);
                }
                httpServer = HttpServer.create(new InetSocketAddress(BIND_ALL_INTERFACES, tryPort + (https ? 1 : 0)), 0);
                if (attempt > 0) settings.setPort(tryPort);
                return;
            } catch (IOException e) {
                cleanupPartialBind();
                lastError = e;
            }
        }
        boolean bound = https ? (httpsServer != null && httpServer != null) : httpServer != null;
        if (!bound) throw new IOException("Cannot bind Chat Web Server to any port near " + port, lastError);
    }

    private void cleanupPartialBind() {
        if (httpsServer != null) {
            httpsServer.stop(0);
            httpsServer = null;
        }
        if (httpServer != null) {
            httpServer.stop(0);
            httpServer = null;
        }
    }

    private void configureAndStartServers(ExecutorService executor, SSLContext sslContext,
                                          boolean https) {
        httpServer.setExecutor(executor);
        if (https) {
            registerContexts(httpsServer);
            httpsServer.setHttpsConfigurator(new HttpsConfigurator(sslContext) {
                @Override
                public void configure(HttpsParameters params) {
                    params.setSSLParameters(sslContext.getDefaultSSLParameters());
                }
            });
            httpsServer.setExecutor(executor);
            httpsServer.start();

            registerCertOnlyContext(httpServer);
            httpServer.start();
            LOG.info("[ChatWebServer] started (HTTPS:" + httpsServer.getAddress().getPort()
                + " + cert-HTTP:" + httpServer.getAddress().getPort()
                + ") for project: " + project.getBasePath());
        } else {
            registerContexts(httpServer);
            httpServer.start();
            LOG.info("[ChatWebServer] started (HTTP:" + httpServer.getAddress().getPort()
                + ") for project: " + project.getBasePath());
        }
    }

    /**
     * Registers a route behind the authentication filter. Every route goes through here so that
     * none can be added without it; the filter itself lets the public paths through.
     */
    private void route(HttpServer server, String path, HttpHandler handler) {
        server.createContext(path, handler).getFilters().add(webAuth.filter());
    }

    private void registerContexts(HttpServer server) {
        WebAppRoutes.Registrar registrar = (path, handler) -> route(server, path, handler);
        webApp.register(registrar);
        reviewRoutes.register(registrar);
        activityRoutes.register(registrar);
        historyRoutes.register(registrar);
        settingsRoutes.register(registrar);
        pushRoutes.register(registrar);
        commandRoutes.register(registrar);
        appearanceRoutes.register(registrar);
        promptRoutes.register(registrar);
        fileRoutes.register(registrar);
        WebIcons.register(registrar);
        route(server, "/", ChatWebServer::handleRoot);
        route(server, "/manifest.json", ex -> serveClasspath(ex, "/chat/manifest.json", MANIFEST_CONTENT_TYPE));
        route(server, "/sw.js", ex -> serveClasspath(ex, "/chat/sw.js", JS_CONTENT_TYPE));
        route(server, "/cert.crt", this::handleCert);
        registerChatActions(registrar);
    }

    private void registerChatActions(WebAppRoutes.Registrar registrar) {
        textAction(registrar, "/nudge", "text", onNudge);
        textAction(registrar, "/cancel-nudge", "id", onCancelNudge);
        textAction(registrar, "/connect", "profileId", onConnect);
        textAction(registrar, "/set-model", "modelId", onSelectModel);
        textAction(registrar, "/queue", "text", onQueue);
        textAction(registrar, "/cancel-queued", "id", onCancelQueued);
        registrar.route("/question-action", ex -> handleAction(ex, body -> {
            String reqId = jsonString(body, "reqId");
            Integer index = jsonIndex(body);
            ObjIntConsumer<String> callback = onQuestionAction.get();
            if (reqId != null && index != null && callback != null) callback.accept(reqId, index);
        }));
        runAction(registrar, "/stop", onStop);
        runAction(registrar, "/disconnect", onDisconnect);
        registrar.route("/permission", ex -> handleAction(ex, body -> {
            String reqId = jsonString(body, "reqId");
            String response = jsonString(body, "response");
            Consumer<String> callback = onPermissionResponse.get();
            if (reqId != null && response != null && callback != null) {
                // Close the editor diff tab opened for this request, if one was auto-opened.
                EditApprovalDiffTabs.getInstance(project).close(project, reqId);
                callback.accept(reqId + ":" + response);
            }
        }));
    }

    /**
     * An action whose body names one non-empty string field, handed to the callback.
     */
    private static void textAction(WebAppRoutes.Registrar registrar, String path, String field,
                                   AtomicReference<Consumer<String>> callback) {
        registrar.route(path, ex -> handleAction(ex, body -> {
            String value = jsonString(body, field);
            Consumer<String> target = callback.get();
            if (value != null && !value.isEmpty() && target != null) target.accept(value);
        }));
    }

    /**
     * An action that takes no arguments.
     */
    private static void runAction(WebAppRoutes.Registrar registrar, String path, AtomicReference<Runnable> callback) {
        registrar.route(path, ex -> handleAction(ex, body -> {
            Runnable target = callback.get();
            if (target != null) target.run();
        }));
    }

    private void registerCertOnlyContext(HttpServer server) {
        route(server, "/cert.crt", this::handleCert);
    }

    public synchronized void stop() {
        if (!running) return;
        if (httpsServer != null) {
            httpsServer.stop(0);
            httpsServer = null;
        }
        if (httpServer != null) {
            httpServer.stop(0);
            httpServer = null;
        }
        running = false;
        if (serverExecutor != null) {
            serverExecutor.shutdownNow();
            serverExecutor = null;
        }
        LOG.info("[ChatWebServer] stopped for project: " + project.getBasePath());
    }

    public boolean isRunning() {
        return running;
    }

    public int getPort() {
        if (httpsServer != null) return httpsServer.getAddress().getPort();
        if (httpServer != null) return httpServer.getAddress().getPort();
        return 0;
    }

    /**
     * Returns the port where the HTTP server is listening (for cert downloads).
     * When HTTPS is enabled this is always a separate port from the main server.
     */
    public int getHttpCertPort() {
        if (httpServer != null) return httpServer.getAddress().getPort();
        return getPort();
    }

    /**
     * Returns {@code true} if the running server is HTTPS, {@code false} if HTTP.
     */
    public boolean isHttps() {
        return httpsServer != null;
    }

    /**
     * Returns the primary LAN IPv4 address, or {@code null} if none is found.
     */
    public static @Nullable String getLanIp() {
        List<String> ips = WebTlsCertificates.localIpv4Addresses();
        return ips.isEmpty() ? null : ips.getFirst();
    }

    @Override
    public void dispose() {
        stop();
    }

    // ── Handlers ─────────────────────────────────────────────────────────────

    private void handleCert(HttpExchange exchange) throws IOException {
        if (!GET.equals(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return;
        }
        String pem = caCertPem;
        if (pem == null) {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
            return;
        }
        byte[] pemBytes = pem.getBytes(StandardCharsets.UTF_8);
        try {
            // Serve as PEM — Android's CA certificate installer requires PEM format.
            // Serving raw DER triggers Android's VPN/app-cert installer which asks for a private key.
            exchange.getResponseHeaders().set(HDR_CONTENT_TYPE, "application/x-pem-file");
            exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"agentbridge-ca.pem\"");
            exchange.getResponseHeaders().set(HDR_CACHE_CONTROL, CACHE_NO_CACHE);
            exchange.sendResponseHeaders(200, pemBytes.length);
            exchange.getResponseBody().write(pemBytes);
        } catch (Exception e) {
            LOG.warn("[ChatWebServer] Failed to serve certificate", e);
            exchange.sendResponseHeaders(500, -1);
        }
        exchange.close();
    }

    /**
     * {@code /} matches every path no other route claims: the root itself goes to the web UI, and
     * anything else does not exist.
     */
    private static void handleRoot(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!"/".equals(exchange.getRequestURI().getPath())) {
                exchange.sendResponseHeaders(404, -1);
            } else if (!GET.equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, -1);
            } else {
                exchange.getResponseHeaders().set("Location", WebAppRoutes.APP_PATH);
                exchange.sendResponseHeaders(302, -1);
            }
        }
    }

    private static void handleAction(HttpExchange exchange, Consumer<String> handler) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return;
        }
        try {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            handler.accept(body);
            exchange.sendResponseHeaders(204, -1);
        } catch (Exception e) {
            LOG.warn("[ChatWebServer] action handler error", e);
            exchange.sendResponseHeaders(500, -1);
        }
        exchange.close();
    }

    private void serveClasspath(HttpExchange exchange, String resourcePath, String contentType) throws IOException {
        if (!GET.equals(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return;
        }
        try (InputStream is = getClass().getResourceAsStream(resourcePath)) {
            if (is == null) {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            byte[] bytes = is.readAllBytes();
            exchange.getResponseHeaders().set(HDR_CONTENT_TYPE, contentType);
            exchange.getResponseHeaders().set(HDR_CACHE_CONTROL, CACHE_NO_CACHE);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }

    static @Nullable String jsonString(String body, String key) {
        try {
            var map = GSON.fromJson(body, Map.class);
            Object v = map.get(key);
            return v != null ? v.toString() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The body's {@code index} field when it is a non-negative whole number, else null.
     */
    static @Nullable Integer jsonIndex(String body) {
        try {
            JsonElement root = JsonParser.parseString(body);
            if (!root.isJsonObject()) return null;
            JsonElement field = root.getAsJsonObject().get("index");
            if (field == null || !field.isJsonPrimitive() || !field.getAsJsonPrimitive().isNumber()) return null;
            int index = field.getAsBigDecimal().intValueExact();
            return index >= 0 ? index : null;
        } catch (JsonParseException | ArithmeticException | NumberFormatException e) {
            return null;
        }
    }
}
