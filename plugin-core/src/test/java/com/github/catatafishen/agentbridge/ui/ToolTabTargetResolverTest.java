package com.github.catatafishen.agentbridge.ui;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Tests for {@link ToolTabTargetResolver}: which Terminal or Run tab a tool chip's popup links to.
 */
class ToolTabTargetResolverTest {

    private static final String RUN_IN_TERMINAL_RESULT = """
        Command sent to new terminal 'Agent: npm test'.
        terminal_id: 3f2c9a7e-1b2d-4c5e-8f90-123456789abc
        command: npm test""";

    @Test
    @DisplayName("run_in_terminal without selectors takes the terminal_id from its result")
    void terminalIdFromResult() {
        assertEquals(
            new ToolTabTarget.Terminal("3f2c9a7e-1b2d-4c5e-8f90-123456789abc", null),
            ToolTabTargetResolver.resolve("run_in_terminal", "{\"command\":\"npm test\"}", RUN_IN_TERMINAL_RESULT));
    }

    @Test
    @DisplayName("a terminal_id argument takes precedence over the one in the result")
    void argumentTerminalIdWins() {
        assertEquals(
            new ToolTabTarget.Terminal("from-args", null),
            ToolTabTargetResolver.resolve("run_in_terminal", "{\"terminal_id\":\"from-args\"}", RUN_IN_TERMINAL_RESULT));
    }

    @ParameterizedTest
    @ValueSource(strings = {"run_in_terminal", "read_terminal_output", "write_terminal_input"})
    @DisplayName("terminal tools keep the tab_name selector")
    void terminalToolsKeepTabName(String toolId) {
        assertEquals(
            new ToolTabTarget.Terminal(null, "server"),
            ToolTabTargetResolver.resolve(toolId, "{\"tab_name\":\"server\"}", null));
    }

    @Test
    @DisplayName("a terminal tool with nothing identifying the terminal has no target")
    void terminalWithoutSelectors() {
        assertNull(ToolTabTargetResolver.resolve("read_terminal_output", "{\"max_lines\":20}", "some output"));
    }

    @Test
    @DisplayName("blank selectors count as absent")
    void blankSelectorsAreAbsent() {
        assertNull(ToolTabTargetResolver.resolve("write_terminal_input", "{\"terminal_id\":\" \",\"tab_name\":\"\"}", null));
    }

    @Test
    @DisplayName("run_command targets the Run tab named by its title")
    void runCommandWithTitle() {
        assertEquals(
            new ToolTabTarget.RunTab(null, "Unit tests"),
            ToolTabTargetResolver.resolve("run_command", "{\"command\":\"gradle test\",\"title\":\"Unit tests\"}", null));
    }

    @Test
    @DisplayName("run_command takes the run_id from the last line of its result")
    void runCommandRunIdFromResult() {
        String result = "Command succeeded [bash]\n\nBUILD SUCCESSFUL\n\nrun_id: 1a2b3c4d";
        assertEquals(
            new ToolTabTarget.RunTab("1a2b3c4d", "Unit tests"),
            ToolTabTargetResolver.resolve("run_command", "{\"command\":\"gradle test\",\"title\":\"Unit tests\"}", result));
    }

    @Test
    @DisplayName("a run_id line printed by the command itself does not override the tool's own")
    void commandOutputCannotSpoofRunId() {
        String result = "Command succeeded [bash]\n\nrun_id: spoofed\n\nrun_id: 1a2b3c4d";
        assertEquals(
            new ToolTabTarget.RunTab("1a2b3c4d", "Command: cat ids.txt"),
            ToolTabTargetResolver.resolve("run_command", "{\"command\":\"cat ids.txt\"}", result));
    }

    @Test
    @DisplayName("run_command without a title targets the tab named after the command")
    void runCommandWithoutTitle() {
        assertEquals(
            new ToolTabTarget.RunTab(null, "Command: gradle test"),
            ToolTabTargetResolver.resolve("run_command", "{\"command\":\"gradle test\"}", null));
    }

    @Test
    @DisplayName("run_command with a blank title targets the tab named after the shortened command")
    void runCommandBlankTitleLongCommand() {
        String command = "echo 0123456789012345678901234567890123456789";
        assertEquals(
            new ToolTabTarget.RunTab(null, "Command: " + command.substring(0, 37) + "..."),
            ToolTabTargetResolver.resolve("run_command",
                "{\"command\":\"" + command + "\",\"title\":\" \"}", null));
    }

    @Test
    @DisplayName("run_command without a command has no target")
    void runCommandWithoutCommand() {
        assertNull(ToolTabTargetResolver.resolve("run_command", "{\"title\":\"x\"}", null));
    }

    @Test
    @DisplayName("read_run_output targets the Run tab it read")
    void readRunOutput() {
        assertEquals(
            new ToolTabTarget.RunTab(null, "Unit tests"),
            ToolTabTargetResolver.resolve("read_run_output", "{\"tab_name\":\"Unit tests\"}", null));
    }

    @Test
    @DisplayName("other tools have no target")
    void otherTools() {
        assertNull(ToolTabTargetResolver.resolve("read_file", "{\"path\":\"a.txt\",\"tab_name\":\"x\"}", null));
        assertNull(ToolTabTargetResolver.resolve(null, "{\"tab_name\":\"x\"}", null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "not json", "[1,2]"})
    @DisplayName("unparseable arguments fall back to the result for terminals")
    void unparseableArguments(String arguments) {
        assertEquals(
            new ToolTabTarget.Terminal("3f2c9a7e-1b2d-4c5e-8f90-123456789abc", null),
            ToolTabTargetResolver.resolve("run_in_terminal", arguments, RUN_IN_TERMINAL_RESULT));
        assertNull(ToolTabTargetResolver.resolve("run_command", arguments, null));
    }
}
