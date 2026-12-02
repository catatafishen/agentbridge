package com.github.catatafishen.agentbridge.services;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Factory that creates an {@link AgentUiSettings} facade backed by a {@link GenericSettings} instance.
 * Used by generic agent services (Kiro, Gemini, OpenCode, Cline) to avoid duplicating the
 * verbose delegation boilerplate that Copilot and Claude services have.
 */
final class GenericAgentUiSettings implements AgentUiSettings {

    private final GenericSettings settings;

    GenericAgentUiSettings(@NotNull GenericSettings settings) {
        this.settings = settings;
    }

    @Override
    public @Nullable String getSelectedModel() {
        return settings.getSelectedModel();
    }

    @Override
    public void setSelectedModel(@NotNull String modelId) {
        settings.setSelectedModel(modelId);
    }

    @Override
    public @NotNull String getSelectedAgent() {
        return settings.getSelectedAgent();
    }

    @Override
    public void setSelectedAgent(@NotNull String agentName) {
        settings.setSelectedAgent(agentName);
    }

    @Override
    public @NotNull String getSelectedMode() {
        return settings.getSelectedMode();
    }

    @Override
    public void setSelectedMode(@NotNull String modeSlug) {
        settings.setSelectedMode(modeSlug);
    }

    @Override
    public @NotNull String getSessionOptionValue(@NotNull String optionKey) {
        return settings.getSessionOptionValue(optionKey);
    }

    @Override
    public void setSessionOptionValue(@NotNull String optionKey, @NotNull String value) {
        settings.setSessionOptionValue(optionKey, value);
    }

    @Override
    public @Nullable String getModelSessionOptionValue(@NotNull String optionKey, @NotNull String modelId) {
        return settings.getModelSessionOptionValue(optionKey, modelId);
    }

    @Override
    public void setModelSessionOptionValue(@NotNull String optionKey, @NotNull String modelId, @NotNull String value) {
        settings.setModelSessionOptionValue(optionKey, modelId, value);
    }

    @Override
    public @Nullable String getResumeSessionId() {
        return settings.getResumeSessionId();
    }

    @Override
    public void setResumeSessionId(@Nullable String sessionId) {
        settings.setResumeSessionId(sessionId);
    }

    @Override
    public @Nullable String getActiveAgentLabel() {
        return settings.getActiveAgentLabel();
    }

    @Override
    public void setActiveAgentLabel(@Nullable String label) {
        settings.setActiveAgentLabel(label);
    }

    @Override
    public int getMaxToolCallsPerTurn() {
        return settings.getMaxToolCallsPerTurn();
    }

    @Override
    public void setMaxToolCallsPerTurn(int count) {
        settings.setMaxToolCallsPerTurn(count);
    }

    @Override
    public @NotNull ToolPermission getToolPermission(@NotNull String toolId) {
        return settings.getToolPermission(toolId);
    }

    @Override
    public void setToolPermission(@NotNull String toolId, @NotNull ToolPermission perm) {
        settings.setToolPermission(toolId, perm);
    }

    @Override
    public @NotNull ToolPermission getOutsideProjectAccess() {
        return settings.getOutsideProjectAccess();
    }

    @Override
    public void setOutsideProjectAccess(@NotNull ToolPermission perm) {
        settings.setOutsideProjectAccess(perm);
    }
}
