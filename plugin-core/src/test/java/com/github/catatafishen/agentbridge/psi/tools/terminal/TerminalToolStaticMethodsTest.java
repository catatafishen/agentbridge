package com.github.catatafishen.agentbridge.psi.tools.terminal;

import com.github.catatafishen.agentbridge.services.AgentTabTracker;
import com.google.gson.JsonObject;
import com.intellij.openapi.project.Project;
import com.intellij.ui.content.Content;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TerminalToolStaticMethodsTest {

    @Test
    void reusesMostRecentTerminalOwnedByCaller() throws Exception {
        Project project = mock(Project.class);
        AgentTabTracker tracker = mock(AgentTabTracker.class);
        Content content = content("Agent: build (1)");
        Object widget = new Object();
        when(project.getService(AgentTabTracker.class)).thenReturn(tracker);
        when(tracker.findOwnedTerminal("session-a", null, null))
            .thenReturn(new AgentTabTracker.AgentTerminal("terminal-a", content));
        TestTerminalTool tool = new TestTerminalTool(project, widget, content);

        TerminalTool.TerminalWidgetResult result = tool.open(null, null, false);

        assertSame(widget, result.widget());
        assertEquals("terminal-a", result.terminalId());
        assertEquals("Agent: build (1)", result.tabName());
        assertTrue(result.reused());
        verify(tracker, never()).hasOpenTerminalCapacity("session-a");
    }

    @Test
    void rejectsOwnedTerminalWhoseIdeWidgetDisappeared() {
        Project project = mock(Project.class);
        AgentTabTracker tracker = mock(AgentTabTracker.class);
        Content content = content("Agent: stale");
        when(project.getService(AgentTabTracker.class)).thenReturn(tracker);
        when(tracker.findOwnedTerminal("session-a", null, null))
            .thenReturn(new AgentTabTracker.AgentTerminal("terminal-stale", content));
        TestTerminalTool tool = new TestTerminalTool(project, null, content);

        IllegalStateException error = assertThrows(IllegalStateException.class,
            () -> tool.open(null, null, false));

        assertTrue(error.getMessage().contains("terminal-stale"));
        assertTrue(error.getMessage().contains("no terminal widget"));
        verify(tracker, never()).hasOpenTerminalCapacity("session-a");
    }

    @Test
    void rejectsUnknownExplicitTerminalIdInsteadOfOpeningAnotherTab() {
        Project project = mock(Project.class);
        AgentTabTracker tracker = mock(AgentTabTracker.class);
        when(project.getService(AgentTabTracker.class)).thenReturn(tracker);
        TestTerminalTool tool =
            new TestTerminalTool(project, null, content("Agent: unexpected"));

        IllegalStateException error = assertThrows(
            IllegalStateException.class,
            () -> tool.open("terminal-from-another-owner", null, false)
        );

        assertTrue(error.getMessage().contains("terminal-from-another-owner"));
        assertTrue(error.getMessage().contains("this MCP session"));
        verify(tracker, never()).hasOpenTerminalCapacity("session-a");
    }

    @Test
    void rejectsNewTerminalWhenOwnerLimitIsReached() {
        Project project = mock(Project.class);
        AgentTabTracker tracker = mock(AgentTabTracker.class);
        when(project.getService(AgentTabTracker.class)).thenReturn(tracker);
        when(tracker.hasOpenTerminalCapacity("session-a")).thenReturn(false);
        TestTerminalTool tool =
            new TestTerminalTool(project, null, content("Agent: overflow"));

        IllegalStateException error = assertThrows(
            IllegalStateException.class,
            () -> tool.open(null, "Agent: overflow", true)
        );

        assertTrue(error.getMessage().contains("3 per MCP session"));
        assertTrue(error.getMessage().contains("close_terminal"));
        assertEquals("Error: " + error.getMessage(), RunInTerminalTool.formatCapacityError(error));
        assertFalse(RunInTerminalTool.formatCapacityError(error).contains("run_command"));
    }

    @Test
    void createsAndTracksExactTerminalContent() throws Exception {
        Project project = mock(Project.class);
        AgentTabTracker tracker = mock(AgentTabTracker.class);
        Content content = content("Agent: echo test");
        when(project.getService(AgentTabTracker.class)).thenReturn(tracker);
        when(project.getBasePath()).thenReturn("/repo");
        when(tracker.hasOpenTerminalCapacity("session-a")).thenReturn(true);
        when(tracker.trackTerminal("session-a", content)).thenReturn("terminal-new");
        TestTerminalTool tool = new TestTerminalTool(project, null, content);

        TerminalTool.TerminalWidgetResult result = tool.open(null, null, false);

        assertSame(tool.createdWidget(), result.widget());
        assertEquals("terminal-new", result.terminalId());
        assertEquals("Agent: echo test", result.tabName());
        assertFalse(result.reused());
        verify(tracker).trackTerminal("session-a", content);
    }

    @Test
    void newTerminalStartsItsShellImmediatelyInsteadOfWaitingForTheToolWindow() throws Exception {
        Project project = mock(Project.class);
        AgentTabTracker tracker = mock(AgentTabTracker.class);
        Content content = content("Agent: eager");
        when(project.getService(AgentTabTracker.class)).thenReturn(tracker);
        when(tracker.hasOpenTerminalCapacity("session-a")).thenReturn(true);
        when(tracker.trackTerminal("session-a", content)).thenReturn("terminal-eager");
        TestTerminalTool tool = new TestTerminalTool(project, null, content);

        tool.open(null, null, false);

        // A deferred shell stays dormant while the Terminal tool window is hidden, so a command sent to it never
        // runs. This must stay false.
        assertEquals(Boolean.FALSE, tool.deferredStart());
    }

    @Test
    void rejectsCreatedTerminalWhoseIdeContentCannotBeResolved() {
        Project project = mock(Project.class);
        AgentTabTracker tracker = mock(AgentTabTracker.class);
        when(project.getService(AgentTabTracker.class)).thenReturn(tracker);
        when(tracker.hasOpenTerminalCapacity("session-a")).thenReturn(true);
        TestTerminalTool tool = new TestTerminalTool(project, null, null);

        IllegalStateException error = assertThrows(IllegalStateException.class,
            () -> tool.open(null, "Agent: missing", true));

        assertTrue(error.getMessage().contains("IDE content could not be resolved"));
        verify(tracker, never()).trackTerminal(anyString(), any());
    }

    @Test
    void reflectiveWidgetLookupReturnsNullWhenManagerHasNoSupportedMethod() {
        Project project = mock(Project.class);
        Content content = content("Agent: unresolved");
        TestTerminalTool tool = new TestTerminalTool(project, null, content);

        assertNull(tool.lookupWidget(Object.class, content));
    }

    @Test
    void reflectiveWidgetLookupUsesTheSupportedStaticManagerMethod() {
        Project project = mock(Project.class);
        Content content = content("Agent: resolved");
        Object widget = new Object();
        FakeWidgetLookupManager.widget = widget;
        TestTerminalTool tool = new TestTerminalTool(project, null, content);

        assertSame(widget, tool.lookupWidget(FakeWidgetLookupManager.class, content));
        assertSame(content, FakeWidgetLookupManager.content);
    }

    @Test
    void optionalSelectorNormalizesMissingNullAndBlankValues() {
        JsonObject args = new JsonObject();
        assertNull(TerminalTool.optionalSelector(args, "terminal_id"));

        args.add("terminal_id", com.google.gson.JsonNull.INSTANCE);
        assertNull(TerminalTool.optionalSelector(args, "terminal_id"));

        args.addProperty("terminal_id", "   ");
        assertNull(TerminalTool.optionalSelector(args, "terminal_id"));

        args.addProperty("terminal_id", "terminal-a");
        assertEquals("terminal-a", TerminalTool.optionalSelector(args, "terminal_id"));
    }

    @Test
    void selectorDescriptionExplainsEverySelectorMode() {
        assertEquals("terminal_id 'terminal-a'",
            TerminalTool.selectorDescription("terminal-a", "Agent: ignored"));
        assertEquals("tab_name 'Agent: build'",
            TerminalTool.selectorDescription(null, "Agent: build"));
        assertEquals("the caller's most recent terminal",
            TerminalTool.selectorDescription(null, null));
    }

    @Test
    void ownedTerminalSummaryMarksTheMostRecentTerminal() {
        Project project = mock(Project.class);
        AgentTabTracker tracker = mock(AgentTabTracker.class);
        when(project.getService(AgentTabTracker.class)).thenReturn(tracker);
        Content oldContent = content("Agent: old");
        Content newContent = content("Agent: new");
        when(tracker.listOpenTerminals(anyString())).thenReturn(List.of(
            new AgentTabTracker.AgentTerminal("terminal-old", oldContent),
            new AgentTabTracker.AgentTerminal("terminal-new", newContent)
        ));
        TestTerminalTool tool = new TestTerminalTool(
            project, null, content("Agent: unused"));

        String summary = tool.ownedTerminalSummary();

        assertTrue(summary.contains("  • Agent: old [terminal_id=terminal-old]"));
        assertTrue(summary.contains("  ▸ Agent: new [terminal_id=terminal-new]"));
    }

    // ── dormant terminal detection ──────────────────────────

    @Test
    void dormantTerminalWarning_emptyOrBlankBufferMeansShellNotStarted() {
        assertNotNull(TerminalTool.dormantTerminalWarning(null));
        assertNotNull(TerminalTool.dormantTerminalWarning(""));
        assertNotNull(TerminalTool.dormantTerminalWarning("  \n\t "));
    }

    @Test
    void dormantTerminalWarning_anyOutputMeansTerminalIsAlive() {
        assertNull(TerminalTool.dormantTerminalWarning("user@host:~/project$ "));
        assertNull(TerminalTool.dormantTerminalWarning("x"));
    }

    @Test
    void dormantTerminalWarning_tellsTheAgentWhatToDoNext() {
        String warning = TerminalTool.dormantTerminalWarning("");

        assertNotNull(warning);
        assertTrue(warning.contains("read_terminal_output"));
        assertTrue(warning.contains("run_command"));
    }

    @Test
    void awaitTerminalOutput_returnsAsSoonAsTheShellPrintsSomething() {
        TextSequenceTool tool = new TextSequenceTool(mock(Project.class), "", "", "prompt$ ", "never reached");

        CharSequence text = tool.await(5_000);

        assertEquals("prompt$ ", text.toString());
        assertEquals(3, tool.reads());
    }

    @Test
    void awaitTerminalOutput_givesUpAfterTheTimeoutAndReturnsTheEmptyBuffer() {
        TextSequenceTool tool = new TextSequenceTool(mock(Project.class), "");

        CharSequence text = tool.await(50);

        assertEquals("", text.toString());
        assertTrue(tool.reads() >= 1);
    }

    @Test
    void awaitTerminalOutput_doesNotWaitWhenOutputIsAlreadyThere() {
        TextSequenceTool tool = new TextSequenceTool(mock(Project.class), "already here");

        assertEquals("already here", tool.await(5_000).toString());
        assertEquals(1, tool.reads());
    }

    @Test
    void waitForWidget_returnsAsSoonAsThePatternMatches() {
        TextSequenceTool tool = new TextSequenceTool(
            mock(Project.class), "$ make", "building", "done\nAB_DONE_x_0", "never reached");

        String note = tool.waitFor(java.util.regex.Pattern.compile("AB_DONE_x_\\d+"), 30);

        assertTrue(note.contains("pattern matched"), note);
        assertEquals(3, tool.reads(), "one baseline read plus one read per poll until the match");
    }

    @Test
    void waitForWidget_reportsATimeoutWhenNothingMatches() {
        TextSequenceTool tool = new TextSequenceTool(mock(Project.class), "$ still running");

        String note = tool.waitFor(java.util.regex.Pattern.compile("NEVER"), 1);

        assertTrue(note.contains("timeout reached"), note);
    }

    @Test
    void waitForWidget_reportsTheExitCodeOfAMatchedMarker() {
        TextSequenceTool tool = new TextSequenceTool(
            mock(Project.class), "$ make", "done\nAB_DONE_a1b2c3d4_7\n$ ");

        var result = tool.waitForResult(java.util.regex.Pattern.compile("AB_DONE_[0-9a-f]+_\\d+"), 30);

        assertEquals(7, result.exitCode());
        assertTrue(result.note().contains("pattern matched"), result.note());
    }

    @Test
    void waitForWidget_hasNoExitCodeForAPatternThatIsNotAMarker() {
        TextSequenceTool tool = new TextSequenceTool(mock(Project.class), "$ x", "BUILD SUCCESSFUL");

        var result = tool.waitForResult(java.util.regex.Pattern.compile("BUILD \\w+"), 30);

        assertNull(result.exitCode());
    }

    @Test
    void waitForWidget_timeoutNoteDoesNotRepeatTheKeepWaitingInstruction() {
        TextSequenceTool tool = new TextSequenceTool(mock(Project.class), "$ still running");

        String note = tool.waitFor(java.util.regex.Pattern.compile("NEVER"), 1);

        assertFalse(note.contains("read_terminal_output"), note);
    }

    // ── close failure guidance ──────────────────────────────

    @Test
    void closeHint_alwaysExplainsHowToStopTheProcessAndRetry() {
        for (boolean running : new boolean[]{true, false}) {
            String hint = CloseTerminalTool.closeHint(running);

            assertTrue(hint.contains("{ctrl-c}"));
            assertTrue(hint.contains("write_terminal_input"));
            assertTrue(hint.contains("close_terminal again"));
        }
    }

    @Test
    void closeHint_namesTheRunningCommandWhenKnown() {
        assertTrue(CloseTerminalTool.closeHint(true).contains("still running"));
        assertTrue(CloseTerminalTool.closeHint(false).contains("most likely"));
    }

    private static Content content(String displayName) {
        Content content = mock(Content.class);
        when(content.getDisplayName()).thenReturn(displayName);
        return content;
    }

    // ── resolveInputEscapes ─────────────────────────────────

    @Test
    void resolveInputEscapes_plainTextUnchanged() {
        assertEquals("hello world", TerminalTool.resolveInputEscapes("hello world"));
    }

    @Test
    void resolveInputEscapes_enter() {
        assertEquals("\r", TerminalTool.resolveInputEscapes("{enter}"));
    }

    @Test
    void resolveInputEscapes_tab() {
        assertEquals("\t", TerminalTool.resolveInputEscapes("{tab}"));
    }

    @Test
    void resolveInputEscapes_ctrlC() {
        assertEquals("\u0003", TerminalTool.resolveInputEscapes("{ctrl-c}"));
    }

    @Test
    void resolveInputEscapes_ctrlD() {
        assertEquals("\u0004", TerminalTool.resolveInputEscapes("{ctrl-d}"));
    }

    @Test
    void resolveInputEscapes_ctrlZ() {
        assertEquals("\u001A", TerminalTool.resolveInputEscapes("{ctrl-z}"));
    }

    @Test
    void resolveInputEscapes_escape() {
        assertEquals("\u001B", TerminalTool.resolveInputEscapes("{escape}"));
    }

    @Test
    void resolveInputEscapes_backspace() {
        assertEquals("\u007F", TerminalTool.resolveInputEscapes("{backspace}"));
    }

    @Test
    void resolveInputEscapes_arrowKeys() {
        assertEquals("\u001B[A", TerminalTool.resolveInputEscapes("{up}"));
        assertEquals("\u001B[B", TerminalTool.resolveInputEscapes("{down}"));
        assertEquals("\u001B[C", TerminalTool.resolveInputEscapes("{right}"));
        assertEquals("\u001B[D", TerminalTool.resolveInputEscapes("{left}"));
    }

    @Test
    void resolveInputEscapes_backslashEscapes() {
        assertEquals("\n", TerminalTool.resolveInputEscapes("\\n"));
        assertEquals("\t", TerminalTool.resolveInputEscapes("\\t"));
    }

    @Test
    void resolveInputEscapes_mixedEscapesAndText() {
        assertEquals("ls -la\r", TerminalTool.resolveInputEscapes("ls -la{enter}"));
    }

    @Test
    void resolveInputEscapes_multipleEscapes() {
        assertEquals("\u001B[B\u001B[B\r", TerminalTool.resolveInputEscapes("{down}{down}{enter}"));
    }

    @Test
    void resolveInputEscapes_emptyString() {
        assertEquals("", TerminalTool.resolveInputEscapes(""));
    }

    // ── describeInput ───────────────────────────────────────

    @Test
    void describeInput_plainText() {
        assertEquals("'hello'", TerminalTool.describeInput("hello", "hello"));
    }

    @Test
    void describeInput_withEscapeSequences() {
        assertEquals("'ls{enter}' (3 chars)", TerminalTool.describeInput("ls{enter}", "ls\r"));
    }

    @Test
    void describeInput_withBackslashN() {
        assertEquals("'line1\\nline2' (11 chars)", TerminalTool.describeInput("line1\\nline2", "line1\nline2"));
    }

    // ── tailLines ───────────────────────────────────────────

    @Test
    void tailLines_fewerLinesThanMax() {
        String text = "line1\nline2\nline3";
        assertEquals(text, TerminalTool.tailLines(text, 5));
    }

    @Test
    void tailLines_exactMatch() {
        String text = "line1\nline2\nline3";
        assertEquals(text, TerminalTool.tailLines(text, 3));
    }

    @Test
    void tailLines_truncatesOlderLines() {
        assertEquals("line4\nline5", TerminalTool.tailLines("line1\nline2\nline3\nline4\nline5", 2));
    }

    @Test
    void tailLines_singleLine() {
        assertEquals("only line", TerminalTool.tailLines("only line", 1));
    }

    @Test
    void tailLines_emptyTrailingLine() {
        // "a\nb\n" splits to ["a", "b", ""] — 3 elements, keep last 2 = "b" + ""
        assertEquals("b\n", TerminalTool.tailLines("a\nb\n", 2));
    }

    // ── truncateForTitle ────────────────────────────────────

    @Test
    void truncateForTitle_shortCommand() {
        assertEquals("npm run build", TerminalTool.truncateForTitle("npm run build"));
    }

    @Test
    void truncateForTitle_exactly40Chars() {
        String cmd = "a".repeat(40);
        assertEquals(cmd, TerminalTool.truncateForTitle(cmd));
    }

    @Test
    void truncateForTitle_longCommand() {
        String cmd = "a".repeat(50);
        assertEquals("a".repeat(37) + "...", TerminalTool.truncateForTitle(cmd));
    }

    // ── Nested edge-case groups ─────────────────────────────

    @Nested
    @DisplayName("tailLines — edge cases")
    class TailLinesEdgeCases {

        @Test
        @DisplayName("maxLines=0 delegates to truncateOutput (returns full short text)")
        void zeroMaxLines_returnsFullText() {
            String text = "line1\nline2\nline3";
            assertEquals(text, TerminalTool.tailLines(text, 0));
        }

        @Test
        @DisplayName("negative maxLines behaves like zero")
        void negativeMaxLines_returnsFullText() {
            String text = "a\nb\nc\nd";
            assertEquals(text, TerminalTool.tailLines(text, -1));
        }

        @Test
        @DisplayName("empty string with positive maxLines")
        void emptyString_positive() {
            assertEquals("", TerminalTool.tailLines("", 5));
        }

        @Test
        @DisplayName("empty string with zero maxLines")
        void emptyString_zero() {
            assertEquals("", TerminalTool.tailLines("", 0));
        }

        @Test
        @DisplayName("only-newlines string keeps last N split elements")
        void onlyNewlines_keepsLastN() {
            // "\n\n\n" splits into ["", "", "", ""] — 4 elements; last 2 joined = "\n"
            assertEquals("\n", TerminalTool.tailLines("\n\n\n", 2));
        }

        @Test
        @DisplayName("maxLines=1 returns only the last line")
        void maxLinesOne_returnsLastLine() {
            assertEquals("c", TerminalTool.tailLines("a\nb\nc", 1));
        }

        @Test
        @DisplayName("trailing newline with maxLines=1 returns empty last element")
        void trailingNewline_maxLinesOne() {
            // "x\ny\n" → ["x","y",""] — last element is ""
            assertEquals("", TerminalTool.tailLines("x\ny\n", 1));
        }

        @Test
        @DisplayName("very large maxLines returns full text unchanged")
        void veryLargeMaxLines() {
            String text = "a\nb";
            assertEquals(text, TerminalTool.tailLines(text, Integer.MAX_VALUE));
        }
    }

    @Nested
    @DisplayName("resolveInputEscapes — edge cases")
    class ResolveInputEscapesEdgeCases {

        @Test
        @DisplayName("unrecognized brace sequence is preserved")
        void unknownBraceSequence_unchanged() {
            assertEquals("{hello}", TerminalTool.resolveInputEscapes("{hello}"));
        }

        @Test
        @DisplayName("replacement is case-sensitive")
        void caseSensitive_upperNotRecognized() {
            assertEquals("{ENTER}", TerminalTool.resolveInputEscapes("{ENTER}"));
            assertEquals("{Tab}", TerminalTool.resolveInputEscapes("{Tab}"));
            assertEquals("{Ctrl-C}", TerminalTool.resolveInputEscapes("{Ctrl-C}"));
        }

        @Test
        @DisplayName("three different escape types combined")
        void multipleDifferentEscapes() {
            assertEquals("\u0003\r\t",
                TerminalTool.resolveInputEscapes("{ctrl-c}{enter}{tab}"));
        }

        @Test
        @DisplayName("partial opening brace at end of string")
        void partialBrace_unchanged() {
            assertEquals("{ent", TerminalTool.resolveInputEscapes("{ent"));
        }

        @Test
        @DisplayName("same escape repeated three times")
        void repeatedSameEscape() {
            assertEquals("\r\r\r",
                TerminalTool.resolveInputEscapes("{enter}{enter}{enter}"));
        }

        @Test
        @DisplayName("escape embedded between text fragments")
        void escapeInMiddle() {
            assertEquals("before\tafter",
                TerminalTool.resolveInputEscapes("before{tab}after"));
        }

        @Test
        @DisplayName("all four control-key escapes in sequence")
        void allControlKeys() {
            assertEquals("\u0003\u0004\u001A\u001B",
                TerminalTool.resolveInputEscapes("{ctrl-c}{ctrl-d}{ctrl-z}{escape}"));
        }

        @Test
        @DisplayName("all four arrow-key escapes in sequence")
        void allArrowKeys() {
            assertEquals("\u001B[A\u001B[B\u001B[D\u001B[C",
                TerminalTool.resolveInputEscapes("{up}{down}{left}{right}"));
        }

        @Test
        @DisplayName("backslash-n and brace escapes mixed in one string")
        void backslashAndBraceMixed() {
            assertEquals("hello\n\rworld\t",
                TerminalTool.resolveInputEscapes("hello\\n{enter}world\\t"));
        }

        @Test
        @DisplayName("backslash followed by letter other than n or t is preserved")
        void literalBackslash_notNorT() {
            assertEquals("\\r", TerminalTool.resolveInputEscapes("\\r"));
            assertEquals("\\0", TerminalTool.resolveInputEscapes("\\0"));
        }
    }

    @Nested
    @DisplayName("describeInput — edge cases")
    class DescribeInputEdgeCases {

        @Test
        @DisplayName("both raw and resolved empty — plain format")
        void emptyStrings() {
            assertEquals("''", TerminalTool.describeInput("", ""));
        }

        @Test
        @DisplayName("brace without recognized escape triggers char-count format")
        void nonEscapeBrace_showsCharCount() {
            assertEquals("'{hello}' (7 chars)",
                TerminalTool.describeInput("{hello}", "{hello}"));
        }

        @Test
        @DisplayName("backslash without n/t triggers char-count format")
        void backslashOther_showsCharCount() {
            // Java "a\\rb" is the 4-char string a\rb — contains \, so char-count format
            assertEquals("'a\\rb' (3 chars)",
                TerminalTool.describeInput("a\\rb", "arb"));
        }

        @Test
        @DisplayName("both brace and backslash in same raw string")
        void braceAndBackslash() {
            assertEquals("'{enter}\\n' (2 chars)",
                TerminalTool.describeInput("{enter}\\n", "\r\n"));
        }

        @Test
        @DisplayName("whitespace only, no special chars — plain format")
        void whitespaceOnly_plainFormat() {
            assertEquals("'   '", TerminalTool.describeInput("   ", "   "));
        }

        @Test
        @DisplayName("resolved much shorter than raw (control sequence)")
        void resolvedMuchShorter() {
            assertEquals("'{ctrl-c}' (1 chars)",
                TerminalTool.describeInput("{ctrl-c}", "\u0003"));
        }

        @Test
        @DisplayName("raw and resolved identical, no special chars")
        void identicalRawAndResolved() {
            assertEquals("'ls -la'", TerminalTool.describeInput("ls -la", "ls -la"));
        }
    }

    @Nested
    @DisplayName("truncateForTitle — edge cases")
    class TruncateForTitleEdgeCases {

        @Test
        @DisplayName("empty string stays empty")
        void emptyString() {
            assertEquals("", TerminalTool.truncateForTitle(""));
        }

        @Test
        @DisplayName("41 chars is truncated (boundary + 1)")
        void exactly41_truncated() {
            String cmd = "a".repeat(41);
            assertEquals("a".repeat(37) + "...", TerminalTool.truncateForTitle(cmd));
        }

        @Test
        @DisplayName("39 chars is not truncated")
        void exactly39_unchanged() {
            String cmd = "a".repeat(39);
            assertEquals(cmd, TerminalTool.truncateForTitle(cmd));
        }

        @Test
        @DisplayName("single character is not truncated")
        void singleChar() {
            assertEquals("x", TerminalTool.truncateForTitle("x"));
        }

        @Test
        @DisplayName("truncated result is always exactly 40 characters")
        void truncatedResult_alwaysLength40() {
            String result = TerminalTool.truncateForTitle("a".repeat(100));
            assertEquals(40, result.length());
            assertTrue(result.endsWith("..."));
        }
    }

    /**
     * Serves a scripted sequence of buffer texts so the polling loop can be tested without a real terminal.
     */
    private static final class TextSequenceTool extends TerminalTool {
        private final java.util.ArrayDeque<String> texts;
        private final String last;
        private int reads;

        private TextSequenceTool(Project project, String... texts) {
            super(project);
            this.texts = new java.util.ArrayDeque<>(List.of(texts));
            this.last = texts[texts.length - 1];
        }

        private CharSequence await(long timeoutMs) {
            return awaitTerminalOutput(new Object(), timeoutMs);
        }

        private String waitFor(@org.jetbrains.annotations.Nullable java.util.regex.Pattern pattern, int seconds) {
            return waitForWidget(new Object(), pattern, null, seconds).note();
        }

        private WaitResult waitForResult(
            @org.jetbrains.annotations.Nullable java.util.regex.Pattern pattern, int seconds
        ) {
            return waitForWidget(new Object(), pattern, null, seconds);
        }

        private int reads() {
            return reads;
        }

        @Override
        protected @org.jetbrains.annotations.Nullable CharSequence readWidgetText(@NotNull Object widget) {
            reads++;
            String next = texts.poll();
            return next != null ? next : last;
        }

        @Override
        public @NotNull String id() {
            return "test_sequence";
        }

        @Override
        public @NotNull String displayName() {
            return "Test Sequence";
        }

        @Override
        public @NotNull String description() {
            return "Test terminal tool";
        }

        @Override
        public @NotNull Kind kind() {
            return Kind.EXECUTE;
        }

        @Override
        public @NotNull JsonObject inputSchema() {
            return new JsonObject();
        }

        @Override
        public @NotNull String execute(@NotNull JsonObject args) {
            return "unused";
        }
    }

    private static final class TestTerminalTool extends TerminalTool {
        private final Object reusableWidget;
        private final Content content;
        private final FakeTerminalManager manager = new FakeTerminalManager();

        private TestTerminalTool(
            Project project,
            Object reusableWidget,
            Content content
        ) {
            super(project);
            this.reusableWidget = reusableWidget;
            this.content = content;
        }

        private TerminalWidgetResult open(
            String terminalId,
            String tabName,
            boolean newTab
        ) throws Exception {
            return getOrCreateTerminalWidget(
                "session-a", FakeTerminalManager.class, manager,
                terminalId, tabName, newTab, null, "echo test");
        }

        private Object createdWidget() {
            return manager.widget;
        }

        private Boolean deferredStart() {
            return manager.deferredStart;
        }

        private Object lookupWidget(Class<?> managerClass, Content target) {
            return super.findTerminalWidgetByContent(managerClass, target);
        }

        private String ownedTerminalSummary() {
            StringBuilder result = new StringBuilder();
            appendOwnedTerminalTabs(result);
            return result.toString();
        }

        @Override
        protected Object findTerminalWidgetByContent(
            @NotNull Class<?> managerClass,
            @NotNull Content ignored
        ) {
            return reusableWidget;
        }

        @Override
        protected Content findTerminalContentForWidget(
            @NotNull Class<?> managerClass,
            @NotNull Object widget
        ) {
            return content;
        }

        @Override
        public @NotNull String id() {
            return "test_terminal";
        }

        @Override
        public @NotNull String displayName() {
            return "Test Terminal";
        }

        @Override
        public @NotNull String description() {
            return "Test terminal tool";
        }

        @Override
        public @NotNull Kind kind() {
            return Kind.EXECUTE;
        }

        @Override
        public @NotNull JsonObject inputSchema() {
            return new JsonObject();
        }

        @Override
        public @NotNull String execute(@NotNull JsonObject args) {
            return "unused";
        }
    }

    public static final class FakeTerminalManager {
        private final Object widget = new Object();
        private Boolean deferredStart;

        public Object createNewSession(
            String basePath,
            String title,
            List<String> shellCommand,
            boolean requestFocus,
            boolean deferSessionStartUntilUiShown
        ) {
            deferredStart = deferSessionStartUntilUiShown;
            return widget;
        }
    }

    public static final class FakeWidgetLookupManager {
        private static Object widget;
        private static Content content;

        public static Object findWidgetByContent(Content target) {
            content = target;
            return widget;
        }
    }
}
