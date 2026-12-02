package com.github.catatafishen.agentbridge.services;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Per-agent UI settings interface.
 * Each agent (Copilot, Claude, etc.) provides its own implementation that delegates
 * to its concrete settings class. The UI layer reads and writes settings through this
 * interface instead of referencing a concrete settings class directly.
 *
 * <p>Shared UI preferences (attach trigger, follow-agent-files) live on
 * {@link ActiveAgentManager} because they are not agent-specific.</p>
 */
public interface AgentUiSettings {

    // ── Model selection ──────────────────────────────────────────────────────

    @Nullable
    String getSelectedModel();

    void setSelectedModel(@NotNull String modelId);

    // ── Agent selection ──────────────────────────────────────────────────────

    /**
     * Returns the selected agent name (e.g. "ide-explore"), or empty string for "Default".
     */
    @NotNull
    String getSelectedAgent();

    void setSelectedAgent(@NotNull String agentName);

    // ── Mode selection ──────────────────────────────────────────────────────

    /**
     * Returns the selected mode slug (e.g. an ACP session mode), or empty string for the
     * agent's own default.
     */
    @NotNull
    String getSelectedMode();

    void setSelectedMode(@NotNull String modeSlug);

    // ── Session options ──────────────────────────────────────────────────────

    /**
     * Returns the persisted value for a named session option (e.g. "effort"), or empty string.
     */
    @NotNull
    String getSessionOptionValue(@NotNull String optionKey);

    void setSessionOptionValue(@NotNull String optionKey, @NotNull String value);

    /**
     * Returns the value saved for a session option that depends on the model (e.g. effort) on {@code modelId}, or
     * {@code null} when the user never picked one there. An empty value is the agent's default, picked on purpose.
     */
    @Nullable
    String getModelSessionOptionValue(@NotNull String optionKey, @NotNull String modelId);

    void setModelSessionOptionValue(@NotNull String optionKey, @NotNull String modelId, @NotNull String value);

    // ── Session resumption ───────────────────────────────────────────────────

    /**
     * Returns the saved ACP session ID to be passed as {@code resumeSessionId} in the next
     * {@code session/new} request, or {@code null} if none was saved.
     */
    @Nullable
    String getResumeSessionId();

    /**
     * Persists an ACP session ID for future resumption. Pass {@code null} to clear
     * (e.g. when the user explicitly requests a fresh conversation via "Clear and Restart").
     */
    void setResumeSessionId(@Nullable String sessionId);

    // ── Active sub-agent label (runtime-only) ────────────────────────────────

    @Nullable
    String getActiveAgentLabel();

    void setActiveAgentLabel(@Nullable String label);

    // ── Tool permissions ─────────────────────────────────────────────────────

    // ── Limits ───────────────────────────────────────────────────────────────

    int getMaxToolCallsPerTurn();

    void setMaxToolCallsPerTurn(int count);

    @NotNull
    ToolPermission getToolPermission(@NotNull String toolId);

    void setToolPermission(@NotNull String toolId, @NotNull ToolPermission perm);

    /**
     * The single project-wide "outside-project access" policy applied to path-aware tools whose
     * target path is outside the project root (the stricter of it and the tool's own permission wins).
     */
    @NotNull
    ToolPermission getOutsideProjectAccess();

    void setOutsideProjectAccess(@NotNull ToolPermission perm);
}
