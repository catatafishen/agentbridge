package com.github.catatafishen.agentbridge.session;

import org.jetbrains.annotations.NotNull;

import java.util.Set;

/**
 * Status notes shown in a background sub-agent's section in place of its answer, while it runs and once it ends,
 * and in a foreground sub-agent's section when a stop ends it. They are saved as the sub-agent's result, so the chat
 * after a restore and the exporters recognise them here.
 */
public final class BackgroundSubAgentNotes {

    public static final String STOPPED_BY_USER = "Stopped by user";
    public static final String RUNNING =
        "Working in the background. The main agent reports the result when the sub-agent finishes.";
    public static final String COMPLETED = "✓ Finished. The main agent's report follows.";
    /**
     * A prefix: the error, when there is one, follows after a colon.
     */
    public static final String FAILED = "✖ The sub-agent failed";
    public static final String INTERRUPTED = "✖ The sub-agent was interrupted.";
    public static final String CONTINUED = "✓ A follow-up continues this sub-agent's work below.";
    public static final String QUIET = "✓ No more activity from the agent, so this is treated as finished.";
    public static final String STOPPED = "✖ " + STOPPED_BY_USER;
    public static final String SESSION_ENDED = "✖ The session ended before the sub-agent reported.";

    private static final Set<String> NOTES =
        Set.of(RUNNING, COMPLETED, INTERRUPTED, CONTINUED, QUIET, STOPPED, SESSION_ENDED);
    private static final Set<String> FINISHED_NOTES = Set.of(COMPLETED, CONTINUED, QUIET);

    private BackgroundSubAgentNotes() {
    }

    /**
     * True when {@code text} is one of these notes rather than a sub-agent's answer.
     */
    public static boolean isNote(@NotNull String text) {
        return NOTES.contains(text) || text.startsWith(FAILED);
    }

    /**
     * The note for a sub-agent that a stop ended while it ran: {@link #STOPPED} when the user stopped it, otherwise
     * {@link #SESSION_ENDED}, as the connection to the agent was closed.
     */
    public static @NotNull String forStop(@NotNull String reason) {
        return STOPPED_BY_USER.equals(reason) ? STOPPED : SESSION_ENDED;
    }

    /**
     * True when {@code text} is a note for a sub-agent that finished normally, so what it wrote last is its report.
     * False for the other notes: it is still running, failed, was interrupted or stopped, or its session ended.
     */
    public static boolean isFinishedNote(@NotNull String text) {
        return FINISHED_NOTES.contains(text);
    }
}
