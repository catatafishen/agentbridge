package com.github.catatafishen.agentbridge.psi.tools.terminal;

import org.junit.jupiter.api.Test;

import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class TerminalOutputMarkTest {

    private static final Pattern EXIT = Pattern.compile("EXIT=\\d");
    private static final String PREVIOUS = "$ ./gradlew test; echo EXIT=$?\nBUILD FAILED\nEXIT=1\n$ ";

    @Test
    void outputOfAnEarlierCommandDoesNotMatch() {
        var mark = TerminalOutputMark.of(PREVIOUS);
        String running = PREVIOUS + "./gradlew build; echo EXIT=$?\n> Task :compileJava\n";

        assertNull(mark.findAfter(EXIT, running));
    }

    @Test
    void outputOfTheNewCommandMatches() {
        var mark = TerminalOutputMark.of(PREVIOUS);
        String done = PREVIOUS + "./gradlew build; echo EXIT=$?\nBUILD SUCCESSFUL\nEXIT=0\n$ ";

        var matcher = mark.findAfter(EXIT, done);
        assertNotNull(matcher);
        assertEquals("EXIT=0", matcher.group());
    }

    @Test
    void trailingBlankScreenLinesAreNotPartOfTheMark() {
        var mark = TerminalOutputMark.of(PREVIOUS + "\n\n\n   ");
        String done = PREVIOUS + "make\nEXIT=0\n";

        assertNotNull(mark.findAfter(EXIT, done), "the blank padding is overwritten by the new output");
    }

    @Test
    void boundaryIsFoundAgainAfterTheHistoryDroppedItsOldestLines() {
        String history = "x".repeat(TerminalOutputMark.TAIL_LENGTH) + "\n";
        var mark = TerminalOutputMark.of("old line 1\n" + history + PREVIOUS);
        String trimmed = history + PREVIOUS + "make\nEXIT=0\n$ ";

        int start = mark.newOutputStart(trimmed);
        assertEquals(trimmed.indexOf("$ make") + 1, start, "right after the prompt the mark ended on");
        var matcher = mark.findAfter(EXIT, trimmed);
        assertNotNull(matcher);
        assertEquals("EXIT=0", matcher.group());
    }

    @Test
    void everythingIsNewWhenTheBufferWasCleared() {
        var mark = TerminalOutputMark.of(PREVIOUS);

        assertEquals(0, mark.newOutputStart("EXIT=0\n$ "));
    }

    @Test
    void emptyBufferMarksTheStart() {
        var mark = TerminalOutputMark.of("");

        assertEquals(0, mark.newOutputStart("make\nEXIT=0"));
        assertNotNull(mark.findAfter(EXIT, "make\nEXIT=0"));
    }

    @Test
    void lineAnchorSeesTheTextBeforeTheMark() {
        var mark = TerminalOutputMark.of("$ echo hi");
        Pattern lineStart = Pattern.compile("(?m)^hi");

        assertNull(mark.findAfter(lineStart, "$ echo hi there"), "the mark is not a line start");
        assertNotNull(mark.findAfter(lineStart, "$ echo hi\nhi\n$ "));
    }

    @Test
    void tailIsLimitedToTheConfiguredLength() {
        var mark = TerminalOutputMark.of("x".repeat(1_000));

        assertEquals(1_000, mark.offset());
        assertEquals(TerminalOutputMark.TAIL_LENGTH, mark.tail().length());
    }
}
