package com.github.catatafishen.agentbridge.services.web;

import com.intellij.util.diff.Diff;
import com.intellij.util.diff.FilesTooBigForDiffException;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Turns the before and after text of a file into the hunks the web UI's Changes view draws: the
 * changed lines plus {@value #CONTEXT} unchanged lines around each change, as in a unified diff.
 */
public final class WebDiffBuilder {

    /** Unchanged lines shown on each side of a change. */
    static final int CONTEXT = 3;

    /**
     * The most lines a diff holds. Beyond this a phone is better served by the IDE than by a page
     * that takes seconds to draw, so the rest is left out and {@link Result#truncated()} is set.
     */
    public static final int MAX_LINES = 2000;

    /** One line of a hunk: {@code ' '} unchanged, {@code '-'} removed, {@code '+'} added. */
    public record Line(char kind, @NotNull String text) {
    }

    /** A run of lines starting at the given 1-based line numbers of the old and new text. */
    public record Hunk(int oldStart, int newStart, @NotNull List<Line> lines) {
    }

    /**
     * @param truncated lines were left out after {@link #MAX_LINES}
     * @param tooLarge  the texts were too large to compare at all; {@code hunks} is empty
     */
    public record Result(@NotNull List<Hunk> hunks, boolean truncated, boolean tooLarge) {
    }

    private WebDiffBuilder() {
    }

    /**
     * @param before the text before the agent's edits; {@code null} for a file the agent created
     * @param after  the current text; {@code null} for a file the agent deleted
     */
    public static @NotNull Result build(@Nullable String before, @Nullable String after) {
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
            return new Result(List.of(), false, true);
        }
        return new HunkWriter(oldLines, newLines).write(changes);
    }

    /** Lines without their terminators; a final newline does not start another line. */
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

    /** Builds hunks from consecutive changes, merging those whose context would overlap. */
    private static final class HunkWriter {
        private final String[] oldLines;
        private final String[] newLines;
        private final List<Hunk> hunks = new ArrayList<>();
        private int written;
        private boolean truncated;

        HunkWriter(String[] oldLines, String[] newLines) {
            this.oldLines = oldLines;
            this.newLines = newLines;
        }

        Result write(List<Diff.Change> changes) {
            int first = 0;
            while (first < changes.size() && !truncated) {
                int last = first;
                while (last + 1 < changes.size() && gapAfter(changes.get(last), changes.get(last + 1)) <= 2 * CONTEXT) {
                    last++;
                }
                writeHunk(changes.subList(first, last + 1));
                first = last + 1;
            }
            return new Result(List.copyOf(hunks), truncated, false);
        }

        private static int gapAfter(Diff.Change change, Diff.Change next) {
            return next.line0 - (change.line0 + change.deleted);
        }

        private void writeHunk(List<Diff.Change> group) {
            Diff.Change first = group.getFirst();
            Diff.Change last = group.getLast();
            int oldStart = Math.max(0, first.line0 - CONTEXT);
            // Unchanged lines line up, so the new side starts as far before the change as the old side.
            int newStart = first.line1 - (first.line0 - oldStart);
            int oldEnd = Math.min(oldLines.length, last.line0 + last.deleted + CONTEXT);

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
            if (written >= MAX_LINES) {
                truncated = true;
                return;
            }
            lines.add(new Line(kind, text));
            written++;
        }
    }
}
