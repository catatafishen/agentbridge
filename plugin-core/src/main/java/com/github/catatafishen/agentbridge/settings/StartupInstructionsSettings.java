package com.github.catatafishen.agentbridge.settings;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Persists customizable startup instructions for all agents.
 * Allows users to modify the default template via Settings UI.
 */
@Service
@State(name = "StartupInstructionsSettings", storages = @Storage("agentbridge-instructions.xml"))
public final class StartupInstructionsSettings implements PersistentStateComponent<StartupInstructionsSettings.State> {

    @NotNull
    public static StartupInstructionsSettings getInstance() {
        return ApplicationManager.getApplication().getService(StartupInstructionsSettings.class);
    }

    private State state = new State();

    public static final class State {
        private String customInstructions = null; // null means use default template

        public String getCustomInstructions() {
            return customInstructions;
        }

        public void setCustomInstructions(String customInstructions) {
            this.customInstructions = customInstructions;
        }
    }

    @Override
    @Nullable
    public State getState() {
        return state;
    }

    @Override
    public void loadState(@NotNull State state) {
        this.state = state;
    }

    /**
     * Gets the effective startup instructions: the custom or default template, always followed by the
     * explanation of tool output annotations (see {@link StartupInstructions}).
     */
    @NotNull
    public String getInstructions() {
        return StartupInstructions.withAnnotations(
            isUsingCustomInstructions() ? state.getCustomInstructions() : getDefaultTemplate());
    }

    /**
     * Gets the custom instructions if set, or null if using default.
     */
    @Nullable
    public String getCustomInstructions() {
        return state.getCustomInstructions();
    }

    /**
     * Sets custom instructions. Use null or empty string to revert to default.
     */
    public void setCustomInstructions(@Nullable String customInstructions) {
        if (customInstructions != null && customInstructions.trim().isEmpty()) {
            customInstructions = null;
        }
        state.setCustomInstructions(customInstructions);
    }

    /**
     * Returns true if custom instructions are being used (not default template).
     */
    public boolean isUsingCustomInstructions() {
        return state.getCustomInstructions() != null && !state.getCustomInstructions().trim().isEmpty();
    }

    /**
     * Gets the bundled template, which is the part of the instructions the user can replace.
     */
    @NotNull
    public String getDefaultTemplate() {
        return StartupInstructions.defaultTemplate();
    }
}
