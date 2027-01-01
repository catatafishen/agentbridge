package com.github.catatafishen.agentbridge.psi.tools.terminal;

import com.github.catatafishen.agentbridge.psi.DetachedCall;
import com.github.catatafishen.agentbridge.psi.EdtUtil;
import com.github.catatafishen.agentbridge.services.AgentTabTracker;
import com.google.gson.JsonObject;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.wm.ToolWindowManager;
import com.intellij.ui.content.ContentManager;
import org.jetbrains.annotations.NotNull;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Closes an integrated terminal owned by the current MCP session.
 */
public final class CloseTerminalTool extends TerminalTool {

    private static final String CLOSE_FAILED_PREFIX = "Error: Failed to close terminal: ";

    public CloseTerminalTool(Project project) {
        super(project);
    }

    @Override
    public @NotNull String id() {
        return "close_terminal";
    }

    @Override
    public @NotNull String displayName() {
        return "Close Terminal";
    }

    @Override
    public @NotNull String description() {
        return "Close a terminal owned by this MCP session when it is no longer needed. "
            + "Use terminal_id (preferred) or the owner-scoped tab_name fallback. "
            + "Other agents' terminals and user-created terminal tabs cannot be closed.";
    }

    @Override
    public @NotNull Kind kind() {
        return Kind.EXECUTE;
    }

    @Override
    public boolean isDestructive() {
        return true;
    }

    @Override
    public @NotNull String permissionTemplate() {
        return "Close owned terminal: {terminal_id} {tab_name}";
    }

    @Override
    public @NotNull JsonObject inputSchema() {
        return schema(
            Param.optional(JSON_TERMINAL_ID, TYPE_STRING,
                "Stable ID returned by run_in_terminal (preferred)"),
            Param.optional(JSON_TAB_NAME, TYPE_STRING,
                "Owner-scoped terminal tab name (compatibility fallback)")
        );
    }

    @Override
    public @NotNull String execute(@NotNull JsonObject args) throws Exception {
        String terminalId = optionalSelector(args, JSON_TERMINAL_ID);
        String tabName = optionalSelector(args, JSON_TAB_NAME);
        if (terminalId == null && tabName == null) {
            return "Error: Provide terminal_id from run_in_terminal/list_terminals "
                + "or an owner-scoped tab_name.";
        }

        String ownerId = currentOwnerId();
        CompletableFuture<String> resultFuture = new CompletableFuture<>();
        EdtUtil.invokeLater(() ->
            closeTerminal(ownerId, terminalId, tabName, resultFuture));
        return awaitCloseResult(resultFuture, 10, TimeUnit.SECONDS);
    }

    static @NotNull String awaitCloseResult(
        @NotNull CompletableFuture<String> resultFuture,
        long timeout,
        @NotNull TimeUnit unit
    ) {
        try {
            return resultFuture.get(timeout, unit);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "Error: Terminal close interrupted.";
        } catch (TimeoutException e) {
            return "Error: Terminal close timed out after " + unit.toMillis(timeout) / 1000
                + "s waiting for the IDE; it may still complete (the IDE may be showing a confirmation dialog "
                + "for a running process). Call list_terminals to check whether it is gone, "
                + "or stop the process with write_terminal_input '{ctrl-c}' and retry.";
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            LOG.warn("Terminal close failed", cause);
            return CLOSE_FAILED_PREFIX + failureDetail(cause);
        } catch (Exception e) {
            LOG.warn("Terminal close failed", e);
            return CLOSE_FAILED_PREFIX + failureDetail(e);
        }
    }

    private static @NotNull String failureDetail(@NotNull Throwable failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank()
            ? failure.getClass().getSimpleName()
            : message;
    }

    /**
     * Says why a close can fail and what to do about it. The IDE refuses to remove a tab that is still running a
     * process (it would ask the user to confirm), so the usual cause is a command that has not finished. The tab
     * then keeps counting against the per-session terminal limit, which blocks opening new ones.
     */
    private @NotNull String closeFailureMessage(
        @NotNull AgentTabTracker.AgentTerminal terminal,
        boolean terminalWindowMissing
    ) {
        String base = "Error: Failed to close terminal '" + terminal.displayName()
            + "' [terminal_id=" + terminal.terminalId() + "].";
        if (terminalWindowMissing) {
            return base + " The Terminal tool window is not available.";
        }
        return base + closeHint(isCommandRunning(terminal));
    }

    static @NotNull String closeHint(boolean commandRunning) {
        String cause = commandRunning
            ? " A command is still running in it."
            : " The IDE refused to remove the tab, most likely because a process is still running in it.";
        return cause + " Stop it with write_terminal_input input '{ctrl-c}' (twice if needed), "
            + "then call close_terminal again.";
    }

    private boolean isCommandRunning(@NotNull AgentTabTracker.AgentTerminal terminal) {
        try {
            Object widget = findTerminalWidgetByContent(
                Class.forName(TERMINAL_MANAGER_CLASS), terminal.content());
            if (widget == null) return false;
            Object running = Class.forName(TERMINAL_WIDGET_CLASS)
                .getMethod("isCommandRunning").invoke(widget);
            return Boolean.TRUE.equals(running);
        } catch (Exception e) {
            return false;
        }
    }

    private void closeTerminal(
        String ownerId,
        String terminalId,
        String tabName,
        CompletableFuture<String> resultFuture
    ) {
        try {
            AgentTabTracker.AgentTerminal terminal =
                resolveOwnedTerminal(ownerId, terminalId, tabName);
            if (terminal == null) {
                resultFuture.complete(
                    "Error: No terminal owned by this MCP session matches "
                        + selectorDescription(terminalId, tabName)
                        + ". Use list_terminals to see this session's terminals.");
                return;
            }

            var toolWindow = ToolWindowManager.getInstance(project)
                .getToolWindow(TERMINAL_TOOL_WINDOW_ID);
            ContentManager manager = toolWindow != null ? toolWindow.getContentManagerIfCreated() : null;
            if (manager == null) {
                resultFuture.complete(closeFailureMessage(terminal, true));
                return;
            }
            DetachedCall.call(project, manager::removeContent, terminal.content(), true)
                .thenApply(removed -> closeResult(ownerId, terminal, Boolean.TRUE.equals(removed)))
                .whenComplete((result, failure) -> resultFuture.complete(failure == null
                    ? result
                    : CLOSE_FAILED_PREFIX + failureDetail(DetachedCall.cause(failure))));
        } catch (Exception e) {
            LOG.warn("Failed to close terminal " + selectorDescription(terminalId, tabName), e);
            resultFuture.complete(CLOSE_FAILED_PREFIX + failureDetail(e));
        }
    }

    private @NotNull String closeResult(
        @NotNull String ownerId, @NotNull AgentTabTracker.AgentTerminal terminal, boolean removed) {
        if (!removed) return closeFailureMessage(terminal, false);
        AgentTabTracker.getInstance(project).untrackTerminal(ownerId, terminal.terminalId());
        TerminalCommandMarks.forget(terminal.terminalId());
        return "Closed AgentBridge terminal '" + terminal.displayName()
            + "' [terminal_id=" + terminal.terminalId() + "].";
    }
}
