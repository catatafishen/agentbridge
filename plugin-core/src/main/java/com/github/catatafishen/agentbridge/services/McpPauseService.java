package com.github.catatafishen.agentbridge.services;

import com.github.catatafishen.agentbridge.psi.PlatformApiCompat;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Project-level service that controls whether incoming MCP tool calls are deferred
 * (paused) until the user resumes execution.
 *
 * <p>Pause/resume is a deferral mechanism: the tool call is already accepted from the agent's
 * point of view; it waits here before being dispatched, and the agent receives the result later.
 *
 * <p>The wait is bounded by {@link #MAX_WAIT_MS}. MCP clients give up on a request after a few
 * minutes and report only a generic timeout, so a pause nobody noticed (one stray character in the
 * chat box) used to look like an IDE hang. After the limit the call is answered with an error that
 * says why it was held, so the agent can tell the user.
 *
 * <p>Three observable states:
 * <ul>
 *   <li>{@link PauseState#RUNNING} — no pause active, tool calls proceed normally
 *   <li>{@link PauseState#PENDING} — user requested pause but no tool call has arrived yet
 *   <li>{@link PauseState#PAUSED}  — at least one tool call is currently blocked waiting
 * </ul>
 *
 * <p>Threading: {@link #awaitResumeIfPaused} is designed to be called on the MCP worker
 * thread. It blocks using a {@link Condition} and wakes up as soon as {@link #resume} is called.
 */
@Service(Service.Level.PROJECT)
public final class McpPauseService {

    private static final Logger LOG = Logger.getInstance(McpPauseService.class);

    /**
     * Longest a tool call waits for a resume. Below the client deadline measured in
     * {@code McpRequestDeadline} (about 180 s), leaving room for the tool to run after the wait.
     */
    public static final long MAX_WAIT_MS = 120_000;

    /**
     * The three observable pause states exposed to UI and callers.
     */
    public enum PauseState {
        /**
         * No pause is active — tool calls proceed immediately.
         */
        RUNNING,
        /**
         * User requested pause; waiting for the agent to make its next tool call.
         */
        PENDING,
        /**
         * A tool call is currently blocked and waiting for the user to resume.
         */
        PAUSED
    }

    /**
     * Why tool calls are paused; decides the error a call gets when the wait limit expires.
     */
    public enum PauseCause {
        /**
         * The user is typing in the chat box while the agent runs.
         */
        TYPING("Error: tool calls are paused while the user types in the chat box, and the call was "
            + "not run. Wait for their message, or ask them to send or clear it."),
        /**
         * The user pressed the Pause button.
         */
        BUTTON("Error: the user paused tool calls in the IDE with the Pause button and has not resumed "
            + "them, so the call was not run. Stop and wait for the user before calling more tools.");

        private final String expiredError;

        PauseCause(String expiredError) {
            this.expiredError = expiredError;
        }

        public @NotNull String expiredError() {
            return expiredError;
        }
    }

    public interface PauseListener {
        void onPauseStateChanged(PauseState state);
    }

    private volatile long maxWaitMs = MAX_WAIT_MS;
    private volatile boolean pauseRequested = false;
    private volatile @Nullable PauseCause cause = null;
    private final AtomicInteger blockedCallCount = new AtomicInteger(0);
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition resumed = lock.newCondition();
    private final List<PauseListener> listeners = new CopyOnWriteArrayList<>();

    /**
     * For tests: a shorter wait limit. A setter rather than a second constructor, because the
     * platform instantiates a light service through its only constructor.
     */
    void setMaxWaitMs(long maxWaitMs) {
        this.maxWaitMs = maxWaitMs;
    }

    public static McpPauseService getInstance(@NotNull Project project) {
        return PlatformApiCompat.getService(project, McpPauseService.class);
    }

    /**
     * Returns true when a pause has been requested (PENDING or PAUSED state).
     */
    public boolean isPaused() {
        return pauseRequested;
    }

    /**
     * Why tool calls are paused, or null when they are not.
     */
    public @Nullable PauseCause getCause() {
        return cause;
    }

    /**
     * Returns the current three-way pause state.
     *
     * <ul>
     *   <li>{@link PauseState#RUNNING} — not paused
     *   <li>{@link PauseState#PENDING} — pause requested, but no tool call is blocking yet
     *   <li>{@link PauseState#PAUSED}  — at least one tool call is actively blocked
     * </ul>
     */
    public PauseState getPauseState() {
        if (!pauseRequested) return PauseState.RUNNING;
        return blockedCallCount.get() > 0 ? PauseState.PAUSED : PauseState.PENDING;
    }

    /**
     * Pauses tool calls for {@code pauseCause}. A call that arrives while paused waits in
     * {@link #awaitResumeIfPaused} until {@link #resume} or the wait limit.
     */
    public void pause(@NotNull PauseCause pauseCause) {
        lock.lock();
        try {
            this.pauseRequested = true;
            this.cause = pauseCause;
        } finally {
            lock.unlock();
        }
        LOG.info("Tool calls paused: " + pauseCause.name().toLowerCase(Locale.ROOT));
        notifyListeners();
    }

    /**
     * Clears the pause and unblocks every thread waiting in {@link #awaitResumeIfPaused}.
     *
     * @param reason why, for the log: "sent", "cleared", "idle", "button", "turn ended"
     */
    public void resume(@NotNull String reason) {
        boolean wasPaused;
        lock.lock();
        try {
            wasPaused = pauseRequested;
            this.pauseRequested = false;
            this.cause = null;
            resumed.signalAll();
        } finally {
            lock.unlock();
        }
        if (wasPaused) LOG.info("Tool calls resumed: " + reason);
        notifyListeners();
    }

    /**
     * Blocks the calling thread while the service is paused, at most for the wait limit. Returns
     * immediately if not paused. Transitions from {@link PauseState#PENDING} to
     * {@link PauseState#PAUSED} while blocking.
     *
     * <p>Restores the interrupt flag if interrupted while waiting.
     *
     * @param toolName the held call, for the log
     * @return null when the call may proceed (not paused, resumed, or interrupted); the error to
     * return to the agent when the wait limit expired while still paused
     */
    public @Nullable String awaitResumeIfPaused(@NotNull String toolName) {
        if (!pauseRequested) return null;
        PauseCause heldBy = cause;
        LOG.info(callLabel(toolName) + " held: tool calls are paused ("
            + (heldBy == null ? "<unknown>" : heldBy.name().toLowerCase(Locale.ROOT)) + ")");
        long start = System.nanoTime();
        blockedCallCount.incrementAndGet();
        notifyListeners();
        lock.lock();
        try {
            long remaining = TimeUnit.MILLISECONDS.toNanos(maxWaitMs);
            while (pauseRequested && remaining > 0) {
                remaining = resumed.awaitNanos(remaining);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            lock.unlock();
            blockedCallCount.decrementAndGet();
            notifyListeners();
        }
        long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        PauseCause stillPausedBy = pauseRequested ? cause : null;
        if (stillPausedBy == null) {
            LOG.info(callLabel(toolName) + " released after " + waitedMs + " ms");
            return null;
        }
        LOG.warn(callLabel(toolName) + " reached the wait limit: still paused after " + waitedMs + " ms");
        return stillPausedBy.expiredError();
    }

    private static @NotNull String callLabel(@NotNull String toolName) {
        return "[MCP] tool call '" + toolName + "'";
    }

    public void addListener(@NotNull PauseListener listener) {
        listeners.add(listener);
    }

    public void removeListener(@NotNull PauseListener listener) {
        listeners.remove(listener);
    }

    private void notifyListeners() {
        PauseState state = getPauseState();
        for (PauseListener listener : listeners) {
            listener.onPauseStateChanged(state);
        }
    }
}
