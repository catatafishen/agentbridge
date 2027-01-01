package com.github.catatafishen.agentbridge.psi.tools;

import com.github.catatafishen.agentbridge.psi.DetachedCall;
import com.github.catatafishen.agentbridge.psi.DetachedUi;
import com.github.catatafishen.agentbridge.psi.EdtUtil;
import com.github.catatafishen.agentbridge.psi.ToolLayerSettings;
import com.github.catatafishen.agentbridge.psi.ToolWindowFollowPolicy;
import com.github.catatafishen.agentbridge.services.AgentTabTracker;
import com.intellij.execution.RunContentExecutor;
import com.intellij.execution.configurations.GeneralCommandLine;
import com.intellij.execution.process.BaseProcessHandler;
import com.intellij.execution.process.OSProcessHandler;
import com.intellij.execution.process.ProcessEvent;
import com.intellij.execution.process.ProcessHandler;
import com.intellij.execution.process.ProcessListener;
import com.intellij.execution.ui.RunContentDescriptor;
import com.intellij.execution.ui.RunContentManager;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Key;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowId;
import com.intellij.openapi.wm.ToolWindowManager;
import com.intellij.ui.content.Content;
import com.intellij.util.concurrency.AppExecutorUtil;
import org.jetbrains.annotations.NotNull;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Shared utility for running processes in the IDE Run panel with output capture and timeout.
 *
 * <p>Used by {@link Tool} subclasses (via {@code executeInRunPanel}) and by
 * {@link com.github.catatafishen.agentbridge.services.hooks.HookExecutor} when
 * {@code showInRunPanel: true} is configured on a hook entry.
 *
 * <p>The chat-focus heuristic (don't steal keyboard focus when the chat window is active)
 * is applied consistently in both callers because the check is performed inside
 * {@link EdtUtil#invokeLater}, at the moment the Run panel tab is actually created.
 * The user can also turn raising the Run window off altogether
 * ({@link ToolLayerSettings#getRaiseRunWindow()}).
 */
public final class RunPanelExecutor {

    private static final Logger LOG = Logger.getInstance(RunPanelExecutor.class);

    /**
     * Grace period after OS process exit before force-completing the exit future.
     * Gives reader threads time to drain remaining buffered output before we
     * bypass the normal {@code processTerminated} path.
     */
    static final long READER_GRACE_PERIOD_MS = 2000;

    private RunPanelExecutor() {
    }

    /**
     * Marks the Run tab {@link Content} of one {@link #execute} call with its {@link RunResult#runId()}. Tab
     * display names repeat (the same command run twice), so this is how the tab is found again later.
     */
    public static final Key<String> RUN_ID_KEY = Key.create("agentbridge.runId");

    /**
     * Result of a process run via the IDE Run panel.
     *
     * @param exitCode exit code of the process, or {@code -1} on timeout
     * @param output   combined stdout/stderr text collected by the process listener
     * @param timedOut {@code true} if the process was killed due to the timeout
     * @param runId    the ID stored under {@link #RUN_ID_KEY} on the run's tab
     */
    public record RunResult(int exitCode, String output, boolean timedOut, @NotNull String runId) {
    }

    /**
     * Show an already-created {@link Process} in the IDE Run panel, collect its output,
     * and block until it exits or the timeout elapses.
     *
     * <p>The caller is responsible for writing stdin to {@code process.getOutputStream()}
     * (typically in a separate thread before calling this method) because
     * {@link OSProcessHandler} does not provide direct stdin injection.
     *
     * @param project     project context for the Run panel
     * @param process     the already-started process (stdin may still be open)
     * @param commandLine human-readable command line string shown in the Run panel header
     * @param title       tab title in the Run tool window
     * @param timeoutSec  maximum seconds to wait before force-killing the process
     * @return a {@link RunResult} describing the outcome
     * @throws Exception if the process handler cannot be set up (not thrown for non-zero exits)
     */
    @SuppressWarnings("java:S112")
    public static @NotNull RunResult execute(@NotNull Project project,
                                             @NotNull Process process,
                                             @NotNull String commandLine,
                                             @NotNull String title,
                                             int timeoutSec) throws Exception {
        CompletableFuture<Integer> exitFuture = new CompletableFuture<>();
        // StringBuffer is used instead of StringBuilder because OSProcessHandler drives
        // separate reader threads for stdout and stderr, so onTextAvailable can be called
        // concurrently from two threads. StringBuilder is not thread-safe and concurrent
        // appends can corrupt its internal buffer, causing ArrayIndexOutOfBoundsException.
        StringBuffer output = new StringBuffer();

        OSProcessHandler processHandler = new OSProcessHandler(process, commandLine);
        processHandler.addProcessListener(new ProcessListener() {
            @Override
            public void onTextAvailable(@NotNull ProcessEvent event, @NotNull Key outputType) {
                output.append(event.getText());
            }

            @Override
            public void processTerminated(@NotNull ProcessEvent event) {
                exitFuture.complete(event.getExitCode());
            }
        });

        // Fallback: detect process exit via Process.onExit() in case processTerminated
        // never fires. This happens when reader threads are stuck (e.g. a child process
        // inherited stdout/stderr and holds the pipe open after the main process exits).
        // OSProcessHandler only fires processTerminated after ALL reader threads finish,
        // which requires EOF on both stdout and stderr. A stuck reader prevents this.
        scheduleProcessExitFallback(process, exitFuture);

        String runId = newRunId();
        EdtUtil.invokeLater(() -> {
            try {
                // Evaluate the setting and chat-active state here on the EDT, not before invokeLater,
                // to avoid a stale capture: RunContentExecutor.run() is the actual UI operation,
                // and the user's focus or the setting may have changed between the check and this point.
                // Reading inside the try also means a failed lookup still reaches startNotify() below.
                //
                // RunContentExecutor exposes TWO independent flags, both defaulting to true:
                //   - withActivateToolWindow → setActivateToolWindowWhenAdded (window activation)
                //   - withFocusToolWindow    → setAutoFocusContent           (tab content focus)
                // Even with activateToolWindow=false, setAutoFocusContent(true) still steals
                // keyboard focus into the new console tab when it is added to an already-visible
                // Run window. Both must be gated together to keep focus on the chat prompt.
                // While the chat has focus the window is instead only shown, which moves no focus.
                ToolWindowFollowPolicy.Action action = ToolWindowFollowPolicy.decide(
                    project, ToolLayerSettings.getInstance(project).getRaiseRunWindow());
                boolean activate = action == ToolWindowFollowPolicy.Action.ACTIVATE;
                RunContentExecutor executor = new RunContentExecutor(project, processHandler)
                    .withTitle(title)
                    .withActivateToolWindow(activate)
                    .withFocusToolWindow(activate);
                DetachedCall.run(project, executor::run)
                    .thenRun(() -> {
                        tagRunTab(project, processHandler, runId);
                        if (action == ToolWindowFollowPolicy.Action.SHOW) showRunWindow(project);
                    })
                    .whenComplete((done, failure) -> {
                        if (failure != null) startAfterFailure(processHandler, failure);
                    });
            } catch (Exception e) {
                startAfterFailure(processHandler, e);
            }
        });

        AgentTabTracker.getInstance(project).trackTab("Run", title);

        try {
            int exitCode = exitFuture.get(timeoutSec, TimeUnit.SECONDS);
            return new RunResult(exitCode, output.toString(), false, runId);
        } catch (TimeoutException e) {
            processHandler.destroyProcess();
            return new RunResult(-1, output.toString(), true, runId);
        } catch (InterruptedException e) {
            // The worker thread was interrupted — typically because the user pressed Stop
            // (PromptOrchestrator.stop → InFlightMcpToolRegistry.cancelInFlight). Kill the
            // child process so it does not outlive the cancelled tool call, restore the
            // interrupt flag, and propagate so the MCP layer returns a cancellation result.
            processHandler.destroyProcess();
            Thread.currentThread().interrupt();
            throw e;
        }
    }

    private static void showRunWindow(@NotNull Project project) {
        ToolWindow runWindow = ToolWindowManager.getInstance(project).getToolWindow(ToolWindowId.RUN);
        if (runWindow != null) DetachedUi.showToolWindow(project, runWindow, false);
    }

    /**
     * Starts the process without its Run tab. {@code RunContentExecutor.run()} may already have called
     * {@code startNotify()} before it failed (e.g. if the Run panel could not register the content descriptor).
     * Otherwise it is called here, so that the output listeners still receive events and the exit future completes.
     */
    private static void startAfterFailure(@NotNull ProcessHandler processHandler, @NotNull Throwable failure) {
        LOG.warn("Could not show a process in the Run tool window", failure);
        if (!processHandler.isStartNotified()) {
            processHandler.startNotify();
        }
    }

    /**
     * Convenience overload: create a process from a {@link GeneralCommandLine} and run it in the
     * IDE Run panel. Equivalent to calling
     * {@link #execute(Project, Process, String, String, int)} with
     * {@code cmd.createProcess()} and {@code cmd.getCommandLineString()}.
     *
     * <p>Use this overload when no stdin injection is needed. For hooks that pipe JSON into
     * stdin, create the process manually and use the other overload.
     *
     * @param project    project context for the Run panel
     * @param cmd        command to run
     * @param title      tab title in the Run tool window
     * @param timeoutSec maximum seconds to wait
     * @return a {@link RunResult} describing the outcome
     * @throws Exception if process creation or Run panel setup fails
     */
    @SuppressWarnings("java:S112")
    public static @NotNull RunResult execute(@NotNull Project project,
                                             @NotNull GeneralCommandLine cmd,
                                             @NotNull String title,
                                             int timeoutSec) throws Exception {
        return execute(project, cmd.createProcess(), cmd.getCommandLineString(), title, timeoutSec);
    }

    /**
     * A short ID, unique for practical purposes among the Run tabs of one IDE session.
     */
    static @NotNull String newRunId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    /**
     * Stores {@code runId} on the Run tab {@link RunContentExecutor} just created for {@code processHandler}.
     * Must run on the EDT, after {@link RunContentExecutor#run()}.
     */
    private static void tagRunTab(@NotNull Project project, @NotNull ProcessHandler processHandler,
                                  @NotNull String runId) {
        for (RunContentDescriptor descriptor : RunContentManager.getInstance(project).getAllDescriptors()) {
            if (descriptor.getProcessHandler() != processHandler) continue;
            Content content = descriptor.getAttachedContent();
            if (content != null) {
                content.putUserData(RUN_ID_KEY, runId);
                return;
            }
        }
        LOG.warn("No Run tab found for run " + runId + "; it can only be found by its title");
    }

    static void scheduleProcessExitFallback(Process process, CompletableFuture<Integer> exitFuture) {
        process.onExit().thenRunAsync(
            () -> {
                if (exitFuture.isDone()) return;
                if (exitFuture.complete(process.exitValue())) {
                    LOG.warn("processTerminated did not fire within " + READER_GRACE_PERIOD_MS
                        + "ms after process exit — completed via Process.onExit() fallback");
                }
            },
            CompletableFuture.delayedExecutor(READER_GRACE_PERIOD_MS, TimeUnit.MILLISECONDS,
                AppExecutorUtil.getAppScheduledExecutorService())
        );
    }

    /**
     * Like {@link #scheduleProcessExitFallback(Process, CompletableFuture)} but for any
     * {@link ProcessHandler}. Extracts the underlying {@link Process} from
     * {@link BaseProcessHandler} subclasses (which covers {@link OSProcessHandler},
     * {@code KillableProcessHandler}, {@code KillableColoredProcessHandler}, etc.).
     *
     * <p>If the handler is not a {@code BaseProcessHandler} (e.g. a virtual process handler
     * from the External System framework), no fallback is scheduled and the caller must
     * rely on the standard {@code processTerminated} mechanism.
     *
     * @param handler    the process handler to monitor
     * @param exitFuture the future to complete with the exit code
     */
    public static void scheduleHandlerExitFallback(ProcessHandler handler,
                                                   CompletableFuture<Integer> exitFuture) {
        if (handler instanceof BaseProcessHandler<?> bph) {
            scheduleProcessExitFallback(bph.getProcess(), exitFuture);
        }
    }
}
