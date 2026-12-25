package com.github.catatafishen.agentbridge.services.web;

import com.github.catatafishen.agentbridge.bridge.EntryData;
import com.github.catatafishen.agentbridge.session.db.ConversationService;
import com.github.catatafishen.agentbridge.session.db.SessionSearch;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * {@link WebHistoryRoutes.Source} over the project's conversation database.
 */
public record IdeHistorySource(@NotNull Project project) implements WebHistoryRoutes.Source {

    private ConversationService conversations() {
        return ConversationService.getInstance(project);
    }

    @Override
    public @NotNull List<SessionSearch.SessionSummary> search(@NotNull SessionSearch.Params params) {
        return conversations().searchSessions(params);
    }

    @Override
    public @Nullable ConversationService.SessionRecord session(@NotNull String id) {
        return conversations().listSessions().stream().filter(session -> session.id().equals(id)).findFirst()
            .orElse(null);
    }

    @Override
    public @NotNull List<SessionSearch.TurnPreview> turns(@NotNull String sessionId) {
        return conversations().listSessionTurns(sessionId);
    }

    @Override
    public @NotNull List<EntryData> turnEntries(@NotNull String turnId) {
        return conversations().loadTurnEntries(turnId);
    }

    @Override
    public @NotNull List<String> branches() {
        return conversations().listSessionBranches();
    }

    @Override
    public @Nullable String currentSessionId() {
        return conversations().findCurrentSessionId(project.getBasePath());
    }
}
