package com.github.catatafishen.agentbridge.ui;

import com.github.catatafishen.agentbridge.ui.TypingPauseTracker.Action;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TypingPauseTrackerTest {

    private static final long IDLE = TypingPauseTracker.IDLE_RELEASE_MS;

    private final TypingPauseTracker tracker = new TypingPauseTracker();

    private Action type(long nowMs) {
        return tracker.onInputChanged(false, true, true, false, nowMs);
    }

    private Action clear(long nowMs) {
        return tracker.onInputChanged(true, true, true, false, nowMs);
    }

    @Test
    @DisplayName("first keystroke during a turn pauses")
    void firstKeystrokePauses() {
        assertEquals(Action.PAUSE, type(0));
        assertTrue(tracker.isPausedByTyping());
    }

    @Test
    @DisplayName("further keystrokes do not pause twice")
    void furtherKeystrokesDoNothing() {
        type(0);
        assertEquals(Action.NONE, type(100));
    }

    @Test
    @DisplayName("typing with no turn in flight does not pause")
    void noTurnNoPause() {
        assertEquals(Action.NONE, tracker.onInputChanged(false, false, true, false, 0));
        assertFalse(tracker.isPausedByTyping());
    }

    @Test
    @DisplayName("typing with the setting off does not pause")
    void settingOffNoPause() {
        assertEquals(Action.NONE, tracker.onInputChanged(false, true, false, false, 0));
    }

    @Test
    @DisplayName("typing while already paused by the button does not take over the pause")
    void alreadyPausedNoPause() {
        assertEquals(Action.NONE, tracker.onInputChanged(false, true, true, true, 0));
        assertFalse(tracker.isPausedByTyping(), "clearing the box must not resume a button pause");
    }

    @Test
    @DisplayName("clearing the box resumes a typing pause")
    void clearResumes() {
        type(0);
        assertEquals(Action.RESUME, clear(500));
        assertFalse(tracker.isPausedByTyping());
    }

    @Test
    @DisplayName("clearing the box without a typing pause does nothing")
    void clearWithoutPause() {
        assertEquals(Action.NONE, clear(0));
    }

    @Test
    @DisplayName("idle release: no keystroke for the idle time resumes although text remains")
    void idleRelease() {
        type(0);
        assertEquals(Action.NONE, tracker.onTick(IDLE - 1));
        assertEquals(Action.RESUME, tracker.onTick(IDLE));
        assertFalse(tracker.isPausedByTyping());
    }

    @Test
    @DisplayName("each keystroke restarts the idle time")
    void keystrokeRestartsIdle() {
        type(0);
        type(IDLE - 1_000);
        assertEquals(Action.NONE, tracker.onTick(IDLE));
        assertEquals(Action.RESUME, tracker.onTick(2 * IDLE - 1_000));
    }

    @Test
    @DisplayName("typing again after an idle release pauses again")
    void typingAfterIdleReleasePausesAgain() {
        type(0);
        tracker.onTick(IDLE);
        assertEquals(Action.PAUSE, type(IDLE + 10_000));
    }

    @Test
    @DisplayName("a tick without a typing pause does nothing")
    void tickWithoutPause() {
        assertEquals(Action.NONE, tracker.onTick(10 * IDLE));
    }

    @Test
    @DisplayName("resume button with text left: typing on in this draft does not pause again")
    void resumeButtonKeepsDraftRunning() {
        type(0);
        tracker.onResumeButton(true);
        assertFalse(tracker.isPausedByTyping());
        assertEquals(Action.NONE, type(1_000));
    }

    @Test
    @DisplayName("after a resume button, clearing the box lets the next draft pause again")
    void clearAfterResumeButtonStartsFresh() {
        type(0);
        tracker.onResumeButton(true);
        clear(1_000);
        assertEquals(Action.PAUSE, type(2_000));
    }

    @Test
    @DisplayName("resume button with an empty box: the next keystroke pauses again")
    void resumeButtonEmptyBox() {
        type(0);
        tracker.onResumeButton(false);
        assertEquals(Action.PAUSE, type(1_000));
    }

    @Test
    @DisplayName("send ends the typing pause, and a tick after it does nothing")
    void sendEndsPause() {
        type(0);
        tracker.onSent();
        assertFalse(tracker.isPausedByTyping());
        assertEquals(Action.NONE, tracker.onTick(IDLE));
    }

    @Test
    @DisplayName("turn end resets the draft state")
    void turnEndResets() {
        type(0);
        tracker.onResumeButton(true);
        tracker.onTurnEnded();
        assertEquals(Action.PAUSE, type(1_000), "the next turn's first keystroke pauses again");
    }

    @Test
    @DisplayName("disabling the feature ends the typing pause")
    void disableEndsPause() {
        type(0);
        tracker.onDisabled();
        assertFalse(tracker.isPausedByTyping());
    }
}
