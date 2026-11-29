package com.github.catatafishen.agentbridge.session;

import com.github.catatafishen.agentbridge.session.db.AgentSessionStore;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;

/**
 * Whether an agent continues a conversation on its own session or on a copy exported from AgentBridge's record. A
 * copy is trimmed to the agent's history limit and loses what only the agent kept, such as its compaction summary or
 * a sub-agent's report, so the agent's own session is preferred whenever it holds the whole conversation.
 *
 * @param agentSessionId the session to resume; null for {@link Action#COPY}
 */
public record SessionResumePlan(@NotNull Action action, @Nullable String agentSessionId) {

    public enum Action {RESUME, COPY}

    private static final SessionResumePlan COPY = new SessionResumePlan(Action.COPY, null);

    /**
     * Whether the agent gets a copy even of a conversation its own session holds. A killed Copilot CLI may not have
     * flushed {@code events.jsonl}, and Claude CLI's own file can point {@code --resume} at the wrong prompt; Kiro,
     * Junie and Codex are not verified. OpenCode stores complete sessions, and an agent without an export format has
     * no copy to get.
     */
    public static boolean needsExportToResume(@NotNull String profileId) {
        return switch (SessionSwitchService.classifyExportTarget(profileId)) {
            case "opencode", "generic" -> false;
            default -> true;
        };
    }

    /**
     * The plan for the agent's next connection to the current conversation, whether it stays on it (restart,
     * reconnect, IDE close) or takes it up (picked in the connect panel, or after an agent switch). Its own session
     * counts only if the conversation's last turn was sent to it: otherwise turns made with another agent or session
     * would be missing.
     */
    @NotNull
    public static SessionResumePlan decide(boolean needsExport,
                                           @Nullable AgentSessionStore.AgentSession known,
                                           @Nullable String lastTurnId) {
        if (needsExport || known == null || !Objects.equals(known.lastTurnId(), lastTurnId)) return COPY;
        return new SessionResumePlan(Action.RESUME, known.agentSessionId());
    }
}
