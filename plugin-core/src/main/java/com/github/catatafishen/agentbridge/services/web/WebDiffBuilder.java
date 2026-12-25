package com.github.catatafishen.agentbridge.services.web;

import com.intellij.util.diff.Diff;
import com.intellij.util.diff.FilesTooBigForDiffException;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Turns the before and after text of a file into the hunks the web UI's Changes view draws: the
 * changed lines plus {@value #CONTEXT} unchanged lines around each change, as in a unified diff,
 * or the whole file as one hunk with the changes marked in it.
 */
public final class WebDiffBuilder {

    /**
     * Unchanged lines shown on each side of a change.
     */
    static final int CONTEXT = 3;

    /**
     * The most lines a diff of the changes holds. Beyond this a phone is better served by the IDE
     * than by a page that takes seconds to draw, so the rest is left out and
     * {@link Result#truncated()} is set.
     */
    public static final int MAX_LINES = 2000;

    /**
     * The most lines of a whole file; the page also takes its unchanged lines from it.
     */
    public static final int MAX_WHOLE_LINES = 10_000;

    /**
     * One line of a hunk: {@code ' '} unchanged, {@code '-'} removed, {@code '+'} added.
     */
    public record Line(char kind, @NotNull String text) {
    }

    /**
     * A run of lines starting at the given 1-based line numbers of the old and new text.
     */
    public record Hunk(int oldStart, int newStart, @NotNull List<Line> lines) {
    }

    /**
     * @param truncated    lines were left out after the limit
     * @param tooLarge     the texts were too large to compare at all; {@code hunks} is empty
     * @param oldLineCount lines of the text before the agent's edits
     * @param newLineCount lines of the current text
     */
    public record Result(@NotNull List<Hunk> hunks, boolean truncated, boolean tooLarge,
                         int oldLineCount, int newLineCount) {
    }

    private WebDiffBuilder() {
    }

    /**
     * The changes with {@value #CONTEXT} lines around each.
     */
    public static @NotNull Result build(@Nullable String before, @Nullable String after) {
        return build(before, after, false);
    }

    /**
     * @param before the text before the agent's edits; {@code null} for a file the agent created
     * @param after  the current text; {@code null} for a file the agent deleted
     * @param whole  the whole file as one hunk rather than the changes with context
     */
    public static @NotNull Result build(@Nullable String before, @Nullable String after, boolean whole) {
        String[] oldLines = splitLines(before);
        String[] newLines = splitLines(after);
        List<Diff.Change> changes = new ArrayList<>();
        try {
            Diff.Change change = Diff.buildChanges(oldLines, newLines);
            while (change != null) {
                changes.add(change);
                change = change.link;
            }
        } catch (FilesTooBigForDiffException e) {
            return new Result(List.of(), false, true, oldLines.length, newLines.length);
        }
        HunkWriter writer = new HunkWriter(oldLines, newLines, whole ? MAX_WHOLE_LINES : MAX_LINES);
        return whole ? writer.writeWhole(changes) : writer.write(changes);
    }

    /**
     * Lines without their terminators; a final newline does not start another line.
     */
    static String @NotNull [] splitLines(@Nullable String text) {
        if (text == null || text.isEmpty()) return new String[0];
        String[] lines = text.split("\n", -1);
        int count = text.endsWith("\n") ? lines.length - 1 : lines.length;
        String[] result = new String[count];
        for (int i = 0; i < count; i++) {
            String line = lines[i];
            result[i] = line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
        }
        return result;
    }

    /**
     * Builds hunks from consecutive changes, merging those whose context would overlap.
     */
    private static final class HunkWriter {
        private final String[] oldLines;
        private final String[] newLines;
        private final int maxLines;
        private final List<Hunk> hunks = new ArrayList<>();
        private int written;
        private boolean truncated;

        HunkWriter(String[] oldLines, String[] newLines, int maxLines) {
            this.oldLines = oldLines;
            this.newLines = newLines;
            this.maxLines = maxLines;
        }

        Result write(List<Diff.Change> changes) {
            int first = 0;
            while (first < changes.size() && !truncated) {
                int last = first;
                while (last + 1 < changes.size() && gapAfter(changes.get(last), changes.get(last + 1)) <= 2 * CONTEXT) {
                    last++;
                }
                Diff.Change start = changes.get(first);
                Diff.Change end = changes.get(last);
                int oldStart = Math.max(0, start.line0 - CONTEXT);
                int oldEnd = Math.min(oldLines.length, end.line0 + end.deleted + CONTEXT);
                writeHunk(changes.subList(first, last + 1), oldStart, oldEnd);
                first = last + 1;
            }
            return result();
        }

        /**
         * Every line of the file in one hunk, the changes in their places.
         */
        Result writeWhole(List<Diff.Change> changes) {
            writeHunk(changes, 0, oldLines.length);
            return result();
        }

        private Result result() {
            return new Result(List.copyOf(hunks), truncated, false, oldLines.length, newLines.length);
        }

        private static int gapAfter(Diff.Change change, Diff.Change next) {
            return next.line0 - (change.line0 + change.deleted);
        }

        /**
         * Writes the changes of {@code group} with the unchanged lines from {@code oldStart} up to
         * {@code oldEnd} (0-based, exclusive) of the old text around them.
         */
        private void writeHunk(List<Diff.Change> group, int oldStart, int oldEnd) {
            // Unchanged lines line up, so the new side starts as far before the first change as the
            // old side; without changes both sides are the same.
            int newStart = group.isEmpty() ? oldStart : group.getFirst().line1 - (group.getFirst().line0 - oldStart);
            List<Line> lines = new ArrayList<>();
            int oldLine = oldStart;
            for (Diff.Change change : group) {
                while (oldLine < change.line0) add(lines, ' ', oldLines[oldLine++]);
                for (int i = 0; i < change.deleted; i++) add(lines, '-', oldLines[change.line0 + i]);
                for (int i = 0; i < change.inserted; i++) add(lines, '+', newLines[change.line1 + i]);
                oldLine = change.line0 + change.deleted;
            }
            while (oldLine < oldEnd) add(lines, ' ', oldLines[oldLine++]);
            if (!lines.isEmpty()) hunks.add(new Hunk(oldStart + 1, newStart + 1, List.copyOf(lines)));
        }

        private void add(List<Line> lines, char kind, String text) {
            if (written >= maxLines) {
                truncated = true;
                return;
            }
            lines.add(new Line(kind, text));
            written++;
        }
    }
}
