package com.github.catatafishen.agentbridge.client.claude;

import com.github.catatafishen.agentbridge.acp.protocol.PromptRequest;
import com.github.catatafishen.agentbridge.bridge.AgentConfig;
import com.github.catatafishen.agentbridge.bridge.McpStdioLaunch;
import com.github.catatafishen.agentbridge.bridge.SessionOption;
import com.github.catatafishen.agentbridge.bridge.TransportType;
import com.github.catatafishen.agentbridge.client.ClientException;
import com.github.catatafishen.agentbridge.client.ClientPromptException;
import com.github.catatafishen.agentbridge.custommcp.CustomMcpRegistrar;
import com.github.catatafishen.agentbridge.custommcp.CustomMcpSettings;
import com.github.catatafishen.agentbridge.model.ContentBlock;
import com.github.catatafishen.agentbridge.model.Model;
import com.github.catatafishen.agentbridge.model.PlanUsage;
import com.github.catatafishen.agentbridge.model.PromptResponse;
import com.github.catatafishen.agentbridge.model.SessionUpdate;
import com.github.catatafishen.agentbridge.launch.HostEnvironment;
import com.github.catatafishen.agentbridge.launch.LaunchEnvironment;
import com.github.catatafishen.agentbridge.launch.LaunchEnvironments;
import com.github.catatafishen.agentbridge.launch.LaunchRequest;
import com.github.catatafishen.agentbridge.launch.McpUrls;
import com.github.catatafishen.agentbridge.services.ActiveAgentManager;
import com.github.catatafishen.agentbridge.services.AgentProfile;
import com.github.catatafishen.agentbridge.services.GenericSettings;
import com.github.catatafishen.agentbridge.services.McpInjectionMethod;
import com.github.catatafishen.agentbridge.services.PermissionInjectionMethod;
import com.github.catatafishen.agentbridge.services.PlanUsageService;
import com.github.catatafishen.agentbridge.services.ToolRegistry;
import com.github.catatafishen.agentbridge.session.SessionSwitchService;
import com.github.catatafishen.agentbridge.session.exporters.ExportUtils;
import com.github.catatafishen.agentbridge.settings.ProfileBinaryDetector;
import com.github.catatafishen.agentbridge.settings.ShellEnvironment;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.ide.util.PropertiesComponent;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.util.SystemProperties;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Claude CLI implementation that drives the {@code claude} CLI binary in
 * bidirectional {@code --input-format stream-json --output-format stream-json} mode.
 *
 * <p>Authentication is handled entirely by the {@code claude} subprocess using the
 * OAuth credentials stored by {@code claude /login} — no Anthropic API key is
 * required. Multi-turn conversations are maintained via {@code --resume <session-id>},
 * where the session ID is extracted from the CLI's {@code stream-json} output.</p>
 *
 * <p>The bidirectional protocol keeps stdin open after writing the user message as a JSON
 * envelope ({@code {"type":"user","message":{...}}}). When the CLI sends a
 * {@code control_request} event (e.g. a {@code can_use_tool} permission check), this client
 * writes a {@code control_response} back to stdin to auto-approve. Stdin is closed once the
 * {@code result} event arrives (or on cancellation).</p>
 *
 * <p>If an MCP port is provided ({@code > 0}), a temporary MCP config file is written
 * and passed via {@code --mcp-config} so the CLI can call IDE tools from the plugin's
 * MCP server.</p>
 */
public final class ClaudeClient extends AbstractClaudeClient {

    private static final Logger LOG = Logger.getInstance(ClaudeClient.class);

    public static final String PROFILE_ID = "claude-cli";

    @Override
    public String agentId() {
        return PROFILE_ID;
    }

    @Override
    public String displayName() {
        return profile.getDisplayName();
    }

    @Override
    public boolean isConnected() {
        return isHealthy();
    }

    public static final String PROP_CLI_RESUME_SESSION_ID = PROFILE_ID + ".cliResumeSessionId";
    private static final String PROP_CLI_SESSION_COST = PROFILE_ID + ".cliSessionCostUsd";
    private static final String FIELD_SESSION_ID = "session_id";
    private static final String SUBTYPE_ERROR = "error";
    private static final String STOP_REASON_END_TURN = "end_turn";
    private static final String PROFILE_FLAG = "--profile";
    private static final String MCP_CONFIG_FLAG = "--mcp-config";
    private static final int STDERR_BUFFER_MAX_LINES = 100;
    private static final String SUBTYPE_INIT = "init";
    private static final String FIELD_SLASH_COMMANDS = "slash_commands";

    /**
     * Claude Code built-in tools that read, write or run things behind the IDE's back, suppressed
     * when the profile enables {@code excludeAgentBuiltInTools}. The CLI also removes them from
     * sub-agents, so the {@code Task} (Agent) tool stays available and sub-agents work through
     * the AgentBridge MCP tools.
     */
    static final List<String> DISABLED_BUILT_IN_TOOLS = List.of(
        "Bash", "BashOutput", "KillBash", "PowerShell",
        "Edit", "Write", "Read", "NotebookEdit",
        "Glob", "Grep", "TodoWrite");

    @NotNull
    public static AgentProfile createDefaultProfile() {
        AgentProfile p = new AgentProfile();
        p.setId(PROFILE_ID);
        p.setDisplayName("Claude Code CLI");
        p.setBuiltIn(true);
        p.setExperimental(false);
        p.setTransportType(TransportType.CLAUDE_CLI);
        p.setDescription("""
            Claude Code CLI profile — experimental support. Drives the locally-installed \
            'claude' binary in --print mode via subprocess. \
            Uses your Claude subscription — no Anthropic API key required. \
            Install the CLI from code.claude.com and run 'claude /login' once to set up.""");
        p.setBinaryName("claude");
        p.setAlternateNames(List.of());
        p.setInstallHint("Install the Claude CLI from code.claude.com and run 'claude /login'.");
        p.setInstallUrl("https://code.claude.com");
        p.setSupportsOAuthSignIn(false);
        p.setAcpArgs(List.of());
        p.setMcpMethod(McpInjectionMethod.CONFIG_FLAG);
        p.setSupportsMcpConfigFlag(true);
        p.setSupportsModelFlag(true);
        // requiresResourceDuplication removed (always false for CLI agents)
        p.setExcludeAgentBuiltInTools(true);
        p.setUsePluginPermissions(true);
        p.setPermissionInjectionMethod(PermissionInjectionMethod.NONE);
        p.setPrependInstructionsTo("");  // Claude CLI gets instructions via MCP initialize, not file prepend
        return p;
    }

    /**
     * Factory for creating subprocesses. Default uses {@link ProcessBuilder};
     * tests can inject a mock to supply pre-canned SSE streams.
     */
    @FunctionalInterface
    interface ProcessFactory {
        Process start(List<String> command, Map<String, String> environment, @Nullable File workDir) throws IOException;
    }

    private static final ProcessFactory DEFAULT_PROCESS_FACTORY = (cmd, env, workDir) -> {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().putAll(env);
        if (workDir != null) pb.directory(workDir);
        pb.redirectErrorStream(false);
        return pb.start();
    };

    private final AgentProfile profile;
    private final Project project;
    private final int mcpPort;
    private final AgentConfig config;
    private final ProcessFactory processFactory;
    /**
     * Where plan usage goes: the IDE's plan usage service for a client the IDE creates, nowhere for one built by the
     * test constructor. Tests may replace it before a prompt starts the thread that reads it.
     */
    private BiConsumer<String, PlanUsage> planUsageSink = (profileId, usage) -> {
        // A client built by the test constructor has no IDE to report to.
    };
    /**
     * The model saved for this profile: the one the next session starts on.
     */
    private final Supplier<String> savedModel;

    /**
     * Maps plugin session ID → CLI session ID (for --resume).
     */
    private final Map<String, String> cliSessionIds = new ConcurrentHashMap<>();
    /**
     * Bumped whenever the resume IDs are dropped (New Chat, stop). A run started before that must not write its CLI
     * session ID back: New Chat does not stop a running prompt, and its late init or result would revive the old chat.
     */
    private final AtomicInteger resumeGeneration = new AtomicInteger();
    private final ClaudeSessionCost sessionCost = new ClaudeSessionCost();
    private final ClaudeContextGauge contextGauge = new ClaudeContextGauge();
    private final Map<String, Process> activeProcesses = new ConcurrentHashMap<>();
    /**
     * Slash commands reported by the CLI in the {@code system/init} event.
     */
    private final List<String> availableSlashCommands = new CopyOnWriteArrayList<>();
    private final ClaudeModelCatalog modelCatalog = new ClaudeModelCatalog();

    private String resolvedBinaryPath;
    /** Where each prompt's CLI process runs; resolved in {@link #start()} before the binary. */
    private LaunchEnvironment launchEnvironment = HostEnvironment.INSTANCE;

    public ClaudeClient(@NotNull AgentProfile profile,
                        @NotNull AgentConfig config,
                        @Nullable ToolRegistry registry,
                        @Nullable Project project,
                        int mcpPort) {
        this(profile, config, registry, project, mcpPort, DEFAULT_PROCESS_FACTORY,
            () -> project != null ? new GenericSettings(profile.getId(), project).getSelectedModel() : null);
        planUsageSink = (profileId, usage) -> PlanUsageService.getInstance().report(profileId, usage);
    }

    /**
     * Test constructor allowing injection of a custom process factory and saved model.
     */
    ClaudeClient(@NotNull AgentProfile profile,
                 @NotNull AgentConfig config,
                 @Nullable ToolRegistry registry,
                 @Nullable Project project,
                 int mcpPort,
                 @NotNull ProcessFactory processFactory,
                 @NotNull Supplier<String> savedModel) {
        super(registry);
        this.profile = profile;
        this.config = config;
        this.project = project;
        this.mcpPort = mcpPort;
        this.processFactory = processFactory;
        this.savedModel = savedModel;
    }

    // ── AgentClient lifecycle ────────────────────────────────────────────────

    @Override
    public void start() throws ClientException {
        try {
            launchEnvironment = LaunchEnvironments.requireForAgent(PROFILE_ID, profile.getDisplayName());
        } catch (IOException e) {
            throw new ClientException(e.getMessage(), e, false);
        }
        resolvedBinaryPath = resolveBinary();
        started = true;
        LOG.info("ClaudeClient started for profile: " + profile.getDisplayName());
    }

    @Override
    public boolean isHealthy() {
        return started;
    }

    @Override
    public List<String> getAvailableCommands() {
        return List.copyOf(availableSlashCommands);
    }

    @Override
    public void stop() {
        started = false;
        setCurrentSession(null);
        activeProcesses.values().forEach(Process::destroyForcibly);
        activeProcesses.clear();
        resumeGeneration.incrementAndGet();
        cliSessionIds.clear();
        sessionModels.clear();
        sessionCancelled.clear();
        modelCatalog.clear();
    }

    @Override
    public void clearPersistedSession() {
        // Wipe the resume ID so the next createSession() starts a completely fresh Claude CLI
        // conversation without --resume.  Called when the user explicitly requests a new chat.
        resumeGeneration.incrementAndGet();
        cliSessionIds.clear();
        sessionCost.clear();
        if (project != null) {
            // clearClaudeResumeState unsets both PropertiesComponent and the file-based fallback.
            SessionSwitchService.getInstance(project).clearClaudeResumeState();
            PropertiesComponent.getInstance(project).unsetValue(PROP_CLI_SESSION_COST);
        }
    }

    // ── Session management ───────────────────────────────────────────────────

    @Override
    public @NotNull String createSession(@Nullable String cwd) {
        String sessionId = UUID.randomUUID().toString();
        sessionCancelled.put(sessionId, new AtomicBoolean(false));

        if (project != null) {
            CustomMcpSettings.getInstance(project).resetCurrentStatesToDefault();
            CustomMcpRegistrar.getInstance(project).syncRegistrations();

            // Seed cliSessionIds from any pending session-switch export so that buildCommand
            // can add --resume on the very first prompt of this session.
            PropertiesComponent props = PropertiesComponent.getInstance(project);
            String resumeId = props.getValue(PROP_CLI_RESUME_SESSION_ID);
            sessionCost.restore(props.getValue(PROP_CLI_SESSION_COST));

            // Fall back to file-based resume ID — PropertiesComponent values set during
            // dispose() are lost on plugin hot-reload because IntelliJ flushes project state
            // before dispose runs.
            if (resumeId == null || resumeId.isEmpty()) {
                resumeId = SessionSwitchService.readAndConsumeClaudeResumeIdFile(
                    ExportUtils.sessionsDir(project).toPath());
            }

            if (resumeId != null && !resumeId.isEmpty()) {
                cliSessionIds.put(sessionId, resumeId);
                // Do NOT clear the prop here — if the plugin disconnects again before the next
                // successful result event re-persists the ID, we'd lose the only resume handle.
                // rememberCliSessionId() overwrites the prop on each successful result.
                // Claude CLI handles resume natively via --resume flag — the CLI loads
                // the full session context itself, so prompt injection is redundant.
                ActiveAgentManager.setInjectConversationHistory(project, false);
                LOG.info("Will resume Claude CLI session: " + resumeId + " (injection disabled)");
            }
        }

        LOG.info("Created ClaudeCLI session: " + sessionId);
        setCurrentSession(sessionId);
        return sessionId;
    }

    @Override
    public void cancelSession(@NotNull String sessionId) {
        AtomicBoolean flag = sessionCancelled.get(sessionId);
        if (flag != null) flag.set(true);
        // Forcibly terminate every live subprocess, not just the one for `sessionId`. The
        // Claude CLI drives a single conversation, so any additional live process is an
        // orphaned turn (e.g., one dispatched concurrently before Stop was pressed). Killing
        // all of them guarantees Stop halts the agent — guarding the bug where a second
        // `claude` process kept running to end_turn after the user pressed Stop.
        activeProcesses.forEach((id, proc) -> {
            AtomicBoolean f = sessionCancelled.get(id);
            if (f != null) f.set(true);
            if (proc != null) proc.destroyForcibly();
        });
        activeProcesses.clear();
    }

    // ── Session options ──────────────────────────────────────────────────────

    private static final String EFFORT_KEY = "effort";
    private static final String EFFORT_LABEL = "Effort";

    /**
     * {@code --effort} levels for a model the CLI did not describe. Saved per model: the same level costs
     * differently on each model, so a user may want a different one on each.
     */
    private static final SessionOption EFFORT_OPTION = SessionOption.perModel(
        EFFORT_KEY, EFFORT_LABEL,
        List.of("", "low", "medium", "high", "max"), null
    );

    /**
     * The effort levels of the session's model, or before a session of the saved model, as the CLI lists them; no
     * effort option for a model that takes none.
     */
    @Override
    public @NotNull List<SessionOption> listSessionOptions() {
        String sessionId = currentSessionId;
        String modelId = sessionId != null ? sessionModels.get(sessionId) : null;
        Model model = modelCatalog.find(modelId != null ? modelId : savedModel.get());
        List<String> levels = model != null ? ClaudeModelCatalog.effortLevels(model) : null;
        if (levels == null) return List.of(EFFORT_OPTION);
        if (levels.isEmpty()) return List.of();
        List<String> values = new ArrayList<>(levels.size() + 1);
        values.add("");
        values.addAll(levels);
        return List.of(SessionOption.perModel(EFFORT_KEY, EFFORT_LABEL, values, null));
    }

    // ── Model listing ────────────────────────────────────────────────────────

    /**
     * Listed when the CLI cannot list its models, e.g. before {@code claude /login}.
     */
    private static final List<Model> FALLBACK_MODELS = List.of(
        new Model("default", "Default (recommended)", null, null),
        new Model("opus", "Opus", null, null),
        new Model("sonnet", "Sonnet", null, null),
        new Model("fable", "Fable", null, null),
        new Model("haiku", "Haiku", null, null)
    );

    /**
     * The CLI's own models, then the profile's custom models and the saved model when it does not list them. Runs
     * the CLI once per client start; call it off the UI thread.
     */
    @Override
    public @NotNull List<Model> getAvailableModels() {
        List<Model> reported = resolvedBinaryPath != null
            ? modelCatalog.load(() -> launch(streamJsonCommand()))
            : null;
        List<Model> models = reported != null ? reported : FALLBACK_MODELS;
        Set<String> knownIds = new HashSet<>();
        for (Model model : models) {
            knownIds.add(model.id());
        }
        List<Model> merged = new ArrayList<>(models);
        for (String id : profile.getCustomCliModels()) {
            String trimmed = id.trim();
            if (!trimmed.isEmpty() && knownIds.add(trimmed)) {
                merged.add(new Model(trimmed, trimmed, null, null));
            }
        }
        String saved = savedModel.get();
        if (saved != null && !saved.isBlank() && knownIds.add(saved)) {
            LOG.info("Keeping the saved model " + saved + ", which the Claude CLI does not list");
            merged.add(new Model(saved, saved, null, null));
        }
        return Collections.unmodifiableList(merged);
    }

    @Override
    public boolean supportsModelGrouping() {
        return true;
    }

    // ── Prompt execution ─────────────────────────────────────────────────────

    @Override
    public @NotNull PromptResponse sendPrompt(@NotNull PromptRequest request,
                                              @NotNull Consumer<SessionUpdate> onUpdate)
        throws ClientException, ClientPromptException {
        ensureStarted();
        String sessionId = request.sessionId();
        AtomicBoolean cancelled = sessionCancelled.computeIfAbsent(sessionId, k -> new AtomicBoolean(false));
        cancelled.set(false);

        String resolvedModel = resolveModel(sessionId, request.modelId());
        boolean isNewSession = !cliSessionIds.containsKey(sessionId);
        String rawPrompt = extractPromptText(request.prompt());
        List<ContentBlock.Image> imageBlocks = extractImageBlocks(request.prompt());
        String fullPrompt = buildFullPrompt(rawPrompt, isNewSession);
        List<String> cmd = buildCommand(sessionId, resolvedModel);

        // Wrap text chunks as AgentMessageChunk updates
        Consumer<String> onChunk = chunk ->
            onUpdate.accept(new SessionUpdate.AgentMessageChunk(List.of(new ContentBlock.Text(chunk))));

        Path mcpConfig = null;
        try {
            if (launchEnvironment.supportsStdioMcp()) {
                mcpConfig = writeMcpConfigIfNeeded();
                if (mcpConfig != null) {
                    cmd.add(MCP_CONFIG_FLAG);
                    cmd.add(mcpConfig.toString());
                }
            } else if (mcpPort > 0) {
                // The stdio proxy is preferred where it can run (see writeMcpConfigIfNeeded), but
                // neither a host temp file nor the host's java/jar paths exist in another launch
                // environment. HTTP is the only option there; the entry is passed inline because
                // the CLI accepts JSON strings for this flag.
                cmd.add(MCP_CONFIG_FLAG);
                cmd.add(buildHttpMcpConfigJson(McpUrls.http(launchEnvironment.mcpHost(), mcpPort, "/mcp")));
            }
            String stopReason = runSubprocess(sessionId, cmd, fullPrompt, imageBlocks, onChunk, onUpdate, cancelled);
            return new PromptResponse(stopReason, null);
        } finally {
            if (mcpConfig != null) {
                try {
                    Files.deleteIfExists(mcpConfig);
                } catch (IOException e) {
                    LOG.debug("Could not delete temp MCP config: " + e.getMessage());
                }
            }
        }
    }

    /**
     * Extract image content blocks from the prompt.
     */
    @NotNull
    static List<ContentBlock.Image> extractImageBlocks(@NotNull List<ContentBlock> blocks) {
        List<ContentBlock.Image> images = new ArrayList<>();
        for (ContentBlock block : blocks) {
            if (block instanceof ContentBlock.Image img) {
                images.add(img);
            }
        }
        return images;
    }

    /**
     * Extract plain text from content blocks, inlining resource file content.
     */
    @NotNull
    static String extractPromptText(@NotNull List<ContentBlock> blocks) {
        StringBuilder sb = new StringBuilder();
        for (ContentBlock block : blocks) {
            if (block instanceof ContentBlock.Text(String text)) {
                sb.append(text);
            } else if (block instanceof ContentBlock.Resource(ContentBlock.EmbeddedResourceContents rl)
                && rl.text() != null && !rl.text().isEmpty()) {
                sb.append("File: ").append(rl.uri()).append("\n```\n").append(rl.text()).append("\n```\n\n");
            }
        }
        return sb.toString();
    }

    /**
     * The CLI in bidirectional stream-json mode, with the profile's {@code --profile}.
     */
    @NotNull
    private List<String> streamJsonCommand() {
        List<String> cmd = new ArrayList<>();
        cmd.add(resolvedBinaryPath);
        cmd.add("--verbose");  // required for full assistant events (thinking blocks, tool events)
        cmd.add("--output-format");
        cmd.add("stream-json");
        cmd.add("--input-format");
        cmd.add("stream-json");  // bidirectional: enables control_request / control_response

        String profileName = extractProfileName(profile.getAcpArgs());
        if (profileName != null) {
            cmd.add(PROFILE_FLAG);
            cmd.add(profileName);
        }
        return cmd;
    }

    @NotNull
    private List<String> buildCommand(@NotNull String sessionId, @NotNull String model) {
        List<String> cmd = streamJsonCommand();

        // Suppress interactive terminal permission prompts. The control_request / control_response
        // protocol handles tool approval instead, so Claude must not open a TTY dialog.
        if (profile.isUsePluginPermissions()) {
            cmd.add("--dangerously-skip-permissions");
        }

        cmd.add("--model");
        cmd.add(model);

        cmd.addAll(buildToolRestrictionArgs(profile.isExcludeAgentBuiltInTools()));

        String effort = getSessionOption(sessionId, EFFORT_KEY);
        if (effort != null && !effort.isEmpty() && acceptsEffort(model, effort)) {
            cmd.add("--effort");
            cmd.add(effort);
        }

        String cliSessionId = cliSessionIds.get(sessionId);
        if (cliSessionId != null) {
            cmd.add("--resume");
            cmd.add(cliSessionId);
        }
        cmd.addAll(profile.parsedExtraCliArgs());
        return cmd;
    }

    /**
     * Whether {@code model} takes {@code --effort level}: a level saved for another model may not apply to it.
     */
    private boolean acceptsEffort(@NotNull String model, @NotNull String level) {
        Model listed = modelCatalog.find(model);
        List<String> levels = listed != null ? ClaudeModelCatalog.effortLevels(listed) : null;
        if (levels == null || levels.contains(level)) return true;
        LOG.info("Not passing --effort " + level + ": " + model + " takes " + levels);
        return false;
    }

    /**
     * Builds the CLI arguments that suppress {@link #DISABLED_BUILT_IN_TOOLS}. A denylist, because
     * {@code --tools} is an exhaustive allowlist that would also hide every MCP tool.
     *
     * @return {@code ["--disallowedTools", "Bash,Edit,..."]} when excluding, otherwise an empty list
     */
    @NotNull
    static List<String> buildToolRestrictionArgs(boolean excludeAgentBuiltInTools) {
        if (!excludeAgentBuiltInTools) {
            return List.of();
        }
        return List.of("--disallowedTools", String.join(",", DISABLED_BUILT_IN_TOOLS));
    }

    /**
     * Extract Claude CLI profile name from an args list if configured.
     * Looks for "--profile &lt;name&gt;" in the args list.
     *
     * @return the profile name, or null if not configured
     */
    @Nullable
    static String extractProfileName(@NotNull List<String> args) {
        for (int i = 0; i < args.size() - 1; i++) {
            if (PROFILE_FLAG.equals(args.get(i))) {
                return args.get(i + 1);
            }
        }
        return null;
    }

    private String runSubprocess(@NotNull String sessionId,
                                 @NotNull List<String> cmd,
                                 @NotNull String prompt,
                                 @NotNull List<ContentBlock.Image> imageBlocks,
                                 @Nullable Consumer<String> onChunk,
                                 @Nullable Consumer<SessionUpdate> onUpdate,
                                 @NotNull AtomicBoolean cancelled) throws ClientException, ClientPromptException {
        // Hoisted out of try so the auth-error catch can clean them up — otherwise a
        // ClaudeAuthRequiredException raised mid-stream would leak the running `claude`
        // subprocess and the stderr-drainer thread.
        Process proc = null;
        Thread stderrThread = null;
        try {
            LOG.info("Executing Claude CLI command: " + String.join(" ", cmd));

            proc = launch(cmd);
            activeProcesses.put(sessionId, proc);

            // Drain stderr on a background thread to prevent buffer deadlock
            StringBuilder stderrBuf = new StringBuilder();
            stderrThread = startStderrDrainer(proc, stderrBuf);

            // Write JSON user message; stdin is kept open for bidirectional control_response exchange.
            // handleStreamEvent closes stdin when the result event arrives; parseStreamOutput's
            // finally block closes it again as a safety net (double-close is a no-op).
            //
            // The prompt is written on its own thread, and stdout is read from here at once. The CLI
            // emits events (SessionStart hook output, ~30 KB with a few plugins) before it reads
            // stdin; written from this thread, the prompt would block on a full stdin pipe while the
            // CLI blocks on a full stdout pipe that nobody is draining yet: a deadlock.
            CliStdin stdin = new CliStdin(proc.getOutputStream());
            PromptWriter promptWriter = new PromptWriter(proc, stdin, prompt, imageBlocks);

            ClaudeResultError.Run errors = new ClaudeResultError.Run();
            String stopReason = parseStreamOutput(sessionId, proc, stdin, onChunk, onUpdate, cancelled, errors);
            proc.waitFor();
            stderrThread.join(2000);
            promptWriter.awaitFinished();
            activeProcesses.remove(sessionId);

            reportStderr(sessionId, stderrBuf, stopReason, onChunk);
            promptWriter.throwIfFailed(cancelled);
            if (!cancelled.get()) reportErrors(errors, onChunk);
            return stopReason;
        } catch (ClaudeAuthRequiredException e) {
            // Tear down the still-running `claude` process and the stderr drainer thread
            // before propagating — otherwise the subprocess would keep running until the JVM
            // exits and the drainer thread would leak indefinitely.
            cleanupSubprocess(proc, stderrThread);
            activeProcesses.remove(sessionId);
            // Message includes "authenticated" so AuthCommandBuilder.isAuthenticationError
            // recognises it and PromptOrchestrator triggers the SetupBanner.
            throw new ClientException(
                "Claude not authenticated: " + e.getMessage()
                    + " — run 'claude /login' in a terminal, then retry.",
                e, false);
        } catch (IOException e) {
            throw new ClientException("Failed to start claude process: " + e.getMessage(), e, true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ClientException("Interrupted waiting for claude process", e, false);
        }
    }

    /**
     * Fails the prompt with what the CLI said about a failed turn. The CLI keeps its session after one, so the next
     * prompt continues it.
     */
    private void reportErrors(@NotNull ClaudeResultError.Run errors, @Nullable Consumer<String> onChunk)
        throws ClientPromptException {
        String failure = errors.failure();
        if (failure != null) {
            throw new ClientPromptException("Prompt failed for " + displayName() + ": " + failure, null, true);
        }
        String notice = errors.unreportedNotice();
        if (notice != null && onChunk != null) onChunk.accept("\n" + notice);
    }

    /**
     * Logs what the CLI wrote to stderr and, when the turn produced no output, shows it to the user.
     */
    private void reportStderr(@NotNull String sessionId, @NotNull StringBuilder stderrBuf,
                              @NotNull String stopReason, @Nullable Consumer<String> onChunk) {
        String stderr = stderrBuf.toString().trim();
        if (stderr.isEmpty()) {
            return;
        }
        String cliSessionId = cliSessionIds.get(sessionId);
        if (cliSessionId != null) {
            LOG.warn("claude CLI stderr (resume=" + cliSessionId + "): " + stderr);
        } else {
            LOG.warn("claude CLI stderr: " + stderr);
        }
        if (stopReason.equals(STOP_REASON_END_TURN) && onChunk != null) {
            // No output was produced; surface the CLI error to the user
            onChunk.accept("\n[Claude CLI error: " + stderr + "]");
        }
    }

    /**
     * Best-effort termination + join — silently swallows further interruption.
     */
    private static void cleanupSubprocess(@Nullable Process proc, @Nullable Thread stderrThread) {
        if (proc != null && proc.isAlive()) {
            proc.destroy();
            try {
                if (!proc.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) {
                    proc.destroyForcibly();
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                proc.destroyForcibly();
            }
        }
        if (stderrThread != null) {
            try {
                stderrThread.join(2000);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    // ── stream-json parsing ──────────────────────────────────────────────────

    /**
     * Thrown from {@link #handleStreamEvent} when Claude reports an authentication failure
     * (e.g. "Invalid API key", "Please run /login"). Caught at the {@link #runSubprocess} level and
     * translated to {@link ClientException} so {@code PromptOrchestrator} can fire the auth banner.
     * <p>The plugin never inspects local credential stores; auth state is observed from this
     * runtime signal only. See {@code docs/AUTH-HANDLING.md}.
     */
    private static final class ClaudeAuthRequiredException extends RuntimeException {
        ClaudeAuthRequiredException(@NotNull String message) {
            super(message);
        }
    }

    /**
     * Heuristic check for Claude's various auth-failure messages. Patterns include:
     * "Invalid API key", "Please run /login", "Not authenticated", "Unauthorized", "401".
     */
    static boolean isClaudeAuthError(@Nullable String text) {
        if (text == null) return false;
        String lower = text.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("invalid api key")
            || lower.contains("please run /login")
            || lower.contains("please run `/login`")
            || lower.contains("not authenticated")
            || lower.contains("unauthorized")
            || lower.contains("authentication required")
            || lower.contains("401");
    }

    @NotNull
    private String parseStreamOutput(@NotNull String sessionId,
                                     @NotNull Process proc,
                                     @NotNull CliStdin stdin,
                                     @Nullable Consumer<String> onChunk,
                                     @Nullable Consumer<SessionUpdate> onUpdate,
                                     @NotNull AtomicBoolean cancelled,
                                     @NotNull ClaudeResultError.Run errors) throws IOException {
        String stopReason = STOP_REASON_END_TURN;
        int eventCount = 0;
        ClaudeSubAgentRouter subAgents = new ClaudeSubAgentRouter();
        // The command is built by now, so this is the ID the run was started with (--resume), or null.
        String resumedFrom = cliSessionIds.get(sessionId);
        int generation = resumeGeneration.get();
        ClaudeContextGauge.Run context = contextGauge.startRun();
        try (BufferedReader reader = new BufferedReader(
            new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while (!cancelled.get() && (line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;
                try {
                    JsonObject event = JsonParser.parseString(line).getAsJsonObject();
                    eventCount++;
                    logStreamEvent(event, line, eventCount);
                    stopReason = handleStreamEvent(
                        sessionId, event, stopReason, new StreamContext(stdin, subAgents, context, resumedFrom, generation, errors, onChunk, onUpdate));
                } catch (ClaudeAuthRequiredException e) {
                    // Re-throw so the surrounding runClaude(...) translates it to ClientException
                    // and PromptOrchestrator can fire markAuthError. Don't let the generic
                    // RuntimeException catch below swallow it.
                    throw e;
                } catch (RuntimeException e) {
                    LOG.debug("Could not parse stream-json line: " + line, e);
                }
            }
        } finally {
            stdin.closeQuietly();
        }
        if (cancelled.get()) {
            stopReason = "cancelled";
        } else if (onUpdate != null) {
            subAgents.unfinishedAtEndOfStream().forEach(onUpdate);
        }
        if (eventCount == 0) {
            LOG.warn("Claude CLI produced no stream-json events (session=" + sessionId + ")");
        } else {
            LOG.info("Claude CLI session complete: " + eventCount + " events, stopReason=" + stopReason);
        }
        return stopReason;
    }

    private static void logStreamEvent(@NotNull JsonObject event, @NotNull String line, int eventNumber) {
        String eventType = event.has(FIELD_TYPE) ? event.get(FIELD_TYPE).getAsString() : "unknown";
        LOG.debug("stream-json [" + eventNumber + "] type=" + eventType);
        if (LOG.isTraceEnabled()) {
            LOG.trace("stream-json [" + eventNumber + "] raw=" + line);
        }
    }

    /**
     * What handling one prompt's stream-json events needs besides the event itself.
     */
    private record StreamContext(@NotNull CliStdin stdin,
                                 @NotNull ClaudeSubAgentRouter subAgents,
                                 @NotNull ClaudeContextGauge.Run context,
                                 @Nullable String resumedFrom,
                                 int resumeGeneration,
                                 @NotNull ClaudeResultError.Run errors,
                                 @Nullable Consumer<String> onChunk,
                                 @Nullable Consumer<SessionUpdate> onUpdate) {
    }

    @NotNull
    private String handleStreamEvent(@NotNull String sessionId,
                                     @NotNull JsonObject event,
                                     @NotNull String currentStopReason,
                                     @NotNull StreamContext ctx) {
        String type = event.has(FIELD_TYPE) ? event.get(FIELD_TYPE).getAsString() : "";
        return switch (type) {
            case "system" -> {
                handleSystemEvent(sessionId, event, ctx);
                yield currentStopReason;
            }
            case "assistant" -> {
                streamAssistantMessage(event, ctx);
                yield currentStopReason;
            }
            case "tool_use" -> {
                emitToolCallStart(event, ctx.onUpdate());
                yield currentStopReason;
            }
            case "tool_result" -> {
                emitToolCallEnd(event, ctx.onUpdate());
                yield currentStopReason;
            }
            case "user" -> {
                handleUserEvent(event, ctx);
                yield currentStopReason;
            }
            case "control_request" -> {
                respondToControlRequest(event, ctx.stdin());
                yield currentStopReason;
            }
            case ClaudeRateLimitParser.EVENT_TYPE -> {
                reportPlanUsage(event);
                yield currentStopReason;
            }
            case "result" -> handleResultEvent(sessionId, event, ctx);
            default -> currentStopReason;
        };
    }

    /**
     * Passes on the plan usage a {@code rate_limit_event} reports, for the chat's Stats tab. An event without limit
     * windows (a refused request names only its error) is not usage and is skipped.
     */
    private void reportPlanUsage(@NotNull JsonObject event) {
        PlanUsage usage = ClaudeRateLimitParser.parse(event, Instant.now());
        if (usage == null) {
            LOG.debug("ClaudeClient: rate_limit_event without limit windows: " + event);
            return;
        }
        planUsageSink.accept(profile.getId(), usage);
    }

    /** Replaces where plan usage goes, for tests. */
    void setPlanUsageSink(@NotNull BiConsumer<String, PlanUsage> sink) {
        planUsageSink = sink;
    }

    /**
     * The init event lists the CLI's slash commands; task events report sub-agents starting and ending.
     * Init's session id is taken only while none is known ({@link #recordStartedCliSession}): after an invalid
     * {@code --resume}, init names a fresh session.
     */
    private void handleSystemEvent(@NotNull String sessionId, @NotNull JsonObject event, @NotNull StreamContext ctx) {
        SessionUpdate.ChildSessionStatus status = ctx.subAgents().taskStatus(event);
        if (status != null) {
            if (ctx.onUpdate() != null) ctx.onUpdate().accept(status);
            return;
        }
        if (!SUBTYPE_INIT.equals(event.has(FIELD_SUBTYPE) ? event.get(FIELD_SUBTYPE).getAsString() : null)) return;
        recordStartedCliSession(sessionId, event, ctx);
        if (event.has(FIELD_SLASH_COMMANDS)
            && event.get(FIELD_SLASH_COMMANDS).isJsonArray()) {
            List<String> cmds = new ArrayList<>();
            for (JsonElement el : event.getAsJsonArray(FIELD_SLASH_COMMANDS)) {
                String cmd = el.getAsString();
                cmds.add(cmd.startsWith("/") ? cmd : "/" + cmd);
            }
            availableSlashCommands.clear();
            availableSlashCommands.addAll(cmds);
            LOG.info("ClaudeClient: " + cmds.size() + " slash command(s) available: " + cmds);
        }
    }

    /**
     * Tool results arrive as a "user" event with tool_result content blocks.
     */
    private void handleUserEvent(@NotNull JsonObject event, @NotNull StreamContext ctx) {
        if (!event.has(FIELD_MESSAGE) || ctx.onUpdate() == null) return;
        JsonObject msg = event.getAsJsonObject(FIELD_MESSAGE);
        if (!msg.has(FIELD_CONTENT) || !msg.get(FIELD_CONTENT).isJsonArray()) return;
        ClaudeSubAgentRouter subAgents = ctx.subAgents();
        Consumer<SessionUpdate> target = subAgents.target(subAgents.childId(event), ctx.onUpdate());
        for (JsonElement el : msg.getAsJsonArray(FIELD_CONTENT)) {
            if (!el.isJsonObject()) continue;
            JsonObject block = el.getAsJsonObject();
            String blockType = block.has(FIELD_TYPE) ? block.get(FIELD_TYPE).getAsString() : "";
            String toolUseId = block.has(FIELD_TOOL_USE_ID) ? block.get(FIELD_TOOL_USE_ID).getAsString() : "";
            if ("tool_result".equals(blockType) && !subAgents.isHandbackResult(toolUseId)) {
                emitToolCallEnd(block, subAgents.toolResult(toolUseId, extractToolResultContent(block)), target);
            }
        }
    }

    /**
     * Records the CLI session a run started, from its {@code init} event, when none is known yet. A first turn that
     * never gets a successful {@code result} (Stop, an error, a crash, an IDE restart) still leaves its prompt in that
     * CLI session, so the next prompt must resume it rather than start a new one. A known ID is never replaced here:
     * when a {@code --resume} fails, Claude starts a fresh session, and following it would drop the context.
     */
    private void recordStartedCliSession(@NotNull String sessionId, @NotNull JsonObject initEvent,
                                         @NotNull StreamContext ctx) {
        if (cliSessionIds.containsKey(sessionId)) return;
        String cliId = initEvent.has(FIELD_SESSION_ID) ? initEvent.get(FIELD_SESSION_ID).getAsString() : null;
        if (cliId == null || cliId.isEmpty()) return;
        if (rememberCliSessionId(sessionId, cliId, ctx)) {
            LOG.info("Claude CLI started session " + cliId + "; recorded for --resume");
        }
    }

    /**
     * Keeps {@code cliId} as the session's resume ID, also across a reconnect or an IDE restart, unless the resume
     * IDs were dropped since the run started ({@link #resumeGeneration}). Returns whether it was kept.
     */
    private boolean rememberCliSessionId(@NotNull String sessionId, @NotNull String cliId, @NotNull StreamContext ctx) {
        if (ctx.resumeGeneration() != resumeGeneration.get()) {
            LOG.info("Claude CLI session " + cliId + " not recorded: the chat was reset while it ran");
            return false;
        }
        cliSessionIds.put(sessionId, cliId);
        if (project != null) {
            PropertiesComponent.getInstance(project).setValue(PROP_CLI_RESUME_SESSION_ID, cliId);
        }
        return true;
    }

    @NotNull
    private String handleResultEvent(@NotNull String sessionId,
                                     @NotNull JsonObject event,
                                     @NotNull StreamContext ctx) {
        boolean isError = ClaudeResultError.isFailed(event);
        String resumedFrom = ctx.resumedFrom();
        String cliId = event.has(FIELD_SESSION_ID) ? event.get(FIELD_SESSION_ID).getAsString() : null;
        if (cliId != null && !isError) {
            // Authoritative update: persist the CLI session ID so a reconnection can resume.
            // On error, keep the last known-good ID — that way the next prompt still
            // retries --resume with the same ID rather than following Claude to a
            // potentially fresh (context-less) session.
            rememberCliSessionId(sessionId, cliId, ctx);
        }
        // A failed run's cost is recorded too, so that it is not charged to the next turn.
        ClaudeContextGauge.Reading context = ctx.context().onResult(event);
        emitUsageStats(event, cliId != null ? cliId : resumedFrom, resumedFrom, context, isError ? null : ctx.onUpdate());
        // Close stdin so profile-based sessions (which keep stdout open waiting
        // for the next message) receive the EOF signal and exit cleanly.
        ctx.stdin().closeQuietly();
        ctx.errors().onResult(isError ? handleResultError(sessionId, event, ctx) : null);
        return isError ? SUBTYPE_ERROR : STOP_REASON_END_TURN;
    }

    /** What the CLI says about a failed turn, for the prompt to fail with once the CLI has exited. */
    @NotNull
    private static String handleResultError(@NotNull String sessionId,
                                          @NotNull JsonObject event,
                                          @NotNull StreamContext ctx) {
        String errorText = ClaudeResultError.describe(event);
        LOG.warn("Claude CLI error (session=" + sessionId + "): " + errorText);
        String resumedFrom = ctx.resumedFrom();
        if (resumedFrom != null && !ClaudeResultError.isApiError(event)) {
            LOG.warn("Session was resumed with --resume " + resumedFrom
                + " — the error may indicate the session file is invalid or corrupted");
        }
        if (ClaudeResultError.isAuthFailure(event, errorText)) {
            // Surface auth errors as exceptions so PromptOrchestrator's existing
            // auth-error pipeline (markAuthError → SetupBanner) fires.
            // See docs/AUTH-HANDLING.md.
            throw new ClaudeAuthRequiredException(errorText);
        }
        return errorText;
    }

    private void streamAssistantMessage(@NotNull JsonObject event, @NotNull StreamContext ctx) {
        String childId = ctx.subAgents().childId(event);
        if (childId == null && ClaudeResultError.isApiErrorNotice(event)) {
            String notice = ClaudeResultError.noticeText(event);
            LOG.info("Claude CLI API error notice, shown only if the turn does not fail: " + notice);
            ctx.errors().onNotice(notice);
            return;
        }
        if (!event.has(FIELD_MESSAGE) || ctx.onUpdate() == null) return;
        JsonObject message = event.getAsJsonObject(FIELD_MESSAGE);
        if (childId == null) reportLiveContext(message, ctx);
        if (!message.has(FIELD_CONTENT)) return;
        AssistantMessage source = new AssistantMessage(
            childId,
            message.has("id") ? message.get("id").getAsString() : null,
            ctx.subAgents().target(childId, ctx.onUpdate()));
        for (JsonElement block : message.getAsJsonArray(FIELD_CONTENT)) {
            if (block.isJsonObject()) {
                streamContentBlock(block.getAsJsonObject(), source, ctx.subAgents());
            }
        }
    }

    /**
     * Moves the context gauge during the turn, once the model's window is known from an earlier turn.
     */
    private static void reportLiveContext(@NotNull JsonObject message, @NotNull StreamContext ctx) {
        ClaudeContextGauge.Reading reading = ctx.context().onAssistantMessage(message);
        if (reading != null && ctx.onUpdate() != null) {
            ctx.onUpdate().accept(new SessionUpdate.SessionUsage(reading.used(), reading.size(), null, null));
        }
    }

    /**
     * An assistant message being streamed: the sub-agent that wrote it ({@code childId}, null for the main
     * agent), its message id, and where its updates go.
     */
    private record AssistantMessage(@Nullable String childId, @Nullable String messageId,
                                    @NotNull Consumer<SessionUpdate> target) {
    }

    private void streamContentBlock(@NotNull JsonObject block, @NotNull AssistantMessage source,
                                    @NotNull ClaudeSubAgentRouter subAgents) {
        String blockType = block.has(FIELD_TYPE) ? block.get(FIELD_TYPE).getAsString() : "";
        if (BLOCK_TYPE_TEXT.equals(blockType) && block.has(BLOCK_TYPE_TEXT)) {
            String text = block.get(BLOCK_TYPE_TEXT).getAsString();
            if (!text.isEmpty()) source.target().accept(subAgents.text(source.childId(), source.messageId(), text));
        } else if (BLOCK_TYPE_THINKING.equals(blockType) && block.has(BLOCK_TYPE_THINKING)) {
            emitThought(block.get(BLOCK_TYPE_THINKING).getAsString(), source.target());
        } else if ("tool_use".equals(blockType)) {
            streamToolUse(block, source, subAgents);
        }
    }

    /**
     * A sub-agent's hand-back call shows as its text; every other tool call gets a chip.
     */
    private void streamToolUse(@NotNull JsonObject block, @NotNull AssistantMessage source,
                               @NotNull ClaudeSubAgentRouter subAgents) {
        String name = block.has("name") ? block.get("name").getAsString() : "";
        String id = block.has("id") ? block.get("id").getAsString() : "";
        if (ClaudeSubAgentRouter.HANDBACK_TOOL.equals(name) && !id.isEmpty()) {
            JsonObject input = block.has(FIELD_INPUT) && block.get(FIELD_INPUT).isJsonObject()
                ? block.getAsJsonObject(FIELD_INPUT) : new JsonObject();
            String report = subAgents.handback(source.childId(), id, input);
            if (report != null) source.target().accept(subAgents.text(source.childId(), id, report));
            return;
        }
        subAgents.toolCalled(source.childId(), name, id);
        emitToolCallStart(block, source.target());
    }

    /**
     * A sub-agent that the Agent tool started with {@code run_in_background} completes the tool call at once;
     * the result names the sub-agent's id, which its later events carry.
     */
    @Override
    public @Nullable String backgroundSubAgentSessionId(@Nullable String subAgentResult) {
        return ClaudeSubAgentRouter.backgroundAgentId(subAgentResult);
    }

    private static final String FIELD_MESSAGE = "message";
    private static final String FIELD_TOOL_USE_ID = "tool_use_id";
    private static final String FIELD_SUBTYPE = "subtype";
    private static final String FIELD_REQUEST_ID = "requestId";
    private static final String BLOCK_TYPE_TEXT = "text";
    private static final String BLOCK_TYPE_THINKING = "thinking";
    private static final String FIELD_TOTAL_COST_USD = "total_cost_usd";
    private static final String FIELD_USAGE = "usage";
    /** The API counts a prompt's uncached, cache-written and cache-read tokens apart; the prompt is their sum. */
    private static final List<String> INPUT_TOKEN_FIELDS = List.of(
        "input_tokens", "cache_creation_input_tokens", "cache_read_input_tokens");
    private static final String FIELD_OUTPUT_TOKENS = "output_tokens";

    /**
     * Extracts a human-readable string from a Claude CLI error element (string or object).
     */
    @NotNull
    static String extractErrorText(@NotNull JsonElement el) {
        if (el.isJsonPrimitive()) return el.getAsString();
        if (el.isJsonObject()) {
            JsonObject obj = el.getAsJsonObject();
            if (obj.has(FIELD_MESSAGE)) return obj.get(FIELD_MESSAGE).getAsString();
        }
        return el.toString();
    }

    private void emitToolCallStart(@NotNull JsonObject event, @Nullable Consumer<SessionUpdate> onUpdate) {
        LOG.info("[tool_use event] raw: " + event);
        String id = event.has("id") ? event.get("id").getAsString() : UUID.randomUUID().toString();
        String name = event.has("name") ? event.get("name").getAsString() : "tool";
        JsonObject input = event.has(FIELD_INPUT) ? event.getAsJsonObject(FIELD_INPUT) : new JsonObject();
        LOG.info("[tool_use event] extracted: id=" + id + ", name=" + name + ", input=" + input);
        emitToolCallStart(id, name, input, onUpdate);
    }

    private void emitToolCallEnd(@NotNull JsonObject event, @Nullable Consumer<SessionUpdate> onUpdate) {
        emitToolCallEnd(event, extractToolResultContent(event), onUpdate);
    }

    /**
     * Emits the end of the tool call in tool_result {@code event}, with {@code content} as its result.
     */
    private void emitToolCallEnd(@NotNull JsonObject event, @NotNull String content,
                                 @Nullable Consumer<SessionUpdate> onUpdate) {
        LOG.info("[tool_result event] raw: " + event);
        String toolUseId = event.has(FIELD_TOOL_USE_ID) ? event.get(FIELD_TOOL_USE_ID).getAsString() : "";
        boolean isError = event.has("is_error") && event.get("is_error").getAsBoolean();
        LOG.info("[tool_result event] extracted: toolUseId=" + toolUseId + ", isError=" + isError + ", contentLen=" + content.length());
        emitToolCallEnd(toolUseId, content, !isError, onUpdate);
    }

    /**
     * Emits a {@code result} event's token counts ({@code usage}: this run only, without its sub-agents), the turn's
     * cost (the change in {@code total_cost_usd}, the CLI session's running total, sub-agents included) and the
     * context after the turn, when known. With a null {@code onUpdate} the total is only recorded.
     */
    private void emitUsageStats(@NotNull JsonObject resultEvent, @Nullable String cliSessionId,
                                @Nullable String resumedFrom, @Nullable ClaudeContextGauge.Reading context,
                                @Nullable Consumer<SessionUpdate> onUpdate) {
        if (!resultEvent.has(FIELD_USAGE) && !resultEvent.has(FIELD_TOTAL_COST_USD) && context == null) return;
        JsonObject usage = resultEvent.has(FIELD_USAGE) && resultEvent.get(FIELD_USAGE).isJsonObject()
            ? resultEvent.getAsJsonObject(FIELD_USAGE) : null;
        int inputTokens = usage != null ? inputTokens(usage) : 0;
        int outputTokens = usage != null ? safeGetInt(usage, FIELD_OUTPUT_TOKENS) : 0;
        double costUsd = resultEvent.has(FIELD_TOTAL_COST_USD)
            ? turnCostUsd(safeGetDouble(resultEvent, FIELD_TOTAL_COST_USD), cliSessionId, resumedFrom)
            : 0.0;
        if (onUpdate == null || (inputTokens == 0 && outputTokens == 0 && costUsd == 0.0 && context == null)) return;
        onUpdate.accept(new SessionUpdate.TurnUsage(inputTokens, outputTokens, costUsd,
            context != null ? context.used() : null, context != null ? context.size() : null));
    }

    private static int inputTokens(@NotNull JsonObject usage) {
        return INPUT_TOKEN_FIELDS.stream().mapToInt(field -> safeGetInt(usage, field)).sum();
    }

    private double turnCostUsd(double sessionTotal, @Nullable String cliSessionId, @Nullable String resumedFrom) {
        if (cliSessionId == null) {
            LOG.warn("Claude CLI result without a session id: its total_cost_usd counts as this turn's cost");
            return sessionTotal;
        }
        double turnCost = sessionCost.turnCost(cliSessionId, resumedFrom, sessionTotal);
        if (project != null) {
            PropertiesComponent.getInstance(project).setValue(PROP_CLI_SESSION_COST, sessionCost.save(cliSessionId));
        }
        return turnCost;
    }

    static int safeGetInt(@NotNull JsonObject obj, @NotNull String field) {
        if (!obj.has(field)) return 0;
        JsonElement el = obj.get(field);
        return el.isJsonNull() ? 0 : el.getAsInt();
    }

    static double safeGetDouble(@NotNull JsonObject obj, @NotNull String field) {
        if (!obj.has(field)) return 0.0;
        JsonElement el = obj.get(field);
        return el.isJsonNull() ? 0.0 : el.getAsDouble();
    }

    /**
     * Extracts tool result content as a plain string.
     * The CLI may emit {@code content} as either a plain string or an array of content blocks
     * (e.g. {@code [{"type":"text","text":"..."}]}). Both forms are handled.
     */
    @NotNull
    static String extractToolResultContent(@NotNull JsonObject event) {
        if (!event.has(FIELD_CONTENT)) return "";
        JsonElement el = event.get(FIELD_CONTENT);
        if (el.isJsonPrimitive()) return el.getAsString();
        if (el.isJsonArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonElement item : el.getAsJsonArray()) {
                if (item.isJsonObject()) {
                    JsonObject obj = item.getAsJsonObject();
                    if (obj.has(BLOCK_TYPE_TEXT)) sb.append(obj.get(BLOCK_TYPE_TEXT).getAsString());
                } else if (item.isJsonPrimitive()) {
                    sb.append(item.getAsString());
                }
            }
            return sb.toString();
        }
        return el.toString();
    }

    // ── Bidirectional control protocol ───────────────────────────────────────

    /**
     * Responds to a {@code control_request} from the CLI by writing a {@code control_response}
     * JSON message to stdin. All {@code can_use_tool} requests are auto-approved; only trusted
     * MCP tools are exposed when {@code excludeAgentBuiltInTools} is enabled.
     */
    static void respondToControlRequest(@NotNull JsonObject event, @NotNull OutputStream stdin) {
        // A bare stream has no other writer to coordinate with, so it gets a lock of its own.
        respondToControlRequest(event, new CliStdin(stdin));
    }

    static void respondToControlRequest(@NotNull JsonObject event, @NotNull CliStdin stdin) {
        String subtype = event.has(FIELD_SUBTYPE) ? event.get(FIELD_SUBTYPE).getAsString() : "";
        String requestId = event.has(FIELD_REQUEST_ID) ? event.get(FIELD_REQUEST_ID).getAsString() : "";

        JsonObject response = new JsonObject();
        response.addProperty("type", "control_response");
        response.addProperty(FIELD_SUBTYPE, subtype);
        response.addProperty(FIELD_REQUEST_ID, requestId);

        if ("can_use_tool".equals(subtype)) {
            JsonObject decision = new JsonObject();
            decision.addProperty("decision", "allow");
            response.add("response", decision);
        }

        try {
            stdin.writeLine(response.toString());
        } catch (IOException e) {
            LOG.debug("Could not write control_response: " + e.getMessage());
        }
    }

    /**
     * Builds the JSON user-message envelope required by {@code --input-format stream-json}.
     * Format: {@code {"type":"user","message":{"role":"user","content":[{"type":"text","text":"..."},{"type":"image",...}]}}}
     *
     * <p>Images are added after the text block in Anthropic's native multimodal format:
     * {@code {"type":"image","source":{"type":"base64","media_type":"<mime>","data":"<base64>"}}}</p>
     */
    @NotNull
    static String buildJsonUserMessage(@NotNull String prompt, @NotNull List<ContentBlock.Image> images) {
        JsonObject textBlock = new JsonObject();
        textBlock.addProperty("type", "text");
        textBlock.addProperty("text", prompt);
        JsonArray content = new JsonArray();
        content.add(textBlock);
        for (ContentBlock.Image image : images) {
            JsonObject sourceBlock = new JsonObject();
            sourceBlock.addProperty("type", "base64");
            sourceBlock.addProperty("media_type", image.mimeType());
            sourceBlock.addProperty("data", image.data());
            JsonObject imageBlock = new JsonObject();
            imageBlock.addProperty("type", "image");
            imageBlock.add("source", sourceBlock);
            content.add(imageBlock);
        }
        JsonObject message = new JsonObject();
        message.addProperty("role", "user");
        message.add("content", content);
        JsonObject userEvent = new JsonObject();
        userEvent.addProperty("type", "user");
        userEvent.add(FIELD_MESSAGE, message);
        return userEvent.toString();
    }

    private static void closeQuietly(@NotNull OutputStream stream) {
        try {
            stream.close();
        } catch (IOException e) {
            LOG.debug("Could not close stdin stream: " + e.getMessage());
        }
    }

    /**
     * Starts the CLI in the project directory with the user's shell environment, inside the agent's launch environment.
     */
    @NotNull
    private Process launch(@NotNull List<String> cmd) throws IOException {
        Map<String, String> env = ShellEnvironment.getEnvironment();
        File workDir = (project != null && project.getBasePath() != null)
            ? new File(project.getBasePath()) : null;
        List<String> effectiveCmd = launchEnvironment.wrap(new LaunchRequest(
            cmd, PROFILE_ID, workDir != null ? workDir.getPath() : null,
            config.getSandboxConfigBinds(), Map.of(), mcpPort));
        return processFactory.start(effectiveCmd, env, workDir);
    }

    @NotNull
    static Thread startStderrDrainer(@NotNull Process proc, @NotNull StringBuilder stderrBuf) {
        Thread stderrThread = new Thread(() -> {
            try (BufferedReader err = new BufferedReader(
                new InputStreamReader(proc.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                int lineCount = 0;
                while ((line = err.readLine()) != null) {
                    if (lineCount < STDERR_BUFFER_MAX_LINES) {
                        stderrBuf.append(line).append('\n');
                    } else if (lineCount == STDERR_BUFFER_MAX_LINES) {
                        stderrBuf.append("... [stderr truncated after ")
                            .append(STDERR_BUFFER_MAX_LINES).append(" lines]\n");
                    }
                    lineCount++;
                }
            } catch (IOException ignored) {
                // Process may have exited; stderr is no longer readable
            }
        }, "claude-stderr-reader");
        stderrThread.setDaemon(true);
        stderrThread.start();
        return stderrThread;
    }

    /**
     * Writes the prompt to the CLI's stdin on a daemon thread, so a full pipe cannot stop the caller
     * from reading stdout (see {@link #runSubprocess}).
     */
    private static final class PromptWriter {
        private static final long JOIN_MS = 2_000L;

        private final Thread thread;
        private final AtomicReference<ClientException> failure = new AtomicReference<>();

        PromptWriter(@NotNull Process proc, @NotNull CliStdin stdin, @NotNull String prompt,
                     @NotNull List<ContentBlock.Image> images) {
            thread = new Thread(() -> {
                try {
                    writeJsonPromptToStdin(stdin, prompt, images);
                } catch (ClientException e) {
                    fail(proc, e);
                } catch (RuntimeException e) {
                    fail(proc, new ClientException("Failed to write prompt to claude process: " + e, e, false));
                }
            }, "claude-stdin-writer");
            thread.setDaemon(true);
            thread.start();
        }

        private void fail(@NotNull Process proc, @NotNull ClientException e) {
            failure.set(e);
            // The CLI will never get its prompt. End it, or the stdout reader waits for it forever.
            // destroy() alone only asks politely; a CLI that ignores the request would keep stdout open,
            // so this uses the bounded destroy / wait / destroyForcibly cleanup.
            cleanupSubprocess(proc, null);
        }

        /**
         * Waits briefly for the writer after the process has ended; it finishes at once because the
         * pipe is closed by then. Bounded so a stuck write can never hang the turn.
         */
        void awaitFinished() throws InterruptedException {
            thread.join(JOIN_MS);
        }

        /**
         * Fails the turn when the prompt never reached the CLI. After Stop that is expected: killing the
         * process is what broke the pipe.
         */
        void throwIfFailed(@NotNull AtomicBoolean cancelled) throws ClientException {
            ClientException e = failure.get();
            if (e != null && !cancelled.get()) {
                throw e;
            }
        }
    }

    /**
     * The CLI's stdin. Whole lines are written under one lock owned by this object, so the prompt (written on
     * its own thread) and a {@code control_response} (written from the stdout reader) can never interleave.
     */
    static final class CliStdin {
        private final OutputStream out;
        private final Object lock = new Object();

        CliStdin(@NotNull OutputStream out) {
            this.out = out;
        }

        void writeLine(@NotNull String line) throws IOException {
            byte[] bytes = line.getBytes(StandardCharsets.UTF_8);
            synchronized (lock) {
                out.write(bytes);
                out.write('\n');
                out.flush();
            }
        }

        void closeQuietly() {
            ClaudeClient.closeQuietly(out);
        }
    }

    static void writeJsonPromptToStdin(@NotNull CliStdin stdin, @NotNull String prompt,
                                       @NotNull List<ContentBlock.Image> images)
        throws ClientException {
        try {
            stdin.writeLine(buildJsonUserMessage(prompt, images));
        } catch (IOException e) {
            stdin.closeQuietly();
            throw new ClientException("Failed to write prompt to claude process: " + e.getMessage(), e, true);
        }
    }

    // ── MCP injection ────────────────────────────────────────────────────────

    @Nullable
    private Path writeMcpConfigIfNeeded() throws ClientException {
        if (mcpPort <= 0) return null;
        // Connect via the bundled stdio proxy rather than a direct HTTP URL. The Claude CLI's
        // undici client keeps a persistent keep-alive socket between calls; that idle socket is
        // closed by the in-IDE JDK HttpServer after ~30s, and the CLI reports the closure as an
        // "MCP disconnected" error. The stdio proxy opens a fresh short-lived HTTP connection per
        // message, so there is no idle socket to close — the same robust path the ACP agents use.
        List<String> command = McpStdioLaunch.buildCommand(mcpPort);
        if (command == null) {
            throw new ClientException("Cannot configure agentbridge MCP server — "
                + McpStdioLaunch.describeUnavailable(), null, true);
        }
        try {
            String json = buildStdioMcpConfigJson(command);
            Path tmp = createPrivateMcpConfigFile();
            Files.writeString(tmp, json, StandardCharsets.UTF_8);
            return tmp;
        } catch (IOException e) {
            throw new ClientException("Could not write MCP config: " + e.getMessage(), e, true);
        }
    }

    /**
     * Builds the Claude CLI {@code --mcp-config} JSON for the agentbridge stdio MCP server. The
     * {@code command} list is {@code [executable, arg0, arg1, ...]} as produced by
     * {@code McpStdioLaunch.buildCommand}. Built with Gson so filesystem paths (which may
     * contain spaces or backslashes on Windows) are correctly JSON-escaped.
     */
    @NotNull
    static String buildStdioMcpConfigJson(@NotNull List<String> command) {
        JsonObject server = new JsonObject();
        server.addProperty("type", "stdio");
        server.addProperty("command", command.getFirst());
        JsonArray args = new JsonArray();
        for (int i = 1; i < command.size(); i++) {
            args.add(command.get(i));
        }
        server.add("args", args);

        JsonObject servers = new JsonObject();
        servers.add("agentbridge", server);
        JsonObject root = new JsonObject();
        root.add("mcpServers", servers);
        return root.toString();
    }

    /** The Claude CLI {@code --mcp-config} JSON for the agentbridge HTTP MCP server at {@code url}. */
    @NotNull
    static String buildHttpMcpConfigJson(@NotNull String url) {
        JsonObject server = new JsonObject();
        server.addProperty("type", "http");
        server.addProperty("url", url);

        JsonObject servers = new JsonObject();
        servers.add("agentbridge", server);
        JsonObject root = new JsonObject();
        root.add("mcpServers", servers);
        return root.toString();
    }

    private Path createPrivateMcpConfigFile() throws IOException {
        Path configDir = resolvePrivateMcpConfigDir();
        Files.createDirectories(configDir);
        return Files.createTempFile(configDir, "agentbridge-mcp-", ".json");
    }

    private Path resolvePrivateMcpConfigDir() {
        if (project != null) {
            String basePath = project.getBasePath();
            if (basePath != null && !basePath.isBlank()) {
                return Path.of(basePath, ".agent-work", "mcp-configs");
            }
        }
        return Path.of(SystemProperties.getUserHome(), ".agentbridge", "mcp-configs");
    }

    // ── Prompt building ──────────────────────────────────────────────────────

    @NotNull
    private String buildFullPrompt(@NotNull String prompt, boolean isNewSession) {
        // Slash commands must reach the CLI with '/' as the very first character.
        // Prepending a <system-reminder> block would hide the '/' and prevent the
        // CLI from recognising the command; skip instruction injection entirely.
        if (prompt.trim().startsWith("/")) {
            return prompt;
        }

        StringBuilder sb = new StringBuilder();

        if (isNewSession) {
            String instructions = config.getSessionInstructions();
            if (instructions != null && !instructions.isEmpty()) {
                sb.append("<system-reminder>\n");
                sb.append(instructions);
                sb.append("\n</system-reminder>\n\n");
                LOG.info("Injected startup instructions into first message (" + instructions.length() + " chars)");
            }
        }

        sb.append(prompt);
        return sb.toString();
    }

    // ── Binary resolution ────────────────────────────────────────────────────

    private String resolveBinary() throws ClientException {
        String custom = profile.getCustomBinaryPath();
        if (!launchEnvironment.runsAgentOnHost()) {
            // Resolved inside the launch environment, where host paths mean nothing.
            return custom.isEmpty() ? profile.getBinaryName() : custom;
        }
        if (!custom.isEmpty()) {
            if (Files.isExecutable(Path.of(custom))) return custom;
            throw new ClientException("Claude binary not found at: " + custom, null, false);
        }
        // Auto-detect using the unified detector (shell environment + known paths)
        ProfileBinaryDetector detector =
            new ProfileBinaryDetector(profile);
        String found = detector.resolve("claude");
        if (found != null) return found;
        throw new ClientException(
            "Claude CLI not found. Install it from code.claude.com and run 'claude /login'.",
            null, false);
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

}
