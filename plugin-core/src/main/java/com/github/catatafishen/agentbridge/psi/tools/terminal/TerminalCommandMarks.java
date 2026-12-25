package com.github.catatafishen.agentbridge.psi.tools.terminal;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The {@link TerminalOutputMark} taken just before {@code run_in_terminal} last sent a command to each terminal, so
 * {@code read_terminal_output} can match {@code wait_for} against that command's output only. Keyed by terminal_id,
 * which is a random UUID and therefore unique across projects. {@code close_terminal} forgets the entry.
 */
final class TerminalCommandMarks {

    private static final Map<String, TerminalOutputMark> MARKS = new ConcurrentHashMap<>();

    private TerminalCommandMarks() {
    }

    static void record(@NotNull String terminalId, @NotNull TerminalOutputMark mark) {
        MARKS.put(terminalId, mark);
    }

    /**
     * The mark of the last command sent to the terminal, or null when run_in_terminal has sent none.
     */
    static @Nullable TerminalOutputMark lastCommand(@NotNull String terminalId) {
        return MARKS.get(terminalId);
    }

    static void forget(@NotNull String terminalId) {
        MARKS.remove(terminalId);
    }
}
