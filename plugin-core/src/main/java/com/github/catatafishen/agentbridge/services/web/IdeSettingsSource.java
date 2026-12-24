package com.github.catatafishen.agentbridge.services.web;

import com.github.catatafishen.agentbridge.bridge.SessionOption;
import com.github.catatafishen.agentbridge.client.AbstractClient;
import com.github.catatafishen.agentbridge.services.ActiveAgentManager;
import com.github.catatafishen.agentbridge.services.AgentUiSettings;
import com.github.catatafishen.agentbridge.session.SessionOptionChoices;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;

import java.util.List;

/**
 * {@link WebSettingsRoutes.Source} over the project's active agent.
 */
public record IdeSettingsSource(@NotNull Project project) implements WebSettingsRoutes.Source {

    private static final Logger LOG = Logger.getInstance(IdeSettingsSource.class);

    private ActiveAgentManager agents() {
        return ActiveAgentManager.getInstance(project);
    }

    @Override
    public @NotNull List<SessionOptionChoices.Choice> sessionOptions() {
        ActiveAgentManager agents = agents();
        if (!agents.isConnected()) return List.of();
        AgentUiSettings settings = agents.getSettings();
        return SessionOptionChoices.choices(agents.getClient().listSessionOptions(), settings.getSelectedModel(),
            settings);
    }

    @Override
    public void selectSessionOption(@NotNull SessionOption option, @NotNull String value) {
        ActiveAgentManager agents = agents();
        AgentUiSettings settings = agents.getSettings();
        SessionOptionChoices.remember(option, settings.getSelectedModel(), value, settings);
        AbstractClient client = agents.getClient();
        String sessionId = client.getActiveSessionId();
        if (sessionId == null) {
            // Saved above; the session the agent starts next applies it (SessionSettingsRestorer).
            LOG.info("Saved session option " + option.key() + " for the next session: no session is running");
            return;
        }
        client.setSessionOption(sessionId, option.key(), value);
    }
}
