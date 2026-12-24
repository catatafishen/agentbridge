package com.github.catatafishen.agentbridge.session;

import com.github.catatafishen.agentbridge.bridge.SessionOption;
import com.github.catatafishen.agentbridge.services.AgentUiSettings;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * The agent's session options (reasoning effort, mode, autopilot) as a settings screen shows them:
 * each option with the value in effect, and saving a pick. The chat toolbar's options menu and the
 * web UI's Settings view both use it, so they show and save the same value.
 */
public final class SessionOptionChoices {

    /**
     * The option whose value names the sub-agent a session runs, which is also the agent's selected
     * sub-agent.
     */
    static final String AGENT_KEY = "agent";

    private SessionOptionChoices() {
    }

    /**
     * One option and the value in effect for it.
     */
    public record Choice(@NotNull SessionOption option, @NotNull String current) {
    }

    /**
     * Each option with the value in effect on {@code modelId}: the value the agent reports when it
     * reports one, else the saved pick (see {@link SessionOption#effectiveValue}).
     */
    public static @NotNull List<Choice> choices(@NotNull List<SessionOption> options, @Nullable String modelId,
                                                @NotNull AgentUiSettings settings) {
        return options.stream()
            .map(option -> new Choice(option,
                option.effectiveValue(ModelSessionOptions.valueFor(option, modelId, settings))))
            .toList();
    }

    /**
     * Saves {@code value} as the user's pick for {@code option} on {@code modelId}. The caller applies
     * it to the running session.
     */
    public static void remember(@NotNull SessionOption option, @Nullable String modelId, @NotNull String value,
                                @NotNull AgentUiSettings settings) {
        ModelSessionOptions.remember(option, modelId, value, settings);
        if (AGENT_KEY.equals(option.key())) settings.setSelectedAgent(value);
    }
}
