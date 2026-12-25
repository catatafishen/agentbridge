package com.github.catatafishen.agentbridge.psi.tools.terminal;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Where the new output of a terminal begins, so a {@code wait_for} pattern can ignore text that was already in the
 * buffer: a reused terminal still shows the {@code EXIT=0} of the previous command, which would otherwise end a wait
 * for the next one at once.
 *
 * <p>The mark is the length of the buffer at the moment it was taken, plus the text just before that point. The
 * offset alone is not enough because the terminal drops its oldest lines once its history is full, which shifts every
 * later offset; the tail is then looked up again to find the boundary. When the tail is gone too (the buffer was
 * cleared, or all of it scrolled out of the history), everything in the buffer is newer than the mark.
 *
 * <p>Trailing whitespace is left out of the mark: the terminal pads the screen with blank lines and spaces after the
 * prompt that the next output overwrites, so they would make the tail fail to match.
 */
record TerminalOutputMark(int offset, @NotNull String tail) {

    /**
     * Characters before the boundary that identify it again after the history was trimmed.
     */
    static final int TAIL_LENGTH = 200;

    /**
     * A mark at the end of {@code snapshot}, ignoring its trailing whitespace.
     */
    static @NotNull TerminalOutputMark of(@NotNull String snapshot) {
        String content = snapshot.stripTrailing();
        int end = content.length();
        return new TerminalOutputMark(end, content.substring(Math.max(0, end - TAIL_LENGTH)));
    }

    /**
     * The index in {@code text} at which output written after this mark begins.
     */
    int newOutputStart(@NotNull String text) {
        int tailStart = offset - tail.length();
        if (offset <= text.length() && text.startsWith(tail, tailStart)) return offset;
        int found = text.indexOf(tail);
        return found < 0 ? 0 : found + tail.length();
    }

    /**
     * A matcher positioned on the first match of {@code pattern} in the output written after this mark, or null
     * when there is none. Lookbehind and line anchors see the text before the mark, so {@code ^} matches only at a
     * real line start.
     */
    @Nullable Matcher findAfter(@NotNull Pattern pattern, @NotNull String text) {
        Matcher matcher = pattern.matcher(text);
        matcher.region(newOutputStart(text), text.length());
        matcher.useTransparentBounds(true);
        matcher.useAnchoringBounds(false);
        return matcher.find() ? matcher : null;
    }
}
