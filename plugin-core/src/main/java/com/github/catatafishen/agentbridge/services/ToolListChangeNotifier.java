package com.github.catatafishen.agentbridge.services;

import org.jetbrains.annotations.NotNull;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Turns tool registry changes into {@code notifications/tools/list_changed} messages for connected
 * agents, debounced: connecting or disconnecting a custom MCP server registers its tools one at a
 * time, and the agent should re-list once, after the last of them.
 */
final class ToolListChangeNotifier {

    /**
     * The MCP notification; it has no parameters.
     */
    static final String TOOLS_LIST_CHANGED = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}";

    private final ScheduledExecutorService scheduler;
    private final long delayMillis;
    private final Consumer<String> sink;
    private ScheduledFuture<?> pending;

    /**
     * @param scheduler   runs the delayed send; the caller owns and shuts it down
     * @param delayMillis quiet period after the last change before the notification is sent
     * @param sink        delivers the notification to every connected agent
     */
    ToolListChangeNotifier(@NotNull ScheduledExecutorService scheduler, long delayMillis, @NotNull Consumer<String> sink) {
        this.scheduler = scheduler;
        this.delayMillis = delayMillis;
        this.sink = sink;
    }

    /**
     * Called on every registry change; restarts the quiet period.
     */
    synchronized void onToolsChanged() {
        if (pending != null) pending.cancel(false);
        // The server is stopping: a change that races the unsubscribe has nobody left to tell.
        if (scheduler.isShutdown()) return;
        pending = scheduler.schedule(this::fire, delayMillis, TimeUnit.MILLISECONDS);
    }

    private void fire() {
        synchronized (this) {
            pending = null;
        }
        sink.accept(TOOLS_LIST_CHANGED);
    }
}
