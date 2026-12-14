package com.github.catatafishen.agentbridge.ui;

import com.github.catatafishen.agentbridge.psi.tools.RunPanelExecutor;
import com.intellij.ui.content.Content;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Tests for {@link ToolTabNavigator#pickRunTab}: which Run tab a run_command chip links to when titles repeat.
 */
class ToolTabNavigatorRunTabTest {

    private static Content tab(String displayName, @Nullable String runId) {
        Content content = mock(Content.class);
        when(content.getDisplayName()).thenReturn(displayName);
        when(content.getUserData(RunPanelExecutor.RUN_ID_KEY)).thenReturn(runId);
        return content;
    }

    @Test
    @DisplayName("the tab carrying the run's ID wins over a later tab with the same title")
    void runIdWinsOverRepeatedTitle() {
        Content first = tab("Command: ls", "aaaa1111");
        Content second = tab("Command: ls", "bbbb2222");

        assertSame(first, ToolTabNavigator.pickRunTab(
            new Content[]{first, second}, new ToolTabTarget.RunTab("aaaa1111", "Command: ls")));
    }

    @Test
    @DisplayName("a closed run does not resolve to a later run of the same command")
    void closedRunDoesNotJumpToAnotherRun() {
        Content later = tab("Command: ls", "bbbb2222");

        assertNull(ToolTabNavigator.pickRunTab(
            new Content[]{later}, new ToolTabTarget.RunTab("aaaa1111", "Command: ls")));
    }

    @Test
    @DisplayName("a run whose tab was never tagged falls back to the most recent untagged tab with its title")
    void untaggedTabMatchesByTitle() {
        Content older = tab("Command: ls", null);
        Content newer = tab("Command: ls", null);
        Content otherRun = tab("Command: ls", "bbbb2222");

        assertSame(newer, ToolTabNavigator.pickRunTab(
            new Content[]{older, newer, otherRun}, new ToolTabTarget.RunTab("aaaa1111", "Command: ls")));
    }

    @Test
    @DisplayName("without a run ID the most recent tab with the title matches, tagged or not")
    void noRunIdMatchesLatestTitle() {
        Content older = tab("Unit tests", "aaaa1111");
        Content newer = tab("Unit tests", "bbbb2222");

        assertSame(newer, ToolTabNavigator.pickRunTab(
            new Content[]{older, newer}, new ToolTabTarget.RunTab(null, "Unit tests")));
    }

    @Test
    @DisplayName("no tab with the title means no match")
    void noMatchingTitle() {
        assertNull(ToolTabNavigator.pickRunTab(
            new Content[]{tab("Other", null)}, new ToolTabTarget.RunTab(null, "Unit tests")));
    }
}
