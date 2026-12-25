package com.github.catatafishen.agentbridge.session;

import com.github.catatafishen.agentbridge.services.GenericSettings;
import com.github.catatafishen.agentbridge.session.db.ConversationService;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.Objects;

/**
 * Decides, before an agent connects, which session the chat continues: a fresh one, or a session
 * from the history. Used by the connect panel and by the web UI's History view, so both resume a
 * session the same way.
 *
 * <p>The chosen session becomes {@link ConversationService}'s current session, which the chat
 * restores once the agent is connected; the agent itself is prepared by
 * {@link SessionSwitchService}.</p>
 */
public record SessionResumer(@NotNull Project project) {

    /**
     * The next connection starts a fresh session: no agent session is resumed, and the chat opens
     * empty.
     */
    public void startFresh(@NotNull String profileId) {
        new GenericSettings(profileId, project).setResumeSessionId(null);
        // Clear Claude CLI resume state so it starts fresh (no --resume). An agent switch exports nothing
        // to replace it, since the current session id is reset below.
        SessionSwitchService.getInstance(project).clearClaudeResumeState();
        // Without a current session, the chat's restore finds nothing and opens empty rather than with
        // the previous session.
        ConversationService.getInstance(project).resetCurrentSessionId(project.getBasePath());
    }

    /**
     * The next connection continues {@code switchTo}, or keeps the current session when it is
     * {@code null}.
     *
     * @param sameAgent whether {@code profileId} is the active agent; on an agent switch,
     *                  {@link SessionSwitchService#onAgentSwitch} prepares the session instead
     * @return whether the current session changed, so the chat must be cleared and reloaded
     * @throws IOException when the chosen session cannot be recorded; the agent is still prepared
     *                     for the current one
     */
    public boolean resume(@NotNull String profileId, @Nullable String switchTo, boolean sameAgent) throws IOException {
        IOException failure = null;
        boolean switched = false;
        if (switchTo != null) {
            try {
                ConversationService.getInstance(project).setCurrentSessionId(project.getBasePath(), switchTo);
                switched = true;
                // The agent session to resume follows from the conversation, not from the last one.
                new GenericSettings(profileId, project).setResumeSessionId(null);
            } catch (IOException e) {
                failure = e;
            }
        }
        if (sameAgent) SessionSwitchService.getInstance(project).prepareSession(profileId);
        if (failure != null) throw failure;
        return switched;
    }

    /**
     * The session to switch to so that the chat continues {@code sessionId}, or {@code null} when it
     * already does.
     */
    public static @Nullable String switchTarget(@NotNull String sessionId, @Nullable String currentSessionId) {
        return Objects.equals(sessionId, currentSessionId) ? null : sessionId;
    }
}
