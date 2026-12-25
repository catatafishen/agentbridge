package com.github.catatafishen.agentbridge.ui;

/**
 * Decides when typing in the chat box pauses the agent's tool calls and when that pause ends. Pure logic with
 * the clock passed in, so it is unit-tested without Swing; {@code ChatToolWindowContent} applies the returned
 * {@link Action} to {@code McpPauseService}.
 *
 * <p>A typing pause ends when the user sends or clears the text, resumes with the button, or the turn ends. It also
 * ends after {@link #IDLE_RELEASE_MS} without a keystroke: one stray character left in the box would otherwise hold
 * every tool call until somebody noticed. Typing again after such an idle release pauses again.
 *
 * <p>Every method is synchronized: keystrokes arrive on the EDT, while the end of a turn may be reported from
 * another thread.
 */
final class TypingPauseTracker {

    /**
     * How long without a keystroke a typing pause lasts while text stays in the box.
     */
    static final long IDLE_RELEASE_MS = 45_000;

    /**
     * What the caller must do with the pause service.
     */
    enum Action {PAUSE, RESUME, NONE}

    private boolean pausedByTyping;
    /**
     * Set when the user resumed a typing pause with the button while text stayed in the box; further keystrokes in
     * that draft do not pause again. Reset when the box is cleared.
     */
    private boolean userResumedWhileTyping;
    private long lastKeystrokeMs;

    /**
     * A keystroke changed the chat box.
     *
     * @param empty         whether the box is now empty
     * @param sending       whether a turn is in flight; with none there is nothing to pause
     * @param enabled       whether "pause on typing" is enabled in the settings
     * @param alreadyPaused whether tool calls are already paused for another reason
     */
    synchronized Action onInputChanged(boolean empty, boolean sending, boolean enabled, boolean alreadyPaused,
                                       long nowMs) {
        lastKeystrokeMs = nowMs;
        if (empty) {
            userResumedWhileTyping = false;
            return release();
        }
        if (!sending || pausedByTyping || userResumedWhileTyping || !enabled || alreadyPaused) return Action.NONE;
        pausedByTyping = true;
        return Action.PAUSE;
    }

    /**
     * Periodic check; resumes a typing pause once no key has been pressed for {@link #IDLE_RELEASE_MS}.
     */
    synchronized Action onTick(long nowMs) {
        if (!pausedByTyping || nowMs - lastKeystrokeMs < IDLE_RELEASE_MS) return Action.NONE;
        return release();
    }

    /**
     * The user sent the text. The caller resumes in any case, so a pause from the button ends too.
     */
    synchronized void onSent() {
        pausedByTyping = false;
    }

    /**
     * The turn ended: nothing is left to pause, and the next draft starts fresh.
     */
    synchronized void onTurnEnded() {
        pausedByTyping = false;
        userResumedWhileTyping = false;
    }

    /**
     * The user pressed the Pause/Resume button while paused.
     *
     * @param textInBox whether the box still holds text; if so, typing on in this draft does not pause again
     */
    synchronized void onResumeButton(boolean textInBox) {
        if (!pausedByTyping) return;
        pausedByTyping = false;
        userResumedWhileTyping = textInBox;
    }

    /**
     * The user turned the feature off from the bubble.
     */
    synchronized void onDisabled() {
        pausedByTyping = false;
    }

    synchronized boolean isPausedByTyping() {
        return pausedByTyping;
    }

    private Action release() {
        if (!pausedByTyping) return Action.NONE;
        pausedByTyping = false;
        return Action.RESUME;
    }
}
