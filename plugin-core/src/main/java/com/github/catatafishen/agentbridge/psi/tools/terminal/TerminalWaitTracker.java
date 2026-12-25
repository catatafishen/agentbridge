package com.github.catatafishen.agentbridge.psi.tools.terminal;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.regex.Pattern;

/**
 * Decides when {@code read_terminal_output} may stop waiting. Pure logic with an injected clock, so it can be
 * unit-tested without a terminal.
 *
 * <p>With a {@code wait_for} pattern the wait ends as soon as the output written after the {@link TerminalOutputMark}
 * matches it; text that was already in the buffer before the mark is ignored. Without a pattern, it ends once the
 * output has changed since the wait started and then stayed unchanged for {@link #IDLE_MS}. In both cases the
 * deadline ends the wait.
 */
final class TerminalWaitTracker {

    /**
     * How long the output must stay unchanged, after having changed, to count as "finished".
     */
    static final long IDLE_MS = 2_000;

    private static final String WAIT_ENDED_AFTER = "Wait ended after ";

    /**
     * Why the wait ended.
     */
    enum Reason {MATCHED, IDLE, TIMEOUT, INTERRUPTED}

    private final @Nullable Pattern pattern;
    private final @NotNull TerminalOutputMark mark;
    private final long deadlineMs;
    private final String baseline;
    private String last;
    private long lastChangeMs;
    private boolean changed;

    /**
     * @param mark where the output the pattern may match begins
     */
    TerminalWaitTracker(@Nullable Pattern pattern, @NotNull TerminalOutputMark mark, @NotNull String baseline,
                        long nowMs, long timeoutMs) {
        this.pattern = pattern;
        this.mark = mark;
        this.baseline = baseline;
        this.last = baseline;
        this.lastChangeMs = nowMs;
        this.deadlineMs = nowMs + timeoutMs;
    }

    /**
     * Feeds the current buffer text and returns the reason to stop waiting, or null to keep waiting.
     * A pattern match takes precedence over the deadline.
     */
    @Nullable Reason observe(@NotNull String text, long nowMs) {
        if (pattern != null && mark.findAfter(pattern, text) != null) return Reason.MATCHED;
        if (!text.equals(last)) {
            last = text;
            lastChangeMs = nowMs;
            changed = !text.equals(baseline) || changed;
        }
        if (pattern == null && changed && nowMs - lastChangeMs >= IDLE_MS) return Reason.IDLE;
        return nowMs >= deadlineMs ? Reason.TIMEOUT : null;
    }

    static @NotNull String describe(@NotNull Reason reason, long waitedMs) {
        return switch (reason) {
            case MATCHED -> WAIT_ENDED_AFTER + waitedMs + " ms: wait_for pattern matched.";
            case IDLE -> WAIT_ENDED_AFTER + waitedMs + " ms: output stopped changing.";
            case INTERRUPTED -> "Wait interrupted after " + waitedMs + " ms.";
            case TIMEOUT -> WAIT_ENDED_AFTER + waitedMs + " ms: timeout reached, the command may still "
                + "be running.";
        };
    }
}
