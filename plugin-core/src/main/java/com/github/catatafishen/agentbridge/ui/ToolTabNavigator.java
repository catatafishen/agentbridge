package com.github.catatafishen.agentbridge.ui;

import com.github.catatafishen.agentbridge.psi.DetachedCall;
import com.github.catatafishen.agentbridge.psi.DetachedUi;
import com.github.catatafishen.agentbridge.psi.ToolWindowFollowPolicy;
import com.github.catatafishen.agentbridge.psi.tools.RunPanelExecutor;
import com.github.catatafishen.agentbridge.services.AgentTabTracker;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowId;
import com.intellij.openapi.wm.ToolWindowManager;
import com.intellij.ui.content.Content;
import com.intellij.ui.content.ContentManager;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Finds the Terminal or Run tab a tool used and brings it into view. All methods must run on the EDT.
 */
public final class ToolTabNavigator {

    public static final String TERMINAL_TOOL_WINDOW_ID = "Terminal";

    private ToolTabNavigator() {
    }

    /**
     * A tab found for a {@link ToolTabTarget}, with the tool window it lives in.
     */
    public record FoundTab(@NotNull String toolWindowId, @NotNull Content content) {
    }

    public static @NotNull String toolWindowId(@NotNull ToolTabTarget target) {
        return switch (target) {
            case ToolTabTarget.Terminal ignored -> TERMINAL_TOOL_WINDOW_ID;
            case ToolTabTarget.RunTab ignored -> ToolWindowId.RUN;
        };
    }

    /**
     * The open tab for {@code target}, or {@code null} once it has been closed.
     */
    public static @Nullable FoundTab find(@NotNull Project project, @NotNull ToolTabTarget target) {
        ApplicationManager.getApplication().assertIsDispatchThread();
        Content content = switch (target) {
            case ToolTabTarget.Terminal terminal -> findTerminal(project, terminal);
            case ToolTabTarget.RunTab run -> findRunTab(project, run);
        };
        return content == null ? null : new FoundTab(toolWindowId(target), content);
    }

    /**
     * Selects {@code content} in its tool window and shows or activates the window, as {@code action} says.
     * Does nothing when the tab is no longer in the window.
     */
    public static void reveal(
        @NotNull Project project,
        @NotNull String toolWindowId,
        @NotNull Content content,
        @NotNull ToolWindowFollowPolicy.Action action
    ) {
        ApplicationManager.getApplication().assertIsDispatchThread();
        if (action == ToolWindowFollowPolicy.Action.NONE) return;
        ToolWindow toolWindow = ToolWindowManager.getInstance(project).getToolWindow(toolWindowId);
        if (toolWindow == null) return;
        ContentManager contentManager = toolWindow.getContentManager();
        if (contentManager.getIndexOfContent(content) < 0) return;

        boolean focus = action == ToolWindowFollowPolicy.Action.ACTIVATE;
        DetachedCall.accept(project, contentManager::setSelectedContent, content, focus);
        DetachedUi.showToolWindow(project, toolWindow, focus);
    }

    public static void reveal(
        @NotNull Project project,
        @NotNull FoundTab tab,
        @NotNull ToolWindowFollowPolicy.Action action
    ) {
        reveal(project, tab.toolWindowId(), tab.content(), action);
    }

    /**
     * The tracked agent terminal first, because display names repeat; then, for a terminal the tracker no
     * longer knows (e.g. its owning session ended), any Terminal tab with the requested name.
     */
    private static @Nullable Content findTerminal(@NotNull Project project, @NotNull ToolTabTarget.Terminal target) {
        if (target.terminalId() == null && target.tabName() == null) return null;
        AgentTabTracker.AgentTerminal tracked = AgentTabTracker.getInstance(project)
            .findTerminalOfAnyOwner(target.terminalId(), target.tabName());
        if (tracked != null) return tracked.content();
        if (target.tabName() == null) return null;

        ToolWindow toolWindow = ToolWindowManager.getInstance(project).getToolWindow(TERMINAL_TOOL_WINDOW_ID);
        if (toolWindow == null) return null;
        Content match = null;
        for (Content content : toolWindow.getContentManager().getContents()) {
            if (AgentTabTracker.terminalTabNameMatches(target.tabName(), content.getDisplayName())) {
                match = content;
            }
        }
        return match;
    }

    /**
     * The tab carrying the run's ID. Otherwise the most recent tab with the run's title, which is right unless the
     * title was used again since; when the run has an ID, tabs tagged with another run's ID are skipped, so a
     * closed run never resolves to a later run of the same command.
     */
    private static @Nullable Content findRunTab(@NotNull Project project, @NotNull ToolTabTarget.RunTab target) {
        ToolWindow toolWindow = ToolWindowManager.getInstance(project).getToolWindow(ToolWindowId.RUN);
        if (toolWindow == null) return null;
        return pickRunTab(toolWindow.getContentManager().getContents(), target);
    }

    static @Nullable Content pickRunTab(@NotNull Content[] contents, @NotNull ToolTabTarget.RunTab target) {
        String runId = target.runId();
        Content match = null;
        for (Content content : contents) {
            String tabRunId = content.getUserData(RunPanelExecutor.RUN_ID_KEY);
            if (runId != null && runId.equals(tabRunId)) return content;
            boolean otherRun = runId != null && tabRunId != null;
            if (!otherRun && target.tabName().equals(content.getDisplayName())) {
                match = content;
            }
        }
        return match;
    }
}
