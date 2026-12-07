package com.github.catatafishen.agentbridge.session;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BackgroundSubAgentNotesTest {

    @Test
    void everyNoteIsRecognised() {
        for (String note : new String[]{
            BackgroundSubAgentNotes.RUNNING, BackgroundSubAgentNotes.COMPLETED, BackgroundSubAgentNotes.INTERRUPTED,
            BackgroundSubAgentNotes.CONTINUED, BackgroundSubAgentNotes.QUIET, BackgroundSubAgentNotes.STOPPED,
            BackgroundSubAgentNotes.SESSION_ENDED}) {
            assertTrue(BackgroundSubAgentNotes.isNote(note), note);
        }
    }

    @Test
    void aFailureNoteIsRecognisedWithOrWithoutItsError() {
        assertTrue(BackgroundSubAgentNotes.isNote(BackgroundSubAgentNotes.FAILED + "."));
        assertTrue(BackgroundSubAgentNotes.isNote(BackgroundSubAgentNotes.FAILED + ": rate limited"));
    }

    @Test
    void answersAreNotNotes() {
        assertFalse(BackgroundSubAgentNotes.isNote("Found 3 issues."));
        assertFalse(BackgroundSubAgentNotes.isNote("Finished. The main agent's report follows."));
        assertFalse(BackgroundSubAgentNotes.isNote(""));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        BackgroundSubAgentNotes.COMPLETED, BackgroundSubAgentNotes.CONTINUED, BackgroundSubAgentNotes.QUIET})
    void theNotesOfANormalEndAreFinished(String note) {
        assertTrue(BackgroundSubAgentNotes.isFinishedNote(note));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        BackgroundSubAgentNotes.RUNNING, BackgroundSubAgentNotes.INTERRUPTED, BackgroundSubAgentNotes.STOPPED,
        BackgroundSubAgentNotes.SESSION_ENDED, BackgroundSubAgentNotes.FAILED + ": rate limited"})
    void runningAndFailureNotesAreNotFinished(String note) {
        assertFalse(BackgroundSubAgentNotes.isFinishedNote(note));
    }

    @Test
    void aSubAgentTheUserStoppedGetsTheStoppedNote() {
        assertEquals(BackgroundSubAgentNotes.STOPPED,
            BackgroundSubAgentNotes.forStop(BackgroundSubAgentNotes.STOPPED_BY_USER));
    }

    @Test
    void aSubAgentEndedByAClosedConnectionGetsTheSessionEndedNote() {
        assertEquals(BackgroundSubAgentNotes.SESSION_ENDED, BackgroundSubAgentNotes.forStop("agent stopped"));
    }
}
