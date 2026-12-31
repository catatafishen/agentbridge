package com.github.catatafishen.agentbridge.services;

import com.github.catatafishen.agentbridge.psi.ToolResult;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * One executing MCP tool call: the future its caller waits on and the worker thread that runs it.
 * It lets the user cancel a single call, where {@link InFlightMcpToolRegistry} cancels all of them.
 */
public final class RunningToolCall {

    private final long startNanos = System.nanoTime();
    private final CompletableFuture<ToolResult> future = new CompletableFuture<>();
    private @Nullable Thread worker;

    @NotNull CompletableFuture<ToolResult> future() {
        return future;
    }

    /**
     * Whether the caller already has its answer. While the tool itself is still executing, this means
     * the call was cancelled and nobody will read what the tool returns.
     */
    public boolean isAnswered() {
        return future.isDone();
    }

    /**
     * What the agent is told when the user cancels now without giving a reason.
     */
    public @NotNull String defaultCancelMessage() {
        return "User cancelled after " + TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - startNanos) + "s";
    }

    /**
     * Cancels the call on the user's behalf. The agent gets an error at once, even if the tool does not
     * react to being interrupted.
     * <p>
     * Do not call this on the EDT: completing the future runs its callbacks on this thread, and the one
     * registered by {@code ToolTimeoutDialog} waits for the EDT.
     *
     * @param message the error the agent gets; {@link #defaultCancelMessage()} is used if it is blank
     * @return {@code false} if the call had already finished
     */
    public boolean cancelByUser(@NotNull String message) {
        String error = message.isBlank() ? defaultCancelMessage() : message.trim();
        // Answer before interrupting, otherwise the tool's own "interrupted" error could win the race
        // and the agent would not learn that the user did this.
        boolean cancelled = future.complete(ToolResult.error(error));
        if (cancelled) interruptWorker();
        return cancelled;
    }

    synchronized void attachWorker(@NotNull Thread thread) {
        worker = thread;
    }

    /**
     * Called by the worker when the tool is done, so that a late cancel cannot interrupt a pool thread
     * that has moved on to other work.
     *
     * @return whether the thread had a pending interrupt, which is cleared
     */
    synchronized boolean detachWorker() {
        worker = null;
        return Thread.interrupted();
    }

    synchronized @Nullable Thread worker() {
        return worker;
    }

    synchronized void interruptWorker() {
        if (worker != null) worker.interrupt();
    }
}
