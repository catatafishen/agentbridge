package com.github.catatafishen.agentbridge.services.web;

import com.github.catatafishen.agentbridge.client.AbstractClient;
import com.github.catatafishen.agentbridge.services.ActiveAgentManager;
import com.github.catatafishen.agentbridge.services.LiveToolCallEntry;
import com.github.catatafishen.agentbridge.services.LiveToolCallService;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.util.List;

/**
 * {@link WebActivityRoutes.Source} over the project's tool-call log and active agent.
 */
public record IdeActivitySource(@NotNull Project project) implements WebActivityRoutes.Source {

    @Override
    public @NotNull List<LiveToolCallEntry> toolCalls() {
        return LiveToolCallService.getInstance(project).getEntries();
    }

    @Override
    public @Nullable Path sessionDirectory() {
        AbstractClient client = ActiveAgentManager.getInstance(project).getClientIfRunning();
        return client != null ? client.getSessionDirectory() : null;
    }
}
