package com.github.catatafishen.agentbridge.session;

import com.github.catatafishen.agentbridge.bridge.SessionOption;
import com.github.catatafishen.agentbridge.client.AbstractClient;
import com.github.catatafishen.agentbridge.services.AgentUiSettings;
import com.intellij.openapi.diagnostic.Logger;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Which value a session option gets on a model, for options that depend on the model
 * ({@link SessionOption#dependsOnModel()}, such as reasoning effort).
 *
 * <p>Two values are kept for each such option. The value picked on each model, and the value in effect for the
 * agent: the per-agent value every option had before, which now follows each pick, model switch and restore. A
 * model gets its own pick if it still offers it, else the value in effect if it offers that, else nothing, which
 * leaves the agent's default. A model the user never set therefore starts from the effort in use, and after an
 * upgrade every model starts from the one value saved before. A model that offers neither leaves the value in
 * effect alone, so the next model that offers it gets it again.</p>
 *
 * <p>Options that do not depend on the model keep only the per-agent value, as before.</p>
 */
public final class ModelSessionOptions {

    private static final Logger LOG = Logger.getInstance(ModelSessionOptions.class);

    private ModelSessionOptions() {
    }

    /**
     * The value to apply for {@code option} on {@code modelId}, or {@code null} to send nothing and leave the
     * agent's default. For an option that does not depend on the model, or when no model is known, the saved
     * per-agent value, as before.
     */
    public static @Nullable String valueFor(@NotNull SessionOption option, @Nullable String modelId,
                                            @NotNull AgentUiSettings settings) {
        String inEffect = settings.getSessionOptionValue(option.key());
        if (!option.dependsOnModel() || modelId == null || modelId.isEmpty()) {
            return inEffect.isEmpty() ? null : inEffect;
        }
        return pick(option, settings.getModelSessionOptionValue(option.key(), modelId), inEffect);
    }

    /**
     * The model's own pick if the option offers it, else the value in effect if offered, else {@code null}.
     *
     * @param own      the value picked on this model, or {@code null} when none was
     * @param inEffect the value in effect for the agent, empty for none
     */
    static @Nullable String pick(@NotNull SessionOption option, @Nullable String own, @NotNull String inEffect) {
        if (option.offers(own)) return own;
        if (option.offers(inEffect)) return inEffect;
        return null;
    }

    /**
     * Saves the user's pick: as the value in effect and, for an option that depends on the model, as the pick on
     * {@code modelId}.
     */
    public static void remember(@NotNull SessionOption option, @Nullable String modelId, @NotNull String value,
                                @NotNull AgentUiSettings settings) {
        settings.setSessionOptionValue(option.key(), value);
        if (option.dependsOnModel() && modelId != null && !modelId.isEmpty()) {
            settings.setModelSessionOptionValue(option.key(), modelId, value);
        }
    }

    /**
     * Records {@code value} as the value in effect once it has been applied to a session, for an option that
     * depends on the model. Options that do not are saved only by {@link #remember}.
     */
    public static void markApplied(@NotNull SessionOption option, @NotNull String value,
                                   @NotNull AgentUiSettings settings) {
        if (option.dependsOnModel()) settings.setSessionOptionValue(option.key(), value);
    }

    /**
     * Applies to {@code sessionId} the value each model-dependent option has on {@code modelId}, after the client
     * switched to that model. Call it after {@link AbstractClient#setModel} has returned: an agent may reset such
     * an option on a model switch (OpenCode resets effort to the model's default), and the option list must
     * already show the new model's levels. Sends nothing for a value the agent already reports.
     */
    public static void applyAfterModelSwitch(@NotNull AbstractClient client, @NotNull String sessionId,
                                             @NotNull String modelId, @NotNull AgentUiSettings settings) {
        List<SessionOption> options;
        try {
            options = client.listSessionOptions();
        } catch (Exception e) {
            LOG.warn("Failed to list session options after switching to model " + modelId, e);
            return;
        }
        for (SessionOption option : options) {
            String value = option.dependsOnModel() ? valueFor(option, modelId, settings) : null;
            if (value != null) apply(client, sessionId, modelId, option, value, settings);
        }
    }

    private static void apply(@NotNull AbstractClient client, @NotNull String sessionId, @NotNull String modelId,
                              @NotNull SessionOption option, @NotNull String value, @NotNull AgentUiSettings settings) {
        try {
            if (!value.equals(option.initialValue())) client.setSessionOption(sessionId, option.key(), value);
            markApplied(option, value, settings);
        } catch (Exception e) {
            LOG.warn("Failed to set session option " + option.key() + "=" + value + " for model " + modelId, e);
        }
    }
}
