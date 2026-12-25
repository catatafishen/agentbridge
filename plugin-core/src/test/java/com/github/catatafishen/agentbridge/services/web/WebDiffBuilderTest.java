package com.github.catatafishen.agentbridge.services.web;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebDiffBuilderTest {

    /**
     * {@code count} lines named {@code line 1} to {@code line <count>}, each ending in a newline.
     */
    private static String lines(int count) {
        return IntStream.rangeClosed(1, count).mapToObj(i -> "line " + i + "\n").collect(Collectors.joining());
    }

    /**
     * The lines of a hunk as a unified diff writes them.
     */
    private static List<String> unified(WebDiffBuilder.Hunk hunk) {
        return hunk.lines().stream().map(line -> line.kind() + line.text()).toList();
    }

    @Test
    void identicalTextsHaveNoHunks() {
        WebDiffBuilder.Result result = WebDiffBuilder.build(lines(5), lines(5));
        assertTrue(result.hunks().isEmpty());
        assertFalse(result.truncated());
        assertFalse(result.tooLarge());
    }

    @Test
    void aChangedLineIsShownWithThreeLinesOfContextOnEachSide() {
        String after = lines(10).replace("line 5\n", "line five\n");
        WebDiffBuilder.Hunk hunk = WebDiffBuilder.build(lines(10), after).hunks().getFirst();
        assertEquals(2, hunk.oldStart());
        assertEquals(2, hunk.newStart());
        assertEquals(List.of(" line 2", " line 3", " line 4", "-line 5", "+line five", " line 6", " line 7", " line 8"),
            unified(hunk));
    }

    @Test
    void aChangeAtTheStartHasContextOnlyAfterIt() {
        String after = "new first\n" + lines(5);
        WebDiffBuilder.Hunk hunk = WebDiffBuilder.build(lines(5), after).hunks().getFirst();
        assertEquals(1, hunk.oldStart());
        assertEquals(1, hunk.newStart());
        assertEquals(List.of("+new first", " line 1", " line 2", " line 3"), unified(hunk));
    }

    @Test
    void changesFarApartGetTheirOwnHunks() {
        String after = lines(30).replace("line 2\n", "two\n").replace("line 20\n", "twenty\n");
        List<WebDiffBuilder.Hunk> hunks = WebDiffBuilder.build(lines(30), after).hunks();
        assertEquals(2, hunks.size());
        assertEquals(17, hunks.get(1).oldStart());
    }

    @Test
    void changesWhoseContextWouldOverlapShareOneHunk() {
        // Six unchanged lines between them: the context of one reaches the other.
        String after = lines(20).replace("line 5\n", "five\n").replace("line 12\n", "twelve\n");
        List<WebDiffBuilder.Hunk> hunks = WebDiffBuilder.build(lines(20), after).hunks();
        assertEquals(1, hunks.size());
        List<String> lines = unified(hunks.getFirst());
        assertEquals(" line 2", lines.getFirst());
        assertEquals(" line 15", lines.getLast());
        assertTrue(lines.containsAll(List.of(" line 8", "-line 12", "+twelve")));
    }

    @Test
    void aCreatedFileIsAllAddedLines() {
        WebDiffBuilder.Hunk hunk = WebDiffBuilder.build(null, "a\nb\n").hunks().getFirst();
        assertEquals(List.of("+a", "+b"), unified(hunk));
        assertEquals(1, hunk.newStart());
    }

    @Test
    void aDeletedFileIsAllRemovedLines() {
        WebDiffBuilder.Hunk hunk = WebDiffBuilder.build("a\nb", null).hunks().getFirst();
        assertEquals(List.of("-a", "-b"), unified(hunk));
    }

    @Test
    void lineEndingsAreNotPartOfTheLines() {
        assertArrayEquals(new String[]{"a", "b"}, WebDiffBuilder.splitLines("a\r\nb\r\n"));
        assertArrayEquals(new String[]{"a", ""}, WebDiffBuilder.splitLines("a\n\n"));
        assertArrayEquals(new String[0], WebDiffBuilder.splitLines(""));
    }

    @Test
    void theLineCountsOfBothSidesAreSent() {
        WebDiffBuilder.Result result = WebDiffBuilder.build(lines(10), lines(12));
        assertEquals(10, result.oldLineCount());
        assertEquals(12, result.newLineCount());
    }

    @Test
    void theWholeFileIsOneHunkWithTheChangesInTheirPlaces() {
        String after = lines(30).replace("line 2\n", "two\n").replace("line 20\n", "twenty\n");
        List<WebDiffBuilder.Hunk> hunks = WebDiffBuilder.build(lines(30), after, true).hunks();
        assertEquals(1, hunks.size());
        WebDiffBuilder.Hunk hunk = hunks.getFirst();
        assertEquals(1, hunk.oldStart());
        assertEquals(1, hunk.newStart());
        List<String> lines = unified(hunk);
        assertEquals(32, lines.size());
        assertEquals(List.of(" line 1", "-line 2", "+two", " line 3"), lines.subList(0, 4));
        assertEquals(" line 30", lines.getLast());
    }

    @Test
    void theWholeFileOfAnUnchangedTextIsAllUnchangedLines() {
        WebDiffBuilder.Hunk hunk = WebDiffBuilder.build("a\nb\n", "a\nb\n", true).hunks().getFirst();
        assertEquals(List.of(" a", " b"), unified(hunk));
    }

    @Test
    void theWholeFileHasAHigherLimit() {
        String text = lines(WebDiffBuilder.MAX_LINES + 50);
        WebDiffBuilder.Result whole = WebDiffBuilder.build(text, text, true);
        assertFalse(whole.truncated());
        WebDiffBuilder.Result tooLong = WebDiffBuilder.build(null, lines(WebDiffBuilder.MAX_WHOLE_LINES + 1), true);
        assertTrue(tooLong.truncated());
        assertEquals(WebDiffBuilder.MAX_WHOLE_LINES, tooLong.hunks().getFirst().lines().size());
    }

    @Test
    void aLongDiffIsCutAndSaysSo() {
        WebDiffBuilder.Result result = WebDiffBuilder.build(null, lines(WebDiffBuilder.MAX_LINES + 50));
        assertTrue(result.truncated());
        int shown = result.hunks().stream().mapToInt(hunk -> hunk.lines().size()).sum();
        assertEquals(WebDiffBuilder.MAX_LINES, shown);
    }
}
