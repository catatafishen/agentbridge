package com.github.catatafishen.agentbridge.services;

import com.github.catatafishen.agentbridge.BuildInfo;
import com.github.catatafishen.agentbridge.client.nested.NestedSessionPolicy;
import com.github.catatafishen.agentbridge.memory.MemoryService;
import com.github.catatafishen.agentbridge.memory.MemorySettings;
import com.github.catatafishen.agentbridge.memory.layers.EssentialStoryLayer;
import com.github.catatafishen.agentbridge.memory.layers.IdentityLayer;
import com.github.catatafishen.agentbridge.memory.store.MemoryStore;
import com.github.catatafishen.agentbridge.psi.McpErrorCode;
import com.github.catatafishen.agentbridge.psi.PsiBridgeService;
import com.github.catatafishen.agentbridge.psi.ToolError;
import com.github.catatafishen.agentbridge.psi.ToolImage;
import com.github.catatafishen.agentbridge.psi.ToolResult;
import com.github.catatafishen.agentbridge.psi.ToolTimeoutDialog;
import com.github.catatafishen.agentbridge.psi.review.AgentEditSession;
import com.github.catatafishen.agentbridge.psi.tools.quality.PendingPopupService;
import com.github.catatafishen.agentbridge.psi.tools.quality.PopupGateLogic;
import com.github.catatafishen.agentbridge.services.hooks.HookExecutor;
import com.github.catatafishen.agentbridge.services.hooks.HookPipeline;
import com.github.catatafishen.agentbridge.services.hooks.HookRegistry;
import com.github.catatafishen.agentbridge.services.hooks.HookStageResult;
import com.github.catatafishen.agentbridge.services.hooks.ToolHookConfig;
import com.github.catatafishen.agentbridge.session.db.ConversationService;
import com.github.catatafishen.agentbridge.session.db.ToolCallStatsEnrichment;
import com.github.catatafishen.agentbridge.settings.ChatInputSettings;
import com.github.catatafishen.agentbridge.settings.InstructionBuilder;
import com.github.catatafishen.agentbridge.settings.McpServerSettings;
import com.github.catatafishen.agentbridge.settings.McpToolFilter;
import com.github.catatafishen.agentbridge.settings.StartupInstructionsSettings;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Handles MCP (Model Context Protocol) JSON-RPC messages.
 * Translates between MCP protocol and the PsiBridgeService tool handlers.
 */
public final class McpProtocolHandler {
    private static final Logger LOG = Logger.getInstance(McpProtocolHandler.class);
    private static final Gson GSON = new GsonBuilder().create();

    private static final String STAGE_PERMISSION = "permission";
    private static final String STAGE_PRE = "pre";
    private static final String STAGE_SUCCESS = "success";
    private static final String STAGE_FAILURE = "failure";
    private static final String STAGE_HOOK_CHAIN = "hook-chain";
    private static final String OUTCOME_ERROR = "error";
    private static final String OUTCOME_MODIFIED = "modified";

    /**
     * Hard cap on tool result size. Keeps output below client-side truncation thresholds.
     */
    private static final int MAX_RESULT_CHARS = 16_000;
    private static final int RESOURCE_PAGE_SIZE = 200;
    private static final int RESOURCE_NOT_FOUND_ERROR = -32002;

    private static final String SERVER_NAME = "agentbridge";
    private static final String SERVER_VERSION = BuildInfo.getVersion();
    private static final String PROTOCOL_VERSION = "2025-11-25";
    private static final java.util.List<String> SUPPORTED_PROTOCOL_VERSIONS =
        java.util.List.of(PROTOCOL_VERSION, "2025-06-18", "2025-03-26", "2024-11-05");
    private static final String PROTOCOL_VERSION_STATELESS = "2026-07-28";
    private static final java.util.List<String> ALL_PROTOCOL_VERSIONS =
        java.util.List.of(PROTOCOL_VERSION_STATELESS, PROTOCOL_VERSION, "2025-06-18", "2025-03-26", "2024-11-05");

    static boolean isSupportedProtocolVersion(@Nullable String version) {
        return version != null && ALL_PROTOCOL_VERSIONS.contains(version);
    }

    static List<String> supportedProtocolVersions() {
        return ALL_PROTOCOL_VERSIONS;
    }

    private static final String KEY_RESULT = "result";
    private static final String KEY_VERSION = "version";
    private static final String KEY_PROTOCOL_VERSION = "protocolVersion";
    private static final String META_PROTOCOL_VERSION = "io.modelcontextprotocol/protocolVersion";
    private static final String META_CLIENT_INFO = "io.modelcontextprotocol/clientInfo";
    private static final String META_SERVER_INFO = "io.modelcontextprotocol/serverInfo";
    private static final int ERROR_UNSUPPORTED_PROTOCOL_VERSION = -32022;
    private static final String STARTUP_INSTRUCTIONS_URI = "resource://default-startup-instructions.md";
    private static final String STARTUP_INSTRUCTIONS = loadInstructions();
    private static final String RESOURCES_CURSOR_PREFIX = "resources:";
    private static final String RESOURCE_TEMPLATES_CURSOR_PREFIX = "resourceTemplates:";

    private static final String KEY_PARAMS = "params";
    private static final String KEY_CURSOR = "cursor";
    private static final String KEY_DESCRIPTION = "description";
    private static final String KEY_RESOURCE = "resource";
    private static final String MSG_RESOURCE_NOT_FOUND = "Resource not found";
    private static final String MIME_TEXT_MARKDOWN = "text/markdown";
    private static final String KEY_MIME_TYPE = "mimeType";
    private static final String KEY_META = "_meta";
    private static final String KEY_JSONRPC = "jsonrpc";

    private final Project project;

    /**
     * Prevents multiple concurrent timeout dialogs. If a dialog is already active
     * (another tool timed out at the same time), subsequent timeouts skip the dialog
     * and wait indefinitely so the user is not bombarded with stacked modals.
     */
    private final AtomicBoolean timeoutDialogActive = new AtomicBoolean(false);

    /**
     * The name of the connected agent, extracted from the MCP {@code initialize}
     * request's {@code clientInfo.name} field. {@code null} until the first
     * {@code initialize} handshake completes.
     */
    private volatile @Nullable String connectedAgentName;

    public McpProtocolHandler(@NotNull Project project) {
        this.project = project;
    }

    /**
     * Returns the name of the agent that connected via MCP {@code initialize}, or {@code null} if no agent
     * has connected yet.
     *
     * <p>A stateless request carries its client's name with it and has no session to remember it in, so
     * while one is being handled (including its hooks, which run on the same thread) the name bound to the
     * thread by {@link McpCallContext#setClientName} wins. Reading a handler-wide field instead would
     * let a concurrent client overwrite it and misattribute this client's commits.</p>
     */
    public @Nullable String getConnectedAgentName() {
        String requestScoped = McpCallContext.currentClientName();
        return requestScoped != null ? requestScoped : connectedAgentName;
    }

    /**
     * Handles a JSON-RPC request and returns a JSON-RPC response.
     * Returns null for notifications (no id field).
     */
    public String handleMessage(String messageJson) {
        return handleMessage(messageJson, legacySessionKey());
    }

    /**
     * Handles a request inside an explicit transport-session ownership boundary.
     */
    public String handleMessage(
        @NotNull String messageJson,
        @NotNull String sessionKey
    ) {
        try {
            JsonObject msg = JsonParser.parseString(messageJson).getAsJsonObject();
            String method = msg.has("method") ? msg.get("method").getAsString() : null;
            if (method == null) return null;

            JsonObject statelessMeta = statelessMeta(msg);
            if (statelessMeta != null) {
                JsonObject versionError = validateStatelessVersion(msg, statelessMeta);
                if (versionError != null) return msg.has("id") ? GSON.toJson(versionError) : null;
            }
            boolean stateless = statelessMeta != null;
            // Bind this request's client name to the thread, never to a handler-wide field: stateless
            // clients share one handler, so a field would be overwritten by whichever client spoke last.
            McpCallContext.setClientName(stateless ? statelessClientName(statelessMeta) : null);
            try {
                return dispatchMessage(msg, method, sessionKey, stateless);
            } finally {
                McpCallContext.clearClientName();
            }
        } catch (com.google.gson.JsonSyntaxException | com.google.gson.JsonIOException e) {
            // Malformed input from client — warn, not error (this is a caller mistake, not a server fault)
            LOG.warn("MCP protocol error: malformed JSON from client", e);
            return GSON.toJson(makeErrorResponse(JsonNull.INSTANCE, -32700, "Parse error: " + e.getMessage()));
        } catch (Exception e) {
            LOG.error("MCP protocol error processing request", e);
            return GSON.toJson(makeErrorResponse(null, -32603, "Internal error: " + e.getClass().getSimpleName() + ": " + e.getMessage()));
        }
    }

    private @Nullable String dispatchMessage(JsonObject msg, String method, String sessionKey, boolean stateless) {
        JsonObject result = switch (method) {
            case "server/discover" -> handleServerDiscover(msg);
            case "initialize" -> handleInitialize(msg, sessionKey);
            case "tools/list" -> handleToolsList(msg, sessionKey);
            case "tools/call" -> handleToolsCall(msg, sessionKey);
            case "resources/list" -> handleResourcesList(msg);
            case "resources/templates/list" -> handleResourceTemplatesList(msg);
            case "resources/read" -> handleResourcesRead(msg);
            case "ping" -> stateless
                ? respondError(msg, -32601, "Method not found: " + method)
                : respondResult(msg, new JsonObject());
            default -> respondError(msg, -32601, "Method not found: " + method);
        };

        if (!msg.has("id")) return null;
        if (stateless) applyStatelessDecoration(method, result);
        return GSON.toJson(result);
    }

    /**
     * Returns the request's {@code params._meta} if it opts in to the stateless 2026-07-28 model
     * (i.e. carries {@code io.modelcontextprotocol/protocolVersion}), otherwise null.
     */
    private static @Nullable JsonObject statelessMeta(JsonObject msg) {
        if (!msg.has(KEY_PARAMS) || !msg.get(KEY_PARAMS).isJsonObject()) return null;
        JsonObject params = msg.getAsJsonObject(KEY_PARAMS);
        if (!params.has(KEY_META) || !params.get(KEY_META).isJsonObject()) return null;
        JsonObject meta = params.getAsJsonObject(KEY_META);
        return meta.has(META_PROTOCOL_VERSION) ? meta : null;
    }

    private static @Nullable JsonObject validateStatelessVersion(JsonObject msg, JsonObject meta) {
        JsonElement v = meta.get(META_PROTOCOL_VERSION);
        String version = v != null && v.isJsonPrimitive() ? v.getAsString() : null;
        if (version != null && ALL_PROTOCOL_VERSIONS.contains(version)) return null;
        JsonObject response = respondError(msg, ERROR_UNSUPPORTED_PROTOCOL_VERSION,
            "Unsupported protocol version: " + version);
        JsonObject data = new JsonObject();
        JsonArray supported = new JsonArray();
        ALL_PROTOCOL_VERSIONS.forEach(supported::add);
        data.add("supported", supported);
        response.getAsJsonObject(OUTCOME_ERROR).add("data", data);
        return response;
    }

    /**
     * The client's display name from the request's {@code clientInfo}, or null when it sent none.
     */
    private static @Nullable String statelessClientName(@NotNull JsonObject meta) {
        if (!meta.has(META_CLIENT_INFO) || !meta.get(META_CLIENT_INFO).isJsonObject()) return null;
        JsonObject info = meta.getAsJsonObject(META_CLIENT_INFO);
        if (!info.has("name") || !info.get("name").isJsonPrimitive()) return null;
        return info.get("name").getAsString();
    }

    private JsonObject handleServerDiscover(JsonObject msg) {
        JsonObject result = new JsonObject();
        JsonArray versions = new JsonArray();
        ALL_PROTOCOL_VERSIONS.forEach(versions::add);
        result.add("supportedVersions", versions);
        result.add("capabilities", buildCapabilities());
        result.add("serverInfo", buildServerInfo());
        result.addProperty("instructions", buildInstructions());
        return respondResult(msg, result);
    }

    /**
     * Adds 2026-07-28 result fields: {@code resultType}, cache hints on list/read results, and
     * {@code _meta} server info; and maps the legacy resource-not-found code to -32602.
     */
    private void applyStatelessDecoration(String method, JsonObject response) {
        if (response.has(OUTCOME_ERROR)) {
            JsonObject error = response.getAsJsonObject(OUTCOME_ERROR);
            if (error.has("code") && error.get("code").getAsInt() == RESOURCE_NOT_FOUND_ERROR) {
                error.addProperty("code", -32602);
            }
            return;
        }
        if (!response.has(KEY_RESULT) || !response.get(KEY_RESULT).isJsonObject()) return;
        JsonObject result = response.getAsJsonObject(KEY_RESULT);
        if (!result.has("resultType")) result.addProperty("resultType", "complete");
        switch (method) {
            case "server/discover", "tools/list", "resources/list", "resources/templates/list", "resources/read" -> {
                result.addProperty("ttlMs", 0);
                result.addProperty("cacheScope", "private");
            }
            default -> { /* no cache hints */ }
        }
        JsonObject meta = result.has(KEY_META) && result.get(KEY_META).isJsonObject()
            ? result.getAsJsonObject(KEY_META) : new JsonObject();
        JsonObject serverInfo = new JsonObject();
        serverInfo.addProperty("name", SERVER_NAME);
        serverInfo.addProperty(KEY_VERSION, SERVER_VERSION);
        meta.add(META_SERVER_INFO, serverInfo);
        result.add(KEY_META, meta);
    }

    private JsonObject buildServerInfo() {
        JsonObject serverInfo = new JsonObject();
        String projectName = project.getName();
        serverInfo.addProperty("name", SERVER_NAME + " (" + projectName + ")");
        serverInfo.addProperty(KEY_VERSION, SERVER_VERSION);
        serverInfo.addProperty(KEY_DESCRIPTION, "Code Intelligence tools for IntelliJ IDEA — project: " + projectName);
        return serverInfo;
    }

    private static JsonObject buildCapabilities() {
        JsonObject capabilities = new JsonObject();
        JsonObject toolsCap = new JsonObject();
        // Sent when custom MCP servers are switched on or off (McpHttpServer.broadcastToAgents).
        toolsCap.addProperty("listChanged", true);
        capabilities.add("tools", toolsCap);
        JsonObject resourcesCap = new JsonObject();
        resourcesCap.addProperty("listChanged", false);
        capabilities.add("resources", resourcesCap);
        return capabilities;
    }

    private JsonObject handleInitialize(JsonObject msg, @NotNull String sessionKey) {
        // Extract connected agent identity from clientInfo (MCP spec). A nested session's agent does not count:
        // the name is handler-wide and hooks use it to attribute commits to the chat's agent.
        JsonObject params = msg.has(KEY_PARAMS) ? msg.getAsJsonObject(KEY_PARAMS) : null;
        if (params != null && params.has("clientInfo") && !NestedSessionPolicy.isNestedSessionKey(sessionKey)) {
            JsonObject clientInfo = params.getAsJsonObject("clientInfo");
            if (clientInfo.has("name")) {
                connectedAgentName = clientInfo.get("name").getAsString();
                LOG.info("[MCP] connected agent: " + connectedAgentName);
            }
        }

        JsonObject result = new JsonObject();
        String requested = params != null && params.has(KEY_PROTOCOL_VERSION) && params.get(KEY_PROTOCOL_VERSION).isJsonPrimitive()
            ? params.get(KEY_PROTOCOL_VERSION).getAsString() : null;
        String negotiated = requested != null && SUPPORTED_PROTOCOL_VERSIONS.contains(requested)
            ? requested : PROTOCOL_VERSION;
        result.addProperty(KEY_PROTOCOL_VERSION, negotiated);
        result.add("capabilities", buildCapabilities());
        result.add("serverInfo", buildServerInfo());
        result.addProperty("instructions", buildInstructions());

        return respondResult(msg, result);
    }

    private @NotNull String buildInstructions() {
        String startupInstructions = getStartupInstructions();
        String memoryContext = buildMemoryContext();
        if (memoryContext.isEmpty()) {
            return startupInstructions;
        }
        return startupInstructions + "\n\n" + memoryContext;
    }

    private @NotNull String buildMemoryContext() {
        try {
            if (!MemorySettings.getInstance(project).isEnabled()) {
                return "";
            }

            MemoryService memoryService = MemoryService.getInstance(project);
            // getStore() triggers lazy initialization — don't check isActive() first,
            // as that reads the pre-init `initialized` flag and would always return false
            // on the first call (e.g., during MCP initialize).
            MemoryStore store = memoryService.getStore();
            if (store == null || store.getDrawerCount() == 0) {
                return "";
            }

            String wing = memoryService.getEffectiveWing();
            StringBuilder sb = new StringBuilder("---\n\nSEMANTIC MEMORY (auto-injected at session start):\n\n");

            IdentityLayer identity = new IdentityLayer(project);
            String identityContent = identity.render(wing, null);
            if (!identityContent.isEmpty()) {
                sb.append(identityContent).append("\n\n");
            }

            EssentialStoryLayer essentialStory = new EssentialStoryLayer(store);
            String storyContent = essentialStory.render(wing, null);
            if (!storyContent.isEmpty()) {
                sb.append(storyContent).append("\n\n");
            }

            sb.append("Memory tools: memory_search (semantic recall), memory_recall (room-filtered), ")
                .append("memory_store (save fact), memory_status (stats), ")
                .append("memory_kg_query / memory_kg_add / memory_kg_timeline (knowledge graph).");

            return sb.toString();
        } catch (Exception e) {
            LOG.warn("Failed to build memory context for MCP init", e);
            return "";
        }
    }

    private static @NotNull String getStartupInstructions() {
        var application = ApplicationManager.getApplication();
        if (application == null) {
            return STARTUP_INSTRUCTIONS;
        }
        var settings = application.getService(StartupInstructionsSettings.class);
        return settings == null ? STARTUP_INSTRUCTIONS : settings.getInstructions();
    }

    private static String loadInstructions() {
        try (java.io.InputStream is = McpProtocolHandler.class.getResourceAsStream("/default-startup-instructions.md")) {
            if (is != null) {
                return InstructionBuilder.build(new String(is.readAllBytes(), StandardCharsets.UTF_8));
            }
            LOG.warn("Resource /default-startup-instructions.md not found in classpath for MCP initialize");
        } catch (IOException e) {
            LOG.error("Failed to read /default-startup-instructions.md from classpath for MCP initialize", e);
        }
        return InstructionBuilder.buildDefault();
    }

    private JsonObject handleToolsList(JsonObject msg, @NotNull String sessionKey) {
        // Ensure PsiBridgeService is initialized before listing tools
        PsiBridgeService.getInstance(project);

        McpServerSettings settings = McpServerSettings.getInstance(project);
        settings.ensureDefaultsApplied();
        List<ToolDefinition> enabledTools = McpToolFilter.getEnabledTools(settings, project);
        // A nested session is not offered the tools nobody can answer (handleToolsCall refuses them as well).
        JsonArray tools = new JsonArray();
        for (ToolDefinition entry : enabledTools) {
            if (NestedSessionPolicy.isForbidden(sessionKey, entry.id())) {
                continue;
            }
            JsonObject tool = new JsonObject();
            tool.addProperty("name", entry.id());
            tool.addProperty(KEY_DESCRIPTION, entry.description());
            JsonObject schema = entry.effectiveInputSchema();
            tool.add("inputSchema", schema != null ? schema : new JsonObject());
            tool.add("annotations", entry.mcpAnnotations());
            tools.add(tool);
        }

        JsonObject result = new JsonObject();
        result.add("tools", tools);
        return respondResult(msg, result);
    }

    private JsonObject handleResourcesList(JsonObject msg) {
        return buildPagedResourceResponse(msg, RESOURCES_CURSOR_PREFIX, buildResourceEntries(), "resources");
    }

    private JsonObject handleResourceTemplatesList(JsonObject msg) {
        JsonObject template = new JsonObject();
        template.addProperty("uriTemplate", "file:///{path}");
        template.addProperty("name", "Project Files");
        template.addProperty("title", "Project Files");
        template.addProperty(KEY_DESCRIPTION, "Access files in the current project directory");
        template.addProperty(KEY_MIME_TYPE, "application/octet-stream");
        return buildPagedResourceResponse(msg, RESOURCE_TEMPLATES_CURSOR_PREFIX, List.of(template), "resourceTemplates");
    }

    private static JsonObject buildPagedResourceResponse(JsonObject msg,
                                                         String cursorPrefix,
                                                         List<JsonObject> items,
                                                         String itemKey) {
        JsonObject params = msg.has(KEY_PARAMS) ? msg.getAsJsonObject(KEY_PARAMS) : new JsonObject();
        int offset;
        try {
            offset = parseCursorOffset(params.has(KEY_CURSOR) ? params.get(KEY_CURSOR) : null, cursorPrefix);
        } catch (InvalidCursorException e) {
            return respondError(msg, -32602, e.getMessage());
        }

        JsonArray page = new JsonArray();
        int endExclusive = Math.min(items.size(), offset + RESOURCE_PAGE_SIZE);
        for (int i = offset; i < endExclusive; i++) {
            page.add(items.get(i));
        }

        JsonObject result = new JsonObject();
        result.add(itemKey, page);
        if (endExclusive < items.size()) {
            result.addProperty("nextCursor", encodeCursor(cursorPrefix, endExclusive));
        }
        return respondResult(msg, result);
    }

    private JsonObject handleResourcesRead(JsonObject msg) {
        JsonObject params = msg.has(KEY_PARAMS) ? msg.getAsJsonObject(KEY_PARAMS) : new JsonObject();
        String uri = null;
        if (params.has("uri") && !params.get("uri").isJsonNull()) {
            uri = params.get("uri").getAsString();
        } else if (params.has(KEY_RESOURCE) && params.get(KEY_RESOURCE).isJsonObject()) {
            JsonObject resource = params.getAsJsonObject(KEY_RESOURCE);
            if (resource.has("uri") && !resource.get("uri").isJsonNull()) {
                uri = resource.get("uri").getAsString();
            }
        }

        if (uri == null || uri.isEmpty()) {
            return respondError(msg, -32602, "Missing resource URI");
        }

        ResourceReadResult readResult = readResource(uri);
        if (readResult.errorCode() != null) {
            String errorMessage = readResult.errorMessage() != null ? readResult.errorMessage() : MSG_RESOURCE_NOT_FOUND;
            if (RESOURCE_NOT_FOUND_ERROR == readResult.errorCode()) {
                return respondResourceNotFound(msg, uri, errorMessage);
            }
            return respondError(msg, readResult.errorCode(), errorMessage);
        }

        JsonArray contents = new JsonArray();
        contents.add(readResult.content());

        JsonObject result = new JsonObject();
        result.add("contents", contents);
        return respondResult(msg, result);
    }

    @NotNull
    private List<JsonObject> buildResourceEntries() {
        JsonObject resource = new JsonObject();
        resource.addProperty("uri", STARTUP_INSTRUCTIONS_URI);
        resource.addProperty("name", "default-startup-instructions");
        resource.addProperty("title", "Default Startup Instructions");
        resource.addProperty(KEY_DESCRIPTION, "Default startup instructions injected during initialize");
        resource.addProperty(KEY_MIME_TYPE, MIME_TEXT_MARKDOWN);
        return List.of(resource);
    }

    @NotNull
    private ResourceReadResult readResource(@NotNull String uri) {
        if (STARTUP_INSTRUCTIONS_URI.equals(uri)) {
            JsonObject content = new JsonObject();
            content.addProperty("uri", STARTUP_INSTRUCTIONS_URI);
            content.addProperty(KEY_MIME_TYPE, MIME_TEXT_MARKDOWN);
            content.addProperty("text", STARTUP_INSTRUCTIONS);
            return ResourceReadResult.success(content);
        }

        if (!uri.startsWith("file:")) {
            return ResourceReadResult.notFound();
        }

        Path projectRoot = getProjectRoot();
        if (projectRoot == null) {
            return ResourceReadResult.notFound();
        }

        Path path;
        try {
            path = Paths.get(new URI(uri)).toAbsolutePath().normalize();
        } catch (URISyntaxException | InvalidPathException e) {
            return ResourceReadResult.error(-32602, "Invalid resource URI: " + uri);
        }

        Path normalizedRoot = projectRoot.toAbsolutePath().normalize();
        if (!path.startsWith(normalizedRoot) || !Files.exists(path) || !Files.isRegularFile(path)) {
            return ResourceReadResult.notFound();
        }

        JsonObject content = new JsonObject();
        content.addProperty("uri", path.toUri().toString());
        content.addProperty(KEY_MIME_TYPE, guessMimeType(path));

        try {
            if (isTextResource(path)) {
                content.addProperty("text", Files.readString(path, StandardCharsets.UTF_8));
            } else {
                content.addProperty("blob", Base64.getEncoder().encodeToString(Files.readAllBytes(path)));
            }
        } catch (IOException e) {
            LOG.warn("Failed to read MCP resource " + path, e);
            return ResourceReadResult.error(-32603, "Failed to read resource: " + uri);
        }

        return ResourceReadResult.success(content);
    }

    @Nullable
    private Path getProjectRoot() {
        if (project.getBasePath() == null || project.getBasePath().isBlank()) {
            return null;
        }
        try {
            return Paths.get(project.getBasePath()).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            LOG.warn("Invalid project base path for MCP resources: " + project.getBasePath(), e);
            return null;
        }
    }

    static int parseCursorOffset(@Nullable JsonElement cursorElement,
                                 @NotNull String expectedPrefix) throws InvalidCursorException {
        if (cursorElement == null || cursorElement.isJsonNull()) {
            return 0;
        }
        String cursor = cursorElement.getAsString();
        if (!cursor.startsWith(expectedPrefix)) {
            throw new InvalidCursorException("Invalid cursor");
        }
        try {
            return Math.max(0, Integer.parseInt(cursor.substring(expectedPrefix.length())));
        } catch (RuntimeException e) {
            throw new InvalidCursorException("Invalid cursor");
        }
    }

    @NotNull
    static String encodeCursor(@NotNull String prefix, int offset) {
        return prefix + offset;
    }

    @NotNull
    static String guessMimeType(@NotNull Path path) {
        try {
            String mimeType = Files.probeContentType(path);
            if (mimeType != null && !mimeType.isBlank()) {
                return mimeType;
            }
        } catch (IOException ignored) {
            // probeContentType fails on some platforms; fall through to extension-based detection
        }

        String name = path.getFileName() != null ? path.getFileName().toString().toLowerCase(Locale.ROOT) : "";
        if (name.endsWith(".md")) return MIME_TEXT_MARKDOWN;
        if (name.endsWith(".java")) return "text/x-java";
        if (name.endsWith(".kt")) return "text/x-kotlin";
        if (name.endsWith(".json")) return "application/json";
        if (name.endsWith(".xml")) return "application/xml";
        if (name.endsWith(".yaml") || name.endsWith(".yml")) return "application/yaml";
        if (name.endsWith(".txt")) return "text/plain";
        return "application/octet-stream";
    }

    static boolean isTextResource(@NotNull Path path) {
        String mimeType = guessMimeType(path);
        return mimeType.startsWith("text/")
            || "application/json".equals(mimeType)
            || "application/xml".equals(mimeType)
            || "application/yaml".equals(mimeType);
    }

    private record ToolCallMeta(@Nullable String progressToken, @Nullable String toolUseId) {
    }

    private static ToolCallMeta extractMeta(JsonObject params) {
        if (!params.has(KEY_META) || !params.get(KEY_META).isJsonObject()) {
            return new ToolCallMeta(null, null);
        }
        JsonObject meta = params.getAsJsonObject(KEY_META);
        String progressToken = getOptionalMetaString(meta, "progressToken");
        String toolUseId = getOptionalMetaString(meta, "claudecode/toolUseId");
        return new ToolCallMeta(progressToken, toolUseId);
    }

    private static @Nullable String getOptionalMetaString(@NotNull JsonObject meta, @NotNull String key) {
        if (!meta.has(key)) {
            return null;
        }
        JsonElement value = meta.get(key);
        if (value == null || value.isJsonNull() || !value.isJsonPrimitive()) {
            return null;
        }
        JsonPrimitive primitive = value.getAsJsonPrimitive();
        if (primitive.isString() || primitive.isNumber()) {
            return value.getAsString();
        }
        return null;
    }

    static JsonObject buildToolResult(JsonObject msg, @Nullable String text, boolean isError) {
        return buildToolResult(msg, text, isError, List.of());
    }

    /**
     * Builds a {@code tools/call} result: one {@code text} item, then one {@code image} item per image
     * (MCP spec: {@code {"type":"image","data":<base64>,"mimeType":...}}).
     */
    static JsonObject buildToolResult(JsonObject msg, @Nullable String text, boolean isError,
                                      @NotNull List<ToolImage> images) {
        JsonObject content = new JsonObject();
        content.addProperty("type", "text");
        content.addProperty("text", text != null ? text : "");
        JsonArray contentArray = new JsonArray();
        contentArray.add(content);
        for (ToolImage image : images) {
            JsonObject imageItem = new JsonObject();
            imageItem.addProperty("type", "image");
            imageItem.addProperty("data", image.base64Data());
            imageItem.addProperty(KEY_MIME_TYPE, image.mimeType());
            contentArray.add(imageItem);
        }
        JsonObject result = new JsonObject();
        result.add("content", contentArray);
        result.addProperty("isError", isError);
        return respondResult(msg, result);
    }

    private JsonObject handleToolsCall(
        JsonObject msg,
        @NotNull String sessionKey
    ) {
        JsonObject params = msg.has(KEY_PARAMS) ? msg.getAsJsonObject(KEY_PARAMS) : new JsonObject();
        String toolName = params.has("name") ? params.get("name").getAsString() : null;
        if (toolName == null) {
            return respondError(msg, -32602, "Missing tool name");
        }
        // Not only hidden from a nested session's tool list: a model may name a tool it was never offered.
        if (NestedSessionPolicy.isForbidden(sessionKey, toolName)) {
            return buildToolResult(msg, NestedSessionPolicy.forbiddenToolMessage(toolName), true);
        }

        McpServerSettings settings = McpServerSettings.getInstance(project);
        if (!settings.isToolEnabled(toolName) || McpToolFilter.isAlwaysHidden(toolName)) {
            return respondError(msg, -32602, "Tool is disabled: " + toolName);
        }

        JsonObject arguments = params.has("arguments")
            ? params.getAsJsonObject("arguments") : new JsonObject();

        ToolCallMeta meta = extractMeta(params);
        logToolCall(toolName, meta.progressToken(), settings);

        PopupGateResult gateResult = evaluatePopupGate(toolName, sessionKey, msg);
        if (gateResult.blocked != null) return gateResult.blocked;

        List<HookStageResult> hookStages = new ArrayList<>();

        // Pause: defer execution before permission hook so the user can review the call,
        // send a nudge, or let the agent reconsider before any denial is issued. A pause that
        // outlasts the wait limit answers the call with an error instead of running it.
        String pausedError = McpPauseService.getInstance(project).awaitResumeIfPaused(toolName);
        if (pausedError != null) return buildToolResult(msg, pausedError, true);

        // Permission hook: deny/allow before any execution
        String permissionDenial = evaluatePermissionHook(toolName, arguments, hookStages);
        if (permissionDenial != null) return buildToolResult(msg, permissionDenial, true);

        // Snapshot the original arguments before hooks can mutate them.
        // ToolCallTracker needs the pre-hook args for hash-based correlation with ACP,
        // which only sees the original arguments (before our MCP-side hooks modify them).
        JsonObject originalArguments = arguments.deepCopy();

        // Pre hook: can modify arguments or stop execution before tool execution
        PreHookApplication preHookResult = applyPreHook(toolName, arguments, hookStages);
        if (preHookResult.blockedMessage != null) return buildToolResult(msg, preHookResult.blockedMessage, true);
        arguments = preHookResult.arguments;

        McpCallContext.setCurrent(sessionKey);
        try {
            return executeToolCall(msg, toolName, arguments, preHookResult, hookStages,
                meta.toolUseId(), originalArguments, gateResult.prefix);
        } finally {
            McpCallContext.clear();
        }
    }

    /**
     * Holds a finished call's result while tool calls are paused. The result is returned even when
     * the wait limit expires: the tool has already run, and dropping its result would hide that.
     */
    private void awaitResumeAfterRun(String toolName) {
        String pausedError = McpPauseService.getInstance(project).awaitResumeIfPaused(toolName);
        if (pausedError != null) {
            LOG.info("[MCP] returning the result of '" + toolName + "' although tool calls are still paused");
        }
    }

    private JsonObject executeToolCall(JsonObject msg, String toolName, JsonObject arguments,
                                       PreHookApplication preHookResult,
                                       List<HookStageResult> hookStages,
                                       @Nullable String toolUseId, JsonObject originalArguments,
                                       String resultPrefix) {
        LiveToolCallService liveService = LiveToolCallService.getInstance(project);
        ToolDefinition definition = ToolRegistry.getInstance(project).findById(toolName);
        String kind = definition != null ? definition.kind().value() : null;
        String displayName = definition != null ? definition.displayName() : toolName;
        String inputJson = arguments.toString();
        String originalInputJson = originalArguments.equals(arguments) ? null : originalArguments.toString();
        ToolHookConfig hookConfig = HookRegistry.getInstance(project).findConfig(toolName);
        boolean hasHooks = hookConfig != null && !hookConfig.isEmpty();
        long callId = liveService.recordStart(toolName, displayName, inputJson, kind, hasHooks, originalInputJson);

        applyAcpTitleIfPresent(callId, toolUseId, displayName);

        long callStartMs = System.currentTimeMillis();

        try {
            ToolResult toolCallResult = callToolWithTimeout(toolName, arguments, toolUseId, originalArguments, displayName);

            // The tool has already run, so an expired pause still returns its result.
            awaitResumeAfterRun(toolName);
            applyAcpTitleIfPresent(callId, toolUseId, displayName);

            long durationMs = System.currentTimeMillis() - callStartMs;
            var postOutcome = applyPostHook(toolName, arguments, toolCallResult.contentOrEmpty(), hookStages);
            String resultText = postOutcome.output();
            resultText = truncateIfNeeded(resultText);
            // isError: use the explicit flag from tool execution; also catch errors added by post-hooks
            boolean isError = toolCallResult.isError() || postOutcome.isError();

            if (!isError) {
                resultText = applyPreHookTextModifiers(preHookResult, resultText);
            }
            String fullResult = resultPrefix + resultText;
            if (!hookStages.isEmpty()) {
                liveService.setHookStages(callId, hookStages);
            }
            liveService.complete(callId, fullResult,
                System.currentTimeMillis() - callStartMs, !isError);

            enrichConversationDb(new ToolCallEnrichmentData(
                toolUseId, toolName, displayName, originalArguments,
                inputJson, fullResult, durationMs, !isError,
                isError ? resultText : null, kind, hookStages));

            return buildToolResult(msg, fullResult, isError, toolCallResult.images());
        } catch (Exception e) {
            LOG.warn("[MCP] tool error: " + toolName, e);

            awaitResumeAfterRun(toolName);

            String errorMsg = ToolError.of(McpErrorCode.INTERNAL_ERROR, e);
            long durationMs = System.currentTimeMillis() - callStartMs;
            var failOutcome = applyFailureHook(toolName, arguments, errorMsg, durationMs, hookStages);
            String finalOutput = Objects.requireNonNullElse(failOutcome.output(), errorMsg);
            boolean isError = failOutcome.isError();
            if (!hookStages.isEmpty()) {
                liveService.setHookStages(callId, hookStages);
            }
            liveService.complete(callId, finalOutput,
                System.currentTimeMillis() - callStartMs, !isError);

            enrichConversationDb(new ToolCallEnrichmentData(
                toolUseId, toolName, displayName, originalArguments,
                inputJson, finalOutput, durationMs, false,
                e.getMessage(), kind, hookStages));

            return buildToolResult(msg, finalOutput, isError);
        }
    }

    private void applyAcpTitleIfPresent(long callId, @Nullable String toolUseId, String displayName) {
        ToolCallRecord trackerRecord = ToolCallTracker.getInstance(project).findByToolUseId(toolUseId);
        if (trackerRecord != null) {
            String acpTitle = trackerRecord.getAcpTitle();
            if (acpTitle != null && !acpTitle.equals(displayName)) {
                LiveToolCallService.getInstance(project).setDisplayName(callId, acpTitle);
            }
        }
    }

    private ToolResult callToolWithTimeout(String toolName, JsonObject arguments,
                                           @Nullable String toolUseId, JsonObject originalArguments,
                                           @Nullable String displayName) {
        String sessionKey = McpCallContext.currentOrFallback();
        PsiBridgeService bridge = PsiBridgeService.getInstance(project);
        AtomicReference<Thread> workerThread = new AtomicReference<>();
        long startMs = System.currentTimeMillis();
        InFlightMcpToolRegistry registry = InFlightMcpToolRegistry.getInstance(project);
        CompletableFuture<ToolResult> future = CompletableFuture.supplyAsync(() -> {
            Thread worker = Thread.currentThread();
            workerThread.set(worker);
            McpCallContext.setCurrent(sessionKey);
            registry.registerWorker(worker);
            try {
                return bridge.callTool(toolName, arguments, toolUseId, originalArguments);
            } finally {
                registry.unregisterWorker(worker);
                McpCallContext.clear();
                workerThread.set(null);
                if (Thread.interrupted()) {
                    LOG.debug("[MCP] cleared a stale cancellation interrupt on worker for " + toolName);
                }
            }
        });

        try {
            if (managesOwnTimeout(toolName)) {
                // This tool bounds its own wait and shows its own controls, so the generic "still running"
                // dialog would only duplicate and confuse them. See ToolDefinition.managesOwnTimeout.
                return getFutureResult(future, workerThread, toolName, "self-managed wait");
            }
            int initialTimeoutSeconds = Math.max(1, ChatInputSettings.getInstance().getToolTimeoutSeconds());
            // Time spent on an approval card (or queued behind one) is not run time: the
            // "still running" dialog must not pop up over a prompt the user is reading.
            return ToolRunTimeout.await(future, TimeUnit.SECONDS.toNanos(initialTimeoutSeconds),
                () -> bridge.isAwaitingUserPermission(workerThread.get()), ToolRunTimeout.DEFAULT_POLL_NANOS);
        } catch (TimeoutException e) {
            int elapsedSeconds = (int) ((System.currentTimeMillis() - startMs) / 1000);
            return waitAfterTimeout(future, workerThread, toolName, displayName, elapsedSeconds);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            interruptWorker(workerThread);
            return ToolResult.error("Error: MCP handler interrupted while waiting for '" + toolName + "'");
        } catch (ExecutionException e) {
            return unwrapExecutionException(toolName, e);
        } catch (CancellationException e) {
            return ToolResult.error(toolError(toolName, "was unexpectedly cancelled"));
        }
    }

    private boolean managesOwnTimeout(String toolName) {
        ToolDefinition definition = ToolRegistry.getInstance(project).findById(toolName);
        return definition != null && definition.managesOwnTimeout();
    }

    private ToolResult waitAfterTimeout(CompletableFuture<ToolResult> future,
                                        AtomicReference<Thread> workerThread,
                                        String toolName, @Nullable String displayName,
                                        int elapsedSeconds) {
        if (AgentEditSession.getInstance(project).isGateActive()) {
            return getFutureResult(future, workerThread, toolName, "diff review gate");
        }
        if (!ChatInputSettings.getInstance().isToolTimeoutDialogEnabled()
            || ToolTimeoutDialog.isSuppressedForSession()) {
            return getFutureResult(future, workerThread, toolName, "suppressed wait");
        }
        if (!timeoutDialogActive.compareAndSet(false, true)) {
            return getFutureResult(future, workerThread, toolName, "extended wait");
        }

        int extra;
        try {
            ChatInputSettings s = ChatInputSettings.getInstance();
            int ext1Seconds = Math.max(1, s.getToolTimeoutExtension1Minutes() * 60);
            int ext2Seconds = Math.max(1, s.getToolTimeoutExtension2Minutes() * 60);
            extra = ToolTimeoutDialog.askForExtension(
                project, displayName != null ? displayName : toolName, elapsedSeconds, future,
                ext1Seconds, ext2Seconds);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            interruptWorker(workerThread);
            return ToolResult.error("Error: interrupted while showing timeout dialog for '" + toolName + "'");
        } finally {
            timeoutDialogActive.set(false);
        }

        if (extra == ToolTimeoutDialog.COMPLETED) {
            return getFutureResult(future, workerThread, toolName, "completed result");
        }
        if (extra == ToolTimeoutDialog.CANCEL) {
            interruptWorker(workerThread);
            return ToolResult.error(toolError(toolName, "was cancelled by user after " + elapsedSeconds + "s"));
        }

        try {
            return extra == ToolTimeoutDialog.INDEFINITE
                ? future.get()
                : future.get(extra, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            interruptWorker(workerThread);
            return ToolResult.error(toolError(toolName, "timed out after extended " + extra + "s wait"));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            interruptWorker(workerThread);
            return ToolResult.error("Error: MCP handler interrupted during extended wait for '" + toolName + "'");
        } catch (ExecutionException e) {
            return unwrapExecutionException(toolName, e);
        } catch (CancellationException e) {
            return ToolResult.error(toolError(toolName, "was unexpectedly cancelled during extended wait"));
        }
    }

    /**
     * Waits for {@code future} without a timeout, translating all exceptions to error results.
     */
    private ToolResult getFutureResult(CompletableFuture<ToolResult> future, AtomicReference<Thread> workerThread,
                                       String toolName, String phase) {
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            interruptWorker(workerThread);
            return ToolResult.error("Error: MCP handler interrupted during " + phase + " for '" + toolName + "'");
        } catch (ExecutionException e) {
            return unwrapExecutionException(toolName, e);
        } catch (CancellationException e) {
            return ToolResult.error(toolError(toolName, "was unexpectedly cancelled during " + phase));
        }
    }

    private static void interruptWorker(@NotNull AtomicReference<Thread> workerThread) {
        Thread worker = workerThread.get();
        if (worker != null) {
            worker.interrupt();
        }
    }

    private static String toolError(String toolName, String reason) {
        return "Error: '" + toolName + "' " + reason;
    }

    private static ToolResult unwrapExecutionException(String toolName, ExecutionException e) {
        Throwable cause = e.getCause();
        if (cause instanceof RuntimeException re) throw re;
        throw new IllegalStateException("Unexpected exception in tool '" + toolName + "'", cause);
    }

    private record ToolCallEnrichmentData(
        @Nullable String toolUseId,
        @NotNull String toolName,
        @Nullable String displayName,
        @NotNull JsonObject arguments,
        @NotNull String inputJson,
        @Nullable String output,
        long durationMs,
        boolean success,
        @Nullable String errorMessage,
        @Nullable String category,
        @NotNull List<HookStageResult> hookStages
    ) {
    }

    private void enrichConversationDb(@NotNull ToolCallEnrichmentData data) {
        // Resolve the record to get the stable DB event_id (= record.recordId).
        // Fallback: toolUseId lookup → MCP tool+args match → skip if neither succeeds.
        ToolCallTracker tracker = ToolCallTracker.getInstance(project);
        ToolCallRecord callRecord = tracker.findByToolUseId(data.toolUseId());
        if (callRecord == null) {
            callRecord = tracker.findByMcpCall(data.toolName(), data.arguments());
        }
        String dbEventId = resolveDbEventId(callRecord, data.toolUseId());
        if (dbEventId == null) return;
        if (callRecord == null) {
            LOG.debug("[MCP] No tracker record for tool '" + data.toolName()
                + "'; falling back to toolUseId '" + dbEventId + "' for DB enrichment");
        }

        ConversationService service = ConversationService.getInstance(project);
        long inputSize = data.inputJson().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        long outputSize = data.output() != null
            ? data.output().getBytes(java.nio.charset.StandardCharsets.UTF_8).length : 0;
        String pluginVersion = com.github.catatafishen.agentbridge.psi.PlatformApiCompat
            .getPluginVersion(com.github.catatafishen.agentbridge.bridge.McpServerJarLocator.PLUGIN_ID);
        String filePath = extractFilePath(data.arguments());
        service.enrichToolCallStats(new ToolCallStatsEnrichment(
            dbEventId, inputSize, outputSize, data.durationMs(),
            data.success(), data.errorMessage(), data.category(), data.displayName(), pluginVersion,
            filePath));
        // ConversationWriter retains hook stages until the matching tool-call row commits, so the
        // toolUseId fallback remains safe when ACP tracker correlation has not happened yet.
        if (!data.hookStages().isEmpty()) {
            service.recordHookStages(dbEventId, data.hookStages());
        }
    }

    static @Nullable String resolveDbEventId(@Nullable ToolCallRecord callRecord,
                                             @Nullable String toolUseId) {
        return callRecord != null ? callRecord.getRecordId() : toolUseId;
    }

    private static final List<String> FILE_PATH_KEYS = List.of("path", "file", "paths", "target", "old_str_file");

    private @Nullable String extractFilePath(@NotNull JsonObject args) {
        String basePath = project.getBasePath();
        for (String key : FILE_PATH_KEYS) {
            if (!args.has(key)) continue;
            String result = extractFirstPath(args.get(key), basePath);
            if (result != null) return result;
        }
        return null;
    }

    private static @Nullable String extractFirstPath(@NotNull com.google.gson.JsonElement el,
                                                     @Nullable String basePath) {
        if (el.isJsonPrimitive()) {
            String raw = el.getAsString();
            if (!raw.isEmpty()) return normalizeFilePath(raw, basePath);
        } else if (el.isJsonArray()) {
            for (com.google.gson.JsonElement item : el.getAsJsonArray()) {
                if (item.isJsonPrimitive()) {
                    String raw = item.getAsString();
                    if (!raw.isEmpty()) return normalizeFilePath(raw, basePath);
                }
            }
        }
        return null;
    }

    private static @Nullable String normalizeFilePath(@NotNull String raw, @Nullable String basePath) {
        // Normalize separators to forward slashes (PSI/VFS always uses '/').
        String normalized = raw.replace('\\', '/');
        if (basePath != null) {
            String normalizedBase = basePath.replace('\\', '/');
            // Ensure boundary-safe prefix match: base must end with '/' or the char after base in raw must be '/'.
            if (normalized.startsWith(normalizedBase)) {
                String relative = normalized.substring(normalizedBase.length());
                if (relative.startsWith("/")) relative = relative.substring(1);
                return relative;
            }
            // Also handle case where basePath doesn't have trailing separator
            String baseWithSlash = normalizedBase.endsWith("/") ? normalizedBase : normalizedBase + "/";
            if (normalized.startsWith(baseWithSlash)) {
                return normalized.substring(baseWithSlash.length());
            }
        }
        // Reject absolute paths that couldn't be relativized (they're outside the project)
        if (new java.io.File(normalized).isAbsolute()) return null;
        return normalized;
    }

    private @NotNull String legacySessionKey() {
        return "legacy:" + project.getLocationHash() + ":" + System.identityHashCode(this);
    }

    private @Nullable String evaluatePermissionHook(@NotNull String toolName,
                                                    @NotNull JsonObject arguments,
                                                    @NotNull List<HookStageResult> hookStages) {
        try {
            long start = System.currentTimeMillis();
            HookPipeline.PermissionResult result = HookPipeline.runPermissionHooks(project, toolName, arguments);
            long elapsed = System.currentTimeMillis() - start;
            if (result instanceof HookPipeline.PermissionResult.Denied(String reason)) {
                hookStages.add(new HookStageResult(STAGE_PERMISSION, STAGE_HOOK_CHAIN, "denied", elapsed, reason));
                return ToolError.of(McpErrorCode.NOT_APPLICABLE, "Hook denied: " + reason);
            }
            if (elapsed > 0) {
                hookStages.add(new HookStageResult(STAGE_PERMISSION, STAGE_HOOK_CHAIN, "allowed", elapsed, null));
            }
        } catch (HookExecutor.HookExecutionException e) {
            LOG.warn("[MCP] permission hook failed for " + toolName, e);
            hookStages.add(new HookStageResult(STAGE_PERMISSION, STAGE_HOOK_CHAIN, OUTCOME_ERROR, 0, e.getMessage()));
            return ToolError.of(McpErrorCode.INTERNAL_ERROR, e);
        }
        return null;
    }

    private @NotNull PreHookApplication applyPreHook(@NotNull String toolName,
                                                     @NotNull JsonObject arguments,
                                                     @NotNull List<HookStageResult> hookStages) {
        try {
            long start = System.currentTimeMillis();
            HookPipeline.PreHookOutput output = HookPipeline.runPreHooks(project, toolName, arguments);
            long elapsed = System.currentTimeMillis() - start;
            HookPipeline.PreHookResult result = output.result();
            if (result instanceof HookPipeline.PreHookResult.Blocked(String error)) {
                hookStages.add(new HookStageResult(STAGE_PRE, STAGE_HOOK_CHAIN, "blocked", elapsed, error));
                return new PreHookApplication(arguments, error, null, null);
            }
            JsonObject resolvedArgs = result instanceof HookPipeline.PreHookResult.Modified(
                JsonObject m
            ) ? m : arguments;
            String outcome = result instanceof HookPipeline.PreHookResult.Modified ? OUTCOME_MODIFIED : "unchanged";
            if (elapsed > 0) {
                hookStages.add(new HookStageResult(STAGE_PRE, STAGE_HOOK_CHAIN, outcome, elapsed, null));
            }
            return new PreHookApplication(resolvedArgs, null, output.pendingPrepend(), output.pendingAppend());
        } catch (HookExecutor.HookExecutionException e) {
            LOG.warn("[MCP] pre-hook failed for " + toolName, e);
            hookStages.add(new HookStageResult(STAGE_PRE, STAGE_HOOK_CHAIN, OUTCOME_ERROR, 0, e.getMessage()));
            return new PreHookApplication(arguments, "Pre-hook failed: " + e.getMessage(), null, null);
        }
    }

    private @NotNull HookPipeline.PostHookOutcome applyPostHook(@NotNull String toolName,
                                                                @NotNull JsonObject arguments,
                                                                @Nullable String output,
                                                                @NotNull List<HookStageResult> hookStages) {
        try {
            long start = System.currentTimeMillis();
            String nonNullOutput = output != null ? output : "";
            HookPipeline.PostHookOutcome outcome = HookPipeline.runSuccessHooks(project, toolName, arguments, nonNullOutput);
            long elapsed = System.currentTimeMillis() - start;
            if (elapsed > 0) {
                boolean modified = !Objects.equals(output, outcome.output()) || outcome.isError();
                hookStages.add(new HookStageResult(STAGE_SUCCESS, STAGE_HOOK_CHAIN,
                    modified ? OUTCOME_MODIFIED : "pass-through", elapsed, null));
            }
            return outcome;
        } catch (HookExecutor.HookExecutionException e) {
            LOG.warn("[MCP] success hook failed for " + toolName, e);
            hookStages.add(new HookStageResult(STAGE_SUCCESS, STAGE_HOOK_CHAIN, OUTCOME_ERROR, 0, e.getMessage()));
            return new HookPipeline.PostHookOutcome(output, false);
        }
    }

    private @NotNull HookPipeline.PostHookOutcome applyFailureHook(@NotNull String toolName,
                                                                   @NotNull JsonObject arguments,
                                                                   @NotNull String errorMsg, long durationMs,
                                                                   @NotNull List<HookStageResult> hookStages) {
        try {
            long start = System.currentTimeMillis();
            HookPipeline.PostHookOutcome outcome = HookPipeline.runFailureHooks(project, toolName, arguments, errorMsg, durationMs);
            long elapsed = System.currentTimeMillis() - start;
            if (elapsed > 0) {
                boolean modified = !Objects.equals(errorMsg, outcome.output()) || !outcome.isError();
                hookStages.add(new HookStageResult(STAGE_FAILURE, STAGE_HOOK_CHAIN,
                    modified ? OUTCOME_MODIFIED : "pass-through", elapsed, null));
            }
            return outcome;
        } catch (HookExecutor.HookExecutionException e) {
            LOG.warn("[MCP] failure hook failed for " + toolName, e);
            hookStages.add(new HookStageResult(STAGE_FAILURE, STAGE_HOOK_CHAIN, OUTCOME_ERROR, 0, e.getMessage()));
            return new HookPipeline.PostHookOutcome(errorMsg, true);
        }
    }

    /**
     * Applies the pending prepend/append text modifiers produced by PRE hooks to the tool output.
     * These modifiers are accumulated during the PRE phase and applied only on success.
     */
    static @NotNull String applyPreHookTextModifiers(@NotNull PreHookApplication preHook,
                                                     @Nullable String resultText) {
        String base = resultText != null ? resultText : "";
        if (preHook.pendingPrepend() != null && !preHook.pendingPrepend().isEmpty()) {
            base = preHook.pendingPrepend() + "\n\n" + base;
        }
        if (preHook.pendingAppend() != null && !preHook.pendingAppend().isEmpty()) {
            base = base + "\n\n" + preHook.pendingAppend();
        }
        return base;
    }

    private static void logToolCall(String toolName, @Nullable String progressToken,
                                    McpServerSettings settings) {
        if (settings.isDebugLoggingEnabled()) {
            String tokenSuffix = progressToken != null
                ? " [progressToken=" + progressToken + "]" : " [no progressToken]";
            LOG.info("[MCP] >>> tools/call: " + toolName + tokenSuffix);
        } else {
            LOG.info("[MCP] tools/call: " + toolName);
        }
    }

    record PreHookApplication(@NotNull JsonObject arguments,
                              @Nullable String blockedMessage,
                              @Nullable String pendingPrepend,
                              @Nullable String pendingAppend) {
    }

    private record PopupGateResult(String prefix, @Nullable JsonObject blocked) {
    }

    private PopupGateResult evaluatePopupGate(String toolName, String sessionKey,
                                              JsonObject msg) {
        PendingPopupService pps = PendingPopupService.getInstance();
        PopupGateLogic.Decision decision = PopupGateLogic.evaluate(
            pps.peek(), toolName, sessionKey, java.time.Instant.now());

        if (decision instanceof PopupGateLogic.Block(var message)) {
            return new PopupGateResult("", buildToolResult(msg, message, true));
        }
        if (decision instanceof PopupGateLogic.AllowWithCancelNote(var cancelled, var note)) {
            pps.cancelAndClear(cancelled.id());
            return new PopupGateResult(note + "\n\n", null);
        }
        if (!PopupGateLogic.POPUP_RESPOND_TOOL.equals(toolName) && pps.peek() != null) {
            pps.recordUnrelatedCall(sessionKey);
        }
        return new PopupGateResult("", null);
    }

    static String truncateIfNeeded(String text) {
        if (text == null || text.length() <= MAX_RESULT_CHARS) return text;
        int removed = text.length() - MAX_RESULT_CHARS;
        return text.substring(0, MAX_RESULT_CHARS)
            + "\n\n[Output truncated: " + removed + " characters omitted."
            + " If the tool reported a continuation offset, retry with that offset; otherwise narrow"
            + " the request with the tool's filtering, range, or scope parameters.]";
    }

    static JsonObject respondResult(JsonObject request, JsonObject result) {
        JsonObject response = new JsonObject();
        response.addProperty(KEY_JSONRPC, "2.0");
        if (request != null && request.has("id")) {
            response.add("id", request.get("id"));
        }
        response.add(KEY_RESULT, result);
        return response;
    }

    static JsonObject respondError(JsonObject request, int code, String message) {
        return makeErrorResponse(
            request != null && request.has("id") ? request.get("id") : null,
            code,
            message
        );
    }

    private static JsonObject respondResourceNotFound(@Nullable JsonObject request,
                                                      @NotNull String uri,
                                                      @NotNull String message) {
        JsonObject error = new JsonObject();
        error.addProperty("code", RESOURCE_NOT_FOUND_ERROR);
        error.addProperty("message", message);

        JsonObject data = new JsonObject();
        data.addProperty("uri", uri);
        error.add("data", data);

        JsonObject response = new JsonObject();
        response.addProperty(KEY_JSONRPC, "2.0");
        if (request != null && request.has("id")) {
            response.add("id", request.get("id"));
        }
        response.add(OUTCOME_ERROR, error);
        return response;
    }

    static JsonObject makeErrorResponse(JsonElement id, int code, String message) {
        JsonObject error = new JsonObject();
        error.addProperty("code", code);
        error.addProperty("message", message);

        JsonObject response = new JsonObject();
        response.addProperty(KEY_JSONRPC, "2.0");
        if (id != null) {
            response.add("id", id);
        }
        response.add(OUTCOME_ERROR, error);
        return response;
    }

    private record ResourceReadResult(@Nullable JsonObject content,
                                      @Nullable Integer errorCode,
                                      @Nullable String errorMessage) {
        private static ResourceReadResult success(@NotNull JsonObject content) {
            return new ResourceReadResult(content, null, null);
        }

        private static ResourceReadResult notFound() {
            return new ResourceReadResult(null, RESOURCE_NOT_FOUND_ERROR, MSG_RESOURCE_NOT_FOUND);
        }

        private static ResourceReadResult error(int errorCode, @NotNull String message) {
            return new ResourceReadResult(null, errorCode, message);
        }
    }

    static final class InvalidCursorException extends Exception {
        InvalidCursorException(@NotNull String message) {
            super(message);
        }
    }
}
