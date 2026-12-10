package com.github.catatafishen.agentbridge.client.acp;

import com.github.catatafishen.agentbridge.acp.protocol.InitializeRequest;
import com.github.catatafishen.agentbridge.acp.protocol.InitializeResponse;
import com.github.catatafishen.agentbridge.client.AbstractClient;
import com.github.catatafishen.agentbridge.client.acp.transport.JsonRpcException;
import com.github.catatafishen.agentbridge.client.acp.transport.JsonRpcTransport;
import com.github.catatafishen.agentbridge.model.SessionUpdate;
import com.github.catatafishen.agentbridge.services.AgentProfile;
import com.github.catatafishen.agentbridge.services.AgentProfileManager;
import com.github.catatafishen.agentbridge.services.AutopilotPolicy;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.intellij.ide.util.PropertiesComponent;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.SystemInfo;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

/**
 * OpenCode ACP client.
 * <p>
 * Command: {@code opencode acp}, OpenCode 2.0 or newer
 * Tool prefix: {@code agentbridge_read_file} → strip {@code agentbridge_}
 * MCP: remote server in the launch config ({@code OPENCODE_CONFIG_CONTENT})
 * References: requires inline (no ACP resource blocks)
 */
public final class OpenCodeClient extends AcpClient {

    private static final Logger LOG = Logger.getInstance(OpenCodeClient.class);
    private static final String AGENT_ID = "opencode";
    private static final String BUILD_AGENT = "build";
    private static final String PLAN_AGENT = "plan";
    private static final String GENERAL_AGENT = "general";
    private static final String EXPLORE_AGENT = "explore";
    private static final String MCP_SERVER_NAME = "agentbridge";
    private static final String PROP_MCP_CODE_MODE = "opencode.mcpCodeMode";
    /** OpenCode's sub-agent tools: {@code task}, and {@code subagent} since OpenCode 2.3. */
    private static final Set<String> SUB_AGENT_TOOLS = Set.of("task", "subagent");
    /** rawInput keys naming the sub-agent: {@code subagent_type} ({@code task}), {@code agent} ({@code subagent}). */
    private static final List<String> SUB_AGENT_TYPE_KEYS = List.of("subagent_type", "agent");

    private volatile boolean autopilot;

    private static final String KEY_RAW_INPUT = "rawInput";

    /**
     * OpenCode's own tools that bypass the IDE, by permission action: {@code edit} covers the edit,
     * write and patch tools. {@code question} is denied so agents ask through {@code prompt_user}.
     */
    private static final List<String> ACTIONS_TO_DENY = List.of(
        "read", "edit", "glob", "grep", "shell", "websearch", "webfetch", "question"
    );

    static List<String> actionsToDeny() {
        return ACTIONS_TO_DENY;
    }

    private final OpenCodeChildSessions childSessions = new OpenCodeChildSessions();

    public OpenCodeClient(Project project) {
        super(project);
    }

    /**
     * Test constructor allowing transport injection, mirroring
     * {@link AcpClient#AcpClient(Project, JsonRpcTransport)}. Package-private:
     * production code must use {@link #OpenCodeClient(Project)}.
     */
    OpenCodeClient(Project project, JsonRpcTransport transport) {
        super(project, transport);
    }

    @Override
    public String agentId() {
        return AGENT_ID;
    }

    @Override
    public String displayName() {
        return "OpenCode";
    }

    @Override
    public @Nullable String defaultAgentSlug() {
        return BUILD_AGENT;
    }

    @Override
    public boolean supportsModelGrouping() {
        return true;
    }

    /**
     * OpenCode exposes its primary agents ({@code build}, {@code plan}, custom ones) as the
     * {@code mode} config option, and switching it applies to the live session. Sub-agents such
     * as {@code general} are not modes and are rejected with {@code -32602 mode not found}.
     */
    @Override
    public boolean canSwitchAgentLive(@Nullable String slug) {
        return isSelectableOpenCodeMode(slug);
    }

    /**
     * Whether {@code slug} is one of the mode values OpenCode advertised in its session-mode
     * config option (kept fresh by the set_config_option echo). Only advertised values are
     * valid arguments to a mode switch.
     */
    private boolean isSelectableOpenCodeMode(@Nullable String slug) {
        if (slug == null || slug.isBlank()) {
            return false;
        }
        return findConfigOption(ConfigOptionLookup.MODE).stream()
            .flatMap(o -> o.values().stream())
            .anyMatch(v -> slug.equals(v.id()));
    }

    /**
     * Pushes an agent selection made while a session is live to OpenCode via the session-mode
     * config option. Without an active session the selection is applied by {@link #onSessionCreated}.
     */
    @Override
    protected void onAgentSlugChanged(@Nullable String slug) {
        if (!canSwitchAgentLive(slug)) {
            return;
        }
        String sessionId = getCurrentSessionId();
        if (sessionId != null && !sessionId.isBlank()) {
            setConfigOption(sessionId, configOptionId(ConfigOptionLookup.MODE), slug);
        }
    }

    /**
     * The Agent menu is OpenCode's session mode, so when OpenCode reports a mode (after the
     * user's switch, or one it made itself) the menu follows it. The persisted selection is left
     * alone: it is what the user picked, and new sessions still start with it.
     */
    @Override
    protected void onModeReportedByAgent(@NotNull String modeSlug) {
        if (!modeSlug.equals(getCurrentAgentSlug())) {
            adoptAgentSlug(modeSlug);
        }
    }

    /**
     * The agent is applied through the session-mode config option, so {@code session/prompt}
     * carries no {@code modeSlug}, a field ACP's prompt request does not have.
     */
    @Override
    public @Nullable String getEffectiveModeSlug() {
        return null;
    }

    /**
     * Applies an agent selection stored before the session existed (the process-restart flow
     * persists it, and {@code ActiveAgentManager} re-applies it on start). Sends the stored slug
     * as the session mode when it differs from the mode the session already runs.
     */
    @Override
    protected void onSessionCreated(String sessionId) {
        childSessions.clear();
        String slug = getCurrentAgentSlug();
        if (!isSelectableOpenCodeMode(slug)) {
            if (slug != null && !slug.isBlank()) {
                // The slug is the user's choice or, when there is none, defaultAgentSlug().
                LOG.warn(displayName() + ": ignoring agent '" + slug
                    + "' (chosen or default): not a mode this session advertises; it runs the agent's own mode");
            }
            return;
        }
        String currentMode = findConfigOption(ConfigOptionLookup.MODE)
            .map(AbstractClient.AgentConfigOption::selectedValueId)
            .filter(v -> !v.isBlank())
            .orElse(null);
        if (!slug.equals(currentMode)) {
            setConfigOption(sessionId, configOptionId(ConfigOptionLookup.MODE), slug);
        }
    }

    /**
     * The modes OpenCode advertises in its session-mode config option, in its order: only those can be
     * selected, and they include the user's custom primary agents. Without a session (its creation
     * failed) only the built-in modes are listed.
     */
    @Override
    public List<AbstractClient.AgentMode> getAvailableAgents() {
        List<AbstractClient.AgentMode> builtIns = builtInAgents();
        return findConfigOption(ConfigOptionLookup.MODE)
            .map(option -> agentsFromModeOption(option.values(), builtIns))
            .orElse(builtIns);
    }

    /**
     * Turns the advertised mode values into menu entries. The agent's own label is used; when it
     * sent none (the label then equals the value), the built-in name is used if there is one.
     */
    static List<AbstractClient.AgentMode> agentsFromModeOption(List<AbstractClient.AgentConfigOptionValue> values,
                                                               List<AbstractClient.AgentMode> builtIns) {
        Map<String, AbstractClient.AgentMode> bySlug = new LinkedHashMap<>();
        for (AbstractClient.AgentMode agent : builtIns) bySlug.putIfAbsent(agent.slug(), agent);
        List<AbstractClient.AgentMode> agents = new ArrayList<>();
        for (AbstractClient.AgentConfigOptionValue value : values) {
            AbstractClient.AgentMode builtIn = bySlug.get(value.id());
            String name = value.label();
            if (builtIn != null && (name.isBlank() || name.equals(value.id()))) {
                name = builtIn.name();
            }
            agents.add(new AbstractClient.AgentMode(value.id(), name, builtIn != null ? builtIn.description() : null));
        }
        return agents;
    }

    static List<AbstractClient.AgentMode> builtInAgents() {
        return List.of(
            new AbstractClient.AgentMode(BUILD_AGENT, "Build", "Default primary agent with full tool access"),
            new AbstractClient.AgentMode(PLAN_AGENT, "Plan", "Read-only planning mode with guarded edits and bash")
        );
    }

    @Override
    protected List<String> buildCommand(String cwd, int mcpPort) {
        // On Windows, opencode is installed via npm and the native binary is not on PATH.
        // Probe the project-local node_modules path as a fallback.
        String windowsPath = resolveWindowsOpenCodePath(cwd);
        List<String> cmd = new java.util.ArrayList<>(List.of(windowsPath != null ? windowsPath : AGENT_ID, "acp"));
        AgentProfile profile = AgentProfileManager.getInstance().getProfile(AGENT_ID);
        if (profile != null) {
            cmd.addAll(profile.parsedExtraCliArgs());
        }
        return cmd;
    }

    @Override
    protected void afterStop() {
        childSessions.clear();
    }

    /**
     * Asks OpenCode to report sub-agents through {@code opencode/session/child_update}: each sub-agent's
     * updates and its status, during the turn and after it. See {@link OpenCodeChildSessions}.
     */
    @Override
    protected InitializeRequest.ClientCapabilities buildClientCapabilities() {
        return super.buildClientCapabilities().withMeta(Map.of(OpenCodeChildSessions.CAPABILITY, true));
    }

    @Override
    protected void handleAgentSpecificNotification(@NotNull String method, @Nullable JsonObject params) {
        if (!OpenCodeChildSessions.METHOD.equals(method)) {
            super.handleAgentSpecificNotification(method, params);
            return;
        }
        SessionUpdate update = childSessions.accept(params, getCurrentSessionId(), this::parseStandardUpdate);
        if (update != null) deliverUpdate(update);
    }

    /** A background sub-agent that has not finished keeps the post-turn window open. */
    @Override
    protected boolean hasOpenBackgroundWork() {
        return childSessions.anyWorking();
    }

    @Override
    protected @Nullable String describePromptError(@NotNull JsonRpcException error) {
        return OpenCodePromptError.describe(error.getAgentMessage(), error.getData(), Instant.now(), ZoneId.systemDefault());
    }

    /**
     * On Windows, a project-local npm install of OpenCode is not on PATH. Probes the project's
     * {@code node_modules} for the native binary that the {@code @opencode/cli} package's postinstall
     * puts in its {@code bin} folder.
     *
     * <p>Package-private and static so unit tests can call it directly without an
     * IntelliJ application context.</p>
     *
     * @param projectBasePath the project root directory, or {@code null} if unavailable
     * @return absolute path to {@code opencode.exe}, or {@code null} if not found or not on Windows
     */
    @Nullable
    static String resolveWindowsOpenCodePath(@Nullable String projectBasePath) {
        if (!SystemInfo.isWindows) {
            return null;
        }
        if (projectBasePath == null || projectBasePath.isEmpty()) {
            return null;
        }
        Path candidate = Path.of(projectBasePath, "node_modules", "@opencode", "cli", "bin", "opencode.exe");
        if (Files.isRegularFile(candidate)) {
            return candidate.toString();
        }
        return null;
    }

    @Override
    protected Map<String, String> buildEnvironment(int mcpPort, String cwd) {
        return buildInitConfig(mcpPort, OpenCodeClient::isMcpCodeModeEnabled, mcpEndpointPath());
    }

    @Override
    protected List<String> finalizeCommand(List<String> resolvedCommand) throws IOException {
        requireSupportedVersion(OpenCodeVersionProbe.probe(resolvedCommand.getFirst()));
        return resolvedCommand;
    }

    /** The version {@code initialize} reports covers a binary whose {@code --version} could not be read. */
    @Override
    protected void verifyAgent(@NotNull InitializeResponse response) throws IOException {
        if (response.agentInfo() != null) {
            requireSupportedVersion(response.agentInfo().version());
        }
    }

    /**
     * Refuses OpenCode 1.x, whose ACP and config differ from what this client sends. An unknown version
     * (the probe logs why) is let through, and so is {@code 0.0.0-<channel>-<n>}, the version of OpenCode's
     * dev and nightly builds.
     */
    static void requireSupportedVersion(@Nullable String version) throws IOException {
        int[] parsed = KiroClient.parseVersion(version);
        if (parsed != null && parsed[0] < 2 && !version.strip().startsWith("0.0.0")) {
            throw new IOException("OpenCode " + version + " is not supported: AgentBridge needs OpenCode 2.0 or newer."
                + " Install it with `npm i -g @opencode/cli` or run `opencode upgrade --major`.");
        }
    }

    /**
     * Builds the {@code OPENCODE_CONFIG_CONTENT} environment variable. OpenCode reads it after the
     * user's own config, so its entries win:
     * <ul>
     *   <li>{@code permissions} denies OpenCode's own tools that bypass the IDE.</li>
     *   <li>{@code mcp} declares the AgentBridge MCP server, so it survives OpenCode's instance reloads,
     *       which drop servers registered only through {@code session/new}. With Code Mode off the
     *       server gets {@code codemode: false}, so the model calls each tool directly.</li>
     *   <li>{@code agents.explore} replaces OpenCode's {@code explore} sub-agent, which can only use the
     *       denied tools, with one that uses AgentBridge's read-only tools.</li>
     * </ul>
     * No {@code default_agent} is set: OpenCode rejects a sub-agent slug there and picks its own default.
     */
    static Map<String, String> buildInitConfig(int mcpPort, BooleanSupplier mcpCodeMode) {
        return buildInitConfig(mcpPort, mcpCodeMode, "/mcp");
    }

    static Map<String, String> buildInitConfig(int mcpPort, BooleanSupplier mcpCodeMode, String endpointPath) {
        JsonObject config = new JsonObject();
        config.add("permissions", permissionDenyRules());
        if (mcpPort > 0) {
            config.add("mcp", mcpServersConfig(mcpPort, mcpCodeMode.getAsBoolean(), endpointPath));
        }
        JsonObject explore = inlineExploreAgent();
        if (explore != null) {
            JsonObject agents = new JsonObject();
            agents.add(EXPLORE_AGENT, explore);
            config.add("agents", agents);
        }
        return Map.of("OPENCODE_CONFIG_CONTENT", new Gson().toJson(config));
    }

    /**
     * The {@code mcp} config object registering the AgentBridge loopback endpoint as a
     * remote server with OAuth disabled (it has no credentials to exchange).
     */
    private static JsonObject mcpServersConfig(int mcpPort, boolean mcpCodeMode, String endpointPath) {
        JsonObject agentbridge = new JsonObject();
        agentbridge.addProperty("type", "remote");
        agentbridge.addProperty("url", "http://127.0.0.1:" + mcpPort + endpointPath);
        agentbridge.addProperty("oauth", false);
        if (!mcpCodeMode) {
            agentbridge.addProperty("codemode", false);
        }
        JsonObject servers = new JsonObject();
        servers.add(MCP_SERVER_NAME, agentbridge);
        JsonObject mcp = new JsonObject();
        mcp.add("servers", servers);
        return mcp;
    }

    /**
     * Whether OpenCode reaches the AgentBridge MCP tools through Code Mode. On by default, as in
     * OpenCode itself; applies from the next OpenCode launch.
     */
    public static boolean isMcpCodeModeEnabled() {
        return PropertiesComponent.getInstance().getBoolean(PROP_MCP_CODE_MODE, true);
    }

    public static void setMcpCodeModeEnabled(boolean enabled) {
        PropertiesComponent.getInstance().setValue(PROP_MCP_CODE_MODE, enabled, true);
    }

    /**
     * The read-only plugin MCP tools the explore subagent may call (OpenCode names MCP tools with
     * underscores and gates them under the {@code execute} permission).
     */
    private static final List<String> EXPLORE_ALLOWED_MCP_TOOLS = List.of(
        "agentbridge_read_file", "agentbridge_search_text", "agentbridge_search_symbols",
        "agentbridge_list_project_files", "agentbridge_get_file_outline", "agentbridge_find_references",
        "agentbridge_go_to_declaration", "agentbridge_get_type_hierarchy", "agentbridge_find_implementations",
        "agentbridge_get_call_hierarchy", "agentbridge_get_class_outline", "agentbridge_get_documentation",
        "agentbridge_git_status", "agentbridge_git_diff", "agentbridge_git_log", "agentbridge_git_blame",
        "agentbridge_get_problems", "agentbridge_get_compilation_errors"
    );

    /**
     * Mutating plugin MCP tools the explore subagent is explicitly denied.
     */
    private static final List<String> EXPLORE_DENIED_MCP_TOOLS = List.of(
        "agentbridge_write_file", "agentbridge_edit_text", "agentbridge_delete_file",
        "agentbridge_git_commit", "agentbridge_git_stage", "agentbridge_run_command",
        "agentbridge_build_project"
    );

    /**
     * Builds the inline definition of the {@code explore} subagent: read-only native tools
     * allowed, mutating native tools denied, the plugin's read-only MCP tools allowed under
     * {@code execute}, and the bundled explore prompt as {@code system}. No {@code model} key —
     * the subagent inherits the session model.
     *
     * @return the agent object, or null when the bundled prompt resource cannot be loaded (in
     * which case the config stays as before — the agent simply is not defined inline)
     */
    private static @Nullable JsonObject inlineExploreAgent() {
        String prompt = bundledExplorePrompt();
        if (prompt == null) {
            return null;
        }
        JsonObject agent = new JsonObject();
        agent.addProperty("description", "Fast read-only subagent for codebase exploration");
        agent.addProperty("mode", "subagent");

        // Rules are last-match-wins and follow the built-in explore's catch-all deny and the top-level
        // denies, so the sub-agent reaches code only through these tools. execute is the path to MCP
        // tools in Code Mode; shell is denied again because the built-in explore allows it.
        JsonArray permissions = new JsonArray();
        permissions.add(permissionRule("execute", "allow"));
        for (String tool : EXPLORE_ALLOWED_MCP_TOOLS) {
            permissions.add(permissionRule(tool, "allow"));
        }
        for (String tool : EXPLORE_DENIED_MCP_TOOLS) {
            permissions.add(permissionRule(tool, "deny"));
        }
        for (String tool : List.of("edit", "shell", "question")) {
            permissions.add(permissionRule(tool, "deny"));
        }
        agent.add("permissions", permissions);

        // ConfigAgent.Info.system is a plain string.
        agent.addProperty("system", prompt);
        return agent;
    }

    private static JsonObject permissionRule(String action, String effect) {
        JsonObject rule = new JsonObject();
        rule.addProperty("action", action);
        rule.addProperty("resource", "*");
        rule.addProperty("effect", effect);
        return rule;
    }

    /**
     * The markdown body (frontmatter stripped) of the bundled
     * {@code agents/opencode/ide-explore.md} prompt.
     */
    private static @Nullable String bundledExplorePrompt() {
        try (InputStream in = OpenCodeClient.class.getResourceAsStream("/agents/opencode/ide-explore.md")) {
            if (in == null) {
                return null;
            }
            String content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return stripFrontmatter(content);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Strips v1-style YAML frontmatter from a bundled agent prompt: the v2 inline
     * definition carries its own metadata, so the file's frontmatter (permission map,
     * model pin) must not leak into the system prompt. The closing fence is located by
     * scanning for a line whose trimmed content is {@code ---} (lenient about
     * indentation and trailing whitespace); an {@code indexOf} search would
     * cut at a {@code ---} inside a multi-line YAML value and leak the rest of the
     * frontmatter into the prompt. Returns null when the content is unusable (an
     * unclosed frontmatter fence, or nothing left after stripping). Package-private
     * for unit testing.
     */
    static @Nullable String stripFrontmatter(String content) {
        String body = content;
        if (content.startsWith("---")) {
            String[] lines = content.split("\n", -1);
            int fence = -1;
            for (int i = 1; i < lines.length; i++) {
                if (lines[i].trim().equals("---")) {
                    fence = i;
                    break;
                }
            }
            if (fence < 0) {
                return null;
            }
            body = String.join("\n", Arrays.asList(lines).subList(fence + 1, lines.length));
        }
        String prompt = body.strip();
        return prompt.isEmpty() ? null : prompt;
    }

    private static JsonArray permissionDenyRules() {
        JsonArray rules = new JsonArray();
        for (String action : ACTIONS_TO_DENY) {
            rules.add(permissionRule(action, "deny"));
        }
        return rules;
    }

    @Override
    protected String extractSubAgentType(@NotNull JsonObject params, @NotNull String resolvedTitle,
                                         @Nullable JsonObject argumentsObj) {
        if (SUB_AGENT_TOOLS.contains(resolvedTitle)) {
            return extractTaskSubAgentType(params);
        }
        return super.extractSubAgentType(params, resolvedTitle, argumentsObj);
    }

    /**
     * Extracts the sub-agent type from the rawInput of a sub-agent tool call: {@code subagent_type} for
     * the {@code task} tool, {@code agent} for the {@code subagent} tool of OpenCode 2.3. Returns
     * {@code "general"} when neither is present, which is the case for the first tool_call: OpenCode
     * sends it with empty input and the real type follows in a tool_call_update
     * ({@link com.github.catatafishen.agentbridge.ui.SubAgentArguments}).
     */
    static String extractTaskSubAgentType(JsonObject params) {
        JsonObject raw = params.has(KEY_RAW_INPUT) && params.get(KEY_RAW_INPUT).isJsonObject()
            ? params.getAsJsonObject(KEY_RAW_INPUT) : null;
        if (raw != null) {
            for (String key : SUB_AGENT_TYPE_KEYS) {
                JsonElement value = raw.get(key);
                if (value != null && value.isJsonPrimitive() && !value.getAsString().isBlank()) {
                    return value.getAsString();
                }
            }
        }
        return GENERAL_AGENT;
    }

    /**
     * OpenCode 2.3's {@code subagent} tool runs the sub-agent in the background: the tool call completes at
     * once with a note that names the sub-agent's session.
     */
    @Override
    public @Nullable String backgroundSubAgentSessionId(@Nullable String subAgentResult) {
        return OpenCodeBackgroundSubAgent.sessionIdOfLaunch(subAgentResult);
    }

    @Override
    @Nullable
    protected JsonObject parseToolCallArguments(@NotNull JsonObject params) {
        JsonObject fromRawInput = extractRawInputArgs(params);
        return fromRawInput != null ? fromRawInput : super.parseToolCallArguments(params);
    }

    /**
     * OpenCode reports compaction (including {@code /compact}) through its own
     * {@code _meta["opencode/compaction"]} marker on {@code session_info_update} unless the standard
     * capability is advertised; see {@link OpenCodeCompactionMarker}.
     */
    @Override
    protected @Nullable SessionUpdate parseAgentSpecificUpdate(@NotNull JsonObject update) {
        return OpenCodeCompactionMarker.parse(update);
    }

    /**
     * Extracts tool call arguments from the {@code rawInput} field.
     * Returns {@code null} if rawInput is absent or empty.
     */
    @Nullable
    static JsonObject extractRawInputArgs(JsonObject params) {
        if (params.has(KEY_RAW_INPUT) && params.get(KEY_RAW_INPUT).isJsonObject()) {
            JsonObject raw = params.getAsJsonObject(KEY_RAW_INPUT);
            if (!raw.entrySet().isEmpty()) {
                return raw;
            }
        }
        return null;
    }

    @Override
    protected String resolveToolId(String protocolTitle) {
        return stripToolPrefix(protocolTitle);
    }

    /**
     * Strips the {@code agentbridge_} prefix from an OpenCode tool title.
     */
    public static String stripToolPrefix(String protocolTitle) {
        return protocolTitle.replaceFirst("^agentbridge_", "");
    }

    @Override
    protected boolean isMcpToolTitle(@org.jetbrains.annotations.NotNull String protocolTitle) {
        return hasToolPrefix(protocolTitle);
    }

    /**
     * Returns {@code true} if the title starts with the OpenCode MCP tool prefix.
     */
    static boolean hasToolPrefix(String protocolTitle) {
        return protocolTitle.startsWith("agentbridge_");
    }

    @Override
    public boolean requiresInlineReferences() {
        return true;
    }

    @Override
    protected boolean supportsAuthenticate() {
        return false;
    }

    @Override
    public @Nullable java.nio.file.Path getSessionDirectory() {
        java.io.File dir = com.github.catatafishen.agentbridge.session.exporters.ExportUtils.sessionsDir(project);
        return dir.isDirectory() ? dir.toPath() : null;
    }

    @Override
    protected String loadSession(String cwd, String sessionId) throws InterruptedException, ExecutionException, TimeoutException {
        String result = sendLoadSessionRequest("session/resume", cwd, sessionId);
        markSessionHistoryLoadedInternally();
        return result;
    }

    /**
     * The plugin-side Autopilot / Supervised switch. OpenCode advertises no autopilot option of its
     * own, so the plugin provides one, shown in the same dropdown as Kiro's.
     */
    static com.github.catatafishen.agentbridge.bridge.SessionOption autopilotSessionOption(boolean enabled) {
        String current = enabled ? AutopilotPolicy.AUTOPILOT : AutopilotPolicy.SUPERVISED;
        return new com.github.catatafishen.agentbridge.bridge.SessionOption(
            AutopilotPolicy.OPTION_KEY, "Autopilot",
            List.of(AutopilotPolicy.AUTOPILOT, AutopilotPolicy.SUPERVISED),
            Map.of(AutopilotPolicy.AUTOPILOT, "Autopilot", AutopilotPolicy.SUPERVISED, "Supervised"), current);
    }

    @Override
    protected List<com.github.catatafishen.agentbridge.bridge.SessionOption> localSessionOptions() {
        return List.of(autopilotSessionOption(autopilot));
    }

    @Override
    protected boolean applyLocalSessionOption(@org.jetbrains.annotations.NotNull String key,
                                              @org.jetbrains.annotations.NotNull String value) {
        if (!AutopilotPolicy.OPTION_KEY.equals(key)) {
            return false;
        }
        // The permission gate reads the stored choice (PsiBridgeService); this only keeps the
        // dropdown's selected value in step with it.
        autopilot = AutopilotPolicy.isAutopilot(value);
        return true;
    }

    /**
     * AgentBridge is registered in the launch config (see {@link #buildInitConfig}); sending it again per
     * session would register the same server twice. OpenCode rejects a missing {@code mcpServers} with
     * -32602, so session/new and session/resume get an empty list.
     */
    @Override
    protected void customizeNewSession(String cwd, int mcpPort, JsonObject params) {
        params.add("mcpServers", new JsonArray());
    }

    /**
     * OpenCode takes model changes as the {@code model} session config option; it has no
     * {@code session/set_model}.
     */
    @Override
    protected void sendSetModel(String sessionId, String modelId) {
        JsonObject params = new JsonObject();
        params.addProperty("sessionId", sessionId);
        params.addProperty("configId", configOptionId(ConfigOptionLookup.MODEL));
        params.addProperty("value", modelId);
        try {
            transport.sendRequest("session/set_config_option", params)
                .whenComplete(this::applyConfigOptionEcho)
                .get(SET_CONFIG_OPTION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(setModelFailure(modelId), e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException(setModelFailure(modelId), e);
        }
    }

    private static final long SET_CONFIG_OPTION_TIMEOUT_SECONDS = 10;

    private String setModelFailure(String modelId) {
        return displayName() + ": failed to set model " + modelId + " via session/set_config_option";
    }
}
