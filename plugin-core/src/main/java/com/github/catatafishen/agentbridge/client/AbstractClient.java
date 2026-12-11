package com.github.catatafishen.agentbridge.client;

import com.github.catatafishen.agentbridge.acp.protocol.PromptRequest;
import com.github.catatafishen.agentbridge.bridge.EntryData;
import com.github.catatafishen.agentbridge.bridge.SessionOption;
import com.github.catatafishen.agentbridge.model.Model;
import com.github.catatafishen.agentbridge.model.PromptResponse;
import com.github.catatafishen.agentbridge.model.SessionUpdate;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Unified abstract base class for all agent types: ACP-based (Copilot, Junie, Kiro, OpenCode, Hermes Agent)
 * and non-ACP (Claude CLI, Anthropic Direct).
 * <p>
 * Replaces the {@link ClientConnector} interface and {@code bridge.AgentClient} interface.
 * Extended by {@code AcpClient} and {@code AbstractClaudeAgentClient}.
 */
public abstract class AbstractClient {

    // ─── Identity ────────────────────────────────────

    /**
     * Unique agent ID. e.g. "copilot", "junie", "claude-cli"
     */
    public abstract String agentId();

    /**
     * Display name for UI. e.g. "GitHub Copilot", "Claude (CLI)"
     */
    public abstract String displayName();

    // ─── Lifecycle ───────────────────────────────────

    /**
     * Start the agent process and perform handshake.
     */
    // S112: throws Exception is intentional — subclasses (AcpClient, ClaudeClient, etc.) throw
    // different checked exceptions during process startup. Narrowing would be a breaking API change.
    public abstract void start() throws Exception; // NOSONAR java:S112

    /**
     * Gracefully stop the agent process.
     */
    public abstract void stop();

    /**
     * Clear any persisted session/thread ID so the next session starts fresh.
     * Called when the user explicitly starts a new conversation. Default: no-op.
     */
    public void clearPersistedSession() {
    }

    private volatile boolean ephemeral;

    /**
     * Marks this client as ephemeral: a short-lived client for a nested session that runs next to the
     * chat's own client. An ephemeral client must leave everything that belongs to the chat's session
     * alone: it neither resumes nor persists a resume session ID, does not branch or title the stored
     * conversation, does not restore the stored history, and on {@link #stop()} does not cancel the
     * project's in-flight tool calls (those belong to the main session). Must be called before
     * {@link #start()}.
     */
    public void setEphemeral(boolean ephemeral) {
        this.ephemeral = ephemeral;
    }

    /**
     * Whether this client runs a nested session beside the chat's own; see {@link #setEphemeral}.
     */
    public boolean isEphemeral() {
        return ephemeral;
    }

    private volatile String nestedSessionKey;

    /**
     * Gives this client the key of the nested session it runs. The MCP endpoint it is wired to carries the key, so
     * the server can tell its tool calls from the chat's own: it refuses the tools nobody can answer, and a tool
     * that would need the user's approval is denied. Implies nothing else; set {@link #setEphemeral} as well.
     * Must be called before {@link #start()}.
     *
     * @param key a key from {@code NestedSessionPolicy.newSessionKey()}, or {@code null} for the chat's own client
     */
    public void setNestedSessionKey(@Nullable String key) {
        this.nestedSessionKey = key;
    }

    /**
     * The key of the nested session this client runs, or {@code null} for the chat's own client.
     */
    public @Nullable String getNestedSessionKey() {
        return nestedSessionKey;
    }

    /**
     * Whether the agent process is alive and initialized.
     */
    public abstract boolean isConnected();

    /**
     * Whether this client is alive and usable. Defaults to {@link #isConnected()}.
     */
    public boolean isHealthy() {
        return isConnected();
    }

    /**
     * Returns the filesystem path to the current session's working directory,
     * or {@code null} if no session is active or the client doesn't expose one.
     * <p>
     * Used by the Files tab in the side panel to list session artifacts
     * (plans, events, checkpoints, research files, etc.).
     */
    public @Nullable java.nio.file.Path getSessionDirectory() {
        return null;
    }

    /**
     * Close/stop the agent. Alias for {@link #stop()}.
     */
    public void close() {
        stop();
    }

    // ─── Sessions ────────────────────────────────────

    /**
     * Create a new conversation session.
     *
     * @param cwd working directory for the session
     * @return session ID
     */
    public abstract String createSession(String cwd) throws Exception; // NOSONAR java:S112 — see start()

    /**
     * Returns conversation history replayed by the agent during the most recent
     * {@code session/load} call, or {@code null} if no history was replayed (or
     * the session was created fresh via {@code session/new}).
     * <p>
     * When non-null and non-empty, the agent has conversation context from the
     * loaded session and the UI layer does NOT need to inject a compressed summary.
     * When null, injection should be used as a fallback.
     */
    public @Nullable List<SessionUpdate> getLoadedSessionHistory() {
        return null;
    }

    /**
     * Cancel an in-progress prompt turn.
     */
    public abstract void cancelSession(String sessionId);

    /**
     * Drops the cached current session ID without sending any cancellation request.
     * <p>
     * Used after detecting a corrupted session (e.g. an agent that returns
     * {@code end_turn} with no content). Clearing the cached ID forces the next
     * {@link #createSession} call to open a fresh session via the full load/new
     * flow instead of hitting the early-return "reuse" path.
     * </p>
     * <p>
     * The default implementation clears {@link #currentSessionId}. Subclasses that need to drop
     * additional persisted state (e.g. a stored resume/thread ID) should override this and call
     * {@code super.dropCurrentSession()}.
     * </p>
     */
    public void dropCurrentSession() {
        currentSessionId = null;
    }

    // ─── Prompts ─────────────────────────────────────

    /**
     * Send a prompt and receive streaming updates.
     *
     * @param request  the prompt content and metadata
     * @param onUpdate callback for each streamed session update
     * @return the final prompt response when the turn completes
     */
    public abstract PromptResponse sendPrompt(PromptRequest request,
                                              Consumer<SessionUpdate> onUpdate) throws Exception; // NOSONAR java:S112 — see start()

    // ─── Modes (built-in interaction modes, e.g. default/agent/plan/autopilot) ──

    /**
     * Built-in mode slug to activate by default, or null for the agent's own default.
     */
    public @Nullable String defaultModeSlug() {
        return null;
    }

    /**
     * Available built-in modes (populated from session/new after connection).
     */
    public List<AgentMode> getAvailableModes() {
        return List.of();
    }

    /**
     * Returns the currently selected mode slug (user override or default).
     */
    public @Nullable String getCurrentModeSlug() {
        return defaultModeSlug();
    }

    /**
     * Sets the current mode slug. No-op for agents that don't support mode selection.
     */
    public void setCurrentModeSlug(@Nullable String slug) {
        // no-op
    }

    // ─── Commands (slash commands from ACP agents) ──────────────────────────────

    /**
     * Available slash commands (populated from session/new and available_commands_update).
     * Returns command names (without the leading '/').
     */
    public List<String> getAvailableCommands() {
        return List.of();
    }

    /**
     * Available slash commands with descriptions (populated from session/new and available_commands_update).
     * Returns command info objects with name and optional description for display in the autocomplete popup.
     * Override in subclasses that preserve descriptions from the wire protocol.
     */
    public List<SlashCommandInfo> getAvailableCommandDetails() {
        return List.of();
    }

    // ─── Agents (custom agent definitions, e.g. intellij-default/intellij-explore) ──

    /**
     * Custom agent slug to activate by default, or null to skip custom agent selection.
     */
    public @Nullable String defaultAgentSlug() {
        return null;
    }

    /**
     * Available custom agents for this connector. Override to expose agent selection.
     */
    public List<AgentMode> getAvailableAgents() {
        return List.of();
    }

    /**
     * Returns the currently selected custom agent slug (user override or default).
     */
    public @Nullable String getCurrentAgentSlug() {
        return defaultAgentSlug();
    }

    /**
     * Sets the current custom agent slug. No-op for agents that don't support agent selection.
     */
    public void setCurrentAgentSlug(@Nullable String slug) {
        // no-op
    }

    /**
     * Returns the effective slug to send as {@code modeSlug} in session/prompt.
     * Custom agent slug takes priority over built-in mode slug.
     */
    public @Nullable String getEffectiveModeSlug() {
        String agent = getCurrentAgentSlug();
        if (agent != null && !agent.isEmpty()) return agent;
        return getCurrentModeSlug();
    }

    // ─── Config options (e.g. effort/thinking level, returned by session/new) ───

    /**
     * Available config options for the current session (populated after session creation).
     */
    public List<AgentConfigOption> getAvailableConfigOptions() {
        return List.of();
    }

    /**
     * Sets a config option value for the session.
     */
    public void setConfigOption(@NotNull String sessionId, @NotNull String configId, @NotNull String valueId) {
        // no-op
    }

    // ─── Models ──────────────────────────────────────

    /**
     * Available models for this agent. Empty list if not supported.
     */
    public abstract List<Model> getAvailableModels();

    /**
     * The agent-reported currently selected model ID from session/new, or {@code null} if not provided.
     */
    public @Nullable String getCurrentModelId() {
        return null;
    }

    /**
     * Told when the agent changes the session's config options on its own; see {@link #setConfigOptionsListener}.
     */
    private final AtomicReference<Runnable> configOptionsListener = new AtomicReference<>();

    /**
     * Sets the listener told after the agent changed the session's config options (models, modes, effort) by
     * itself, outside a request of ours: OpenCode, for one, lists only its built-in models until it has loaded
     * the user's providers, and then sends the full list. {@link #getAvailableModels()} and
     * {@link #getCurrentModelId()} already hold the new values when it runs. It runs on the thread that read the
     * change, which must not block, so hand any work off. Null removes it.
     */
    public final void setConfigOptionsListener(@Nullable Runnable listener) {
        configOptionsListener.set(listener);
    }

    /** Tells the {@link #setConfigOptionsListener listener}, if any, that the config options changed. */
    protected final void notifyConfigOptionsChanged() {
        Runnable listener = configOptionsListener.get();
        if (listener != null) listener.run();
    }

    /**
     * The ID of the currently active session/conversation, or {@code null} when none is active.
     * <p>
     * Tracked centrally here — rather than re-declared in every subclass — so that {@link
     * #getActiveSessionId()} works for all clients uniformly. This closes a recurring trap: when
     * the lookup defaulted to {@code null} and each subclass had to remember to override it, any
     * client that forgot (e.g. ClaudeClient, CodexClient) made {@code PromptOrchestrator.stop()}
     * read {@code null} and skip {@link #cancelSession(String)} — so the Stop button silently did
     * nothing and the turn ran to completion. Subclasses record their session via {@link
     * #setCurrentSession(String)} when they create or adopt one.
     */
    protected volatile String currentSessionId;

    /**
     * Records the active session/conversation ID. Subclasses call this from {@code createSession}
     * (or when adopting a loaded/eager session) so {@link #getActiveSessionId()} can return it and
     * Stop can locate the running turn.
     */
    protected void setCurrentSession(@Nullable String sessionId) {
        this.currentSessionId = sessionId;
    }

    /**
     * Returns the ID of the currently active session if one exists (e.g. from eager creation at
     * startup), without creating a new one. Returns {@code null} if no session has been created yet.
     * <p>
     * Use this to apply changes (e.g. model selection) to an already-created session before the
     * first prompt is sent.
     */
    public @Nullable String getActiveSessionId() {
        return currentSessionId;
    }

    /**
     * Set the model for a session. No-op if agent doesn't support model selection.
     */
    public abstract void setModel(String sessionId, String modelId);

    /**
     * How models are displayed in the UI.
     */
    public ModelDisplayMode modelDisplayMode() {
        return ModelDisplayMode.NONE;
    }

    /**
     * Whether this agent's model data can be grouped by provider in the model picker.
     * When {@code true}, the UI renders models in collapsible provider sections
     * with a favorites feature.
     */
    public boolean supportsModelGrouping() {
        return false;
    }

    /**
     * Whether switching the primary agent to {@code slug} can be applied to the live session
     * without restarting the agent process. When {@code true}, the UI applies the selection
     * immediately via {@link #setCurrentAgentSlug(String)} (whose change hook pushes it to the
     * agent); when {@code false}, the UI falls back to the process-restart flow. Slug-aware so
     * clients that can live-switch only a subset of their advertised agents (e.g. OpenCode v2,
     * where only the {@code build}/{@code plan} session modes are switchable) can answer per
     * selection.
     */
    public boolean canSwitchAgentLive(@Nullable String slug) {
        return false;
    }

    // ─── Session Options ─────────────────────────────

    /**
     * Returns session option descriptors that this client supports beyond model selection.
     * Default: empty.
     */
    @NotNull
    public List<SessionOption> listSessionOptions() {
        return List.of();
    }

    /**
     * Apply a session option value for the given session.
     * Default: no-op.
     */
    public void setSessionOption(@NotNull String sessionId, @NotNull String key, @NotNull String value) {
        // no-op
    }

    // ─── Permission Handling ─────────────────────────

    /**
     * Register a listener for tool permission prompts.
     * Default: no-op for clients that handle permissions internally.
     */
    public void setPermissionRequestListener(Consumer<PermissionPrompt> listener) {
        // no-op by default
    }

    /**
     * Notify that a sub-agent task is now active or has completed. No-op by default.
     */
    public void setSubAgentActive(boolean active) {
        // no-op by default
    }

    /**
     * Loads the conversation a finished sub-agent had (its text, reasoning and tool calls), for
     * clients whose protocol does not stream it. Called from a background thread after the
     * sub-agent's result has arrived.
     *
     * @param subAgentEntryId the id of the sub-agent entry; used to derive stable ids for the children
     * @param subAgentResult  the raw result text of the sub-agent's tool call
     * @return the sub-agent's entries in order, or {@code null} when this client cannot supply them
     * (the default) or the result does not refer to a loadable sub-agent session
     * @throws IOException if the conversation should be available but could not be loaded
     */
    public @Nullable List<EntryData> loadSubAgentTranscript(
        @NotNull String subAgentEntryId, @Nullable String subAgentResult) throws IOException {
        return null;
    }

    /**
     * The session id of a sub-agent that a tool call completing with {@code subAgentResult} only started in
     * the background, or null when the result is not such a launch. That sub-agent is still working; the
     * client reports it as a {@link com.github.catatafishen.agentbridge.model.SessionUpdate.ChildSessionStatus}
     * when it finishes.
     * Default: null, for clients whose sub-agents always finish before their tool call completes.
     */
    public @Nullable String backgroundSubAgentSessionId(@Nullable String subAgentResult) {
        return null;
    }

    /**
     * Registers a one-shot callback that fires the first time an ACP message arrives
     * after the parent turn has ended (post-turn background mode).
     * Default: no-op for non-ACP clients.
     */
    public void setFirstPostTurnCallback(@Nullable Runnable callback) {
        // no-op by default
    }

    /**
     * Registers a callback that fires each time the window after a turn, in which the agent's late
     * messages are still shown, closes because the agent went quiet. It does not fire when the window
     * is cleared by a new turn or by Stop. Default: no-op for non-ACP clients.
     */
    public void setPostTurnQuietCallback(@Nullable Runnable callback) {
        // no-op by default
    }

    /**
     * Clears post-turn state immediately: stops routing post-turn messages, cancels the
     * auto-clear timer, and nulls the update consumer.
     * Called when the user stops a background agent, or at the start of the next turn.
     * Default: no-op for non-ACP clients.
     */
    public void clearPostTurnState() {
        // no-op by default
    }

    // ─── Project files configuration ─────────────────

    /**
     * Returns the default project file shortcuts for this agent.
     * Default: empty.
     */
    @NotNull
    public List<com.github.catatafishen.agentbridge.settings.ProjectFilesSettings.FileEntry>
    getDefaultProjectFiles() {
        return List.of();
    }

    /**
     * Checks whether this agent is authenticated and ready to accept prompts.
     *
     * <p>This is a liveness check only — the plugin never inspects local credential
     * stores (files, OS keychain, etc.). Authentication state is observed at runtime
     * from the agent's own error responses; see {@code docs/AUTH-HANDLING.md}.</p>
     *
     * @return {@code null} if the agent is started, or a human-readable error message otherwise
     */
    @Nullable
    public String checkAuthentication() {
        return isHealthy() ? null : "Agent not started";
    }

    // ─── Auth ────────────────────────────────────────

    /**
     * Authentication method info for sign-in commands, or null if not applicable.
     */
    @Nullable
    public com.github.catatafishen.agentbridge.bridge.AuthMethod getAuthMethod() {
        return null;
    }

    // ─── Display ─────────────────────────────────────

    /**
     * A mode (agent persona) available for this connector.
     *
     * @param slug        the mode identifier used in protocol requests
     * @param name        human-readable display name
     * @param description optional description of what this mode does
     */
    public record AgentMode(@NotNull String slug, @NotNull String name, @Nullable String description) {
    }

    /**
     * A session config option the agent advertised.
     *
     * @param category the ACP category ({@code mode}, {@code model}, {@code thought_level}, ...), or null
     *                 when the agent sent none. A UX hint only: never required for correctness.
     */
    public record AgentConfigOption(
        @NotNull String id,
        @NotNull String label,
        @Nullable String description,
        @NotNull List<AgentConfigOptionValue> values,
        @Nullable String selectedValueId,
        @Nullable String category
    ) {
    }

    public record AgentConfigOptionValue(@NotNull String id, @NotNull String label) {
    }

    /**
     * How model information is shown in the UI.
     */
    public enum ModelDisplayMode {
        /**
         * Don't show model info.
         */
        NONE,
        /**
         * Show model name.
         */
        NAME,
        /**
         * Show token count per turn.
         */
        TOKEN_COUNT,
        /**
         * Show multiplier (1x, 2x, 10x).
         */
        MULTIPLIER
    }

    /**
     * Callback for permission prompts.
     */
    public interface PermissionPrompt {
        String toolCallId();

        String toolName();

        @Nullable String arguments();

        List<String> options();

        void allow(String optionId);

        void deny(String reason);
    }
}
