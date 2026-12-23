package com.github.catatafishen.agentbridge.psi;

import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowManager;
import com.intellij.openapi.wm.ex.ToolWindowManagerListener;
import org.jetbrains.annotations.NotNull;

import java.awt.KeyboardFocusManager;
import java.beans.PropertyChangeListener;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Knows whether the chat tool window is active, without making the caller wait for the EDT.
 *
 * <p>Tool window state may only be read on the EDT, and every tool call asks this question at least
 * once from a tool thread. Asking the EDT each time and waiting for the answer cost every call a
 * round trip, and up to the full wait whenever the EDT was busy (indexing, highlighting) or showing
 * a modal dialog. Instead, the state is kept current on the EDT by the events that change it (tool
 * window state changes and keyboard focus changes), and a query from another thread reads the
 * cached value.
 *
 * <p>Each such query also queues one refresh, so a change that no event reported is picked up by
 * the next query at the latest.
 */
final class ChatToolWindowActivity {

    private static final Logger LOG = Logger.getInstance(ChatToolWindowActivity.class);
    private static final String TOOL_WINDOW_ID = "AgentBridge";
    private static final String FOCUS_OWNER_PROPERTY = "focusOwner";

    /** How long the very first query waits for the state to be read; see {@link #awaitFirstRefresh}. */
    static final long FIRST_REFRESH_WAIT_MS = 100;

    private final BooleanSupplier probe;
    private final BooleanSupplier onEdt;
    private final Consumer<Runnable> edtQueue;
    private final AtomicBoolean refreshQueued = new AtomicBoolean();
    private final CountDownLatch firstRefresh = new CountDownLatch(1);
    private volatile boolean active;

    /**
     * @param probe    reads the real state; only ever called on the EDT
     * @param onEdt    whether the current thread is the EDT
     * @param edtQueue runs a task on the EDT later
     */
    ChatToolWindowActivity(@NotNull BooleanSupplier probe, @NotNull BooleanSupplier onEdt,
                           @NotNull Consumer<Runnable> edtQueue) {
        this.probe = probe;
        this.onEdt = onEdt;
        this.edtQueue = edtQueue;
    }

    /**
     * Creates the tracker for {@code project} and keeps it current until {@code parent} is disposed.
     */
    static @NotNull ChatToolWindowActivity install(@NotNull Project project, @NotNull Disposable parent) {
        var app = ApplicationManager.getApplication();
        ChatToolWindowActivity activity = new ChatToolWindowActivity(
            () -> probeToolWindow(project),
            app::isDispatchThread,
            // Any modality: the refresh only reads, and a modal dialog must not leave the state stale.
            task -> app.invokeLater(task, ModalityState.any(), project.getDisposed()));

        project.getMessageBus().connect(parent).subscribe(ToolWindowManagerListener.TOPIC,
            new ToolWindowManagerListener() {
                @Override
                public void stateChanged(@NotNull ToolWindowManager toolWindowManager) {
                    activity.queueRefresh();
                }
            });
        // A tool window also stops being active when focus moves to an editor, which is not a tool
        // window state change. Queued, not read here: the focus transfer is still in progress.
        PropertyChangeListener focusListener = event -> activity.queueRefresh();
        KeyboardFocusManager focusManager = KeyboardFocusManager.getCurrentKeyboardFocusManager();
        focusManager.addPropertyChangeListener(FOCUS_OWNER_PROPERTY, focusListener);
        Disposer.register(parent, () -> focusManager.removePropertyChangeListener(FOCUS_OWNER_PROPERTY, focusListener));

        activity.queueRefresh();
        return activity;
    }

    private static boolean probeToolWindow(@NotNull Project project) {
        if (project.isDisposed()) return false;
        ToolWindow toolWindow = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID);
        return toolWindow != null && toolWindow.isActive();
    }

    /**
     * Whether the chat tool window is active. On the EDT the state is read directly; on any other
     * thread the cached state is returned at once (except for the very first query, see
     * {@link #awaitFirstRefresh}).
     */
    boolean isActive() {
        if (onEdt.getAsBoolean()) {
            refreshNow();
        } else {
            queueRefresh();
            awaitFirstRefresh();
        }
        return active;
    }

    /**
     * Until the state has been read once there is nothing cached to return, and "not active" would
     * be a guess. So a query made before that first read waits briefly for it; no later query waits.
     */
    private void awaitFirstRefresh() {
        if (firstRefresh.getCount() == 0) return;
        try {
            if (!firstRefresh.await(FIRST_REFRESH_WAIT_MS, TimeUnit.MILLISECONDS)) {
                LOG.debug("Chat tool window state not read within " + FIRST_REFRESH_WAIT_MS
                    + " ms; reporting it as not active");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Queues a refresh on the EDT unless one is already waiting there. */
    void queueRefresh() {
        if (!refreshQueued.compareAndSet(false, true)) return;
        try {
            edtQueue.accept(() -> {
                refreshQueued.set(false);
                refreshNow();
            });
        } catch (RuntimeException e) {
            // The task was not queued, so nothing will clear the flag: clear it, or no later
            // refresh would ever be queued and the cached state would be stale for good.
            refreshQueued.set(false);
            throw e;
        }
    }

    private void refreshNow() {
        active = probe.getAsBoolean();
        firstRefresh.countDown();
    }
}
