package com.github.catatafishen.agentbridge.session;

import com.github.catatafishen.agentbridge.session.SessionResumePlan.Action;
import com.github.catatafishen.agentbridge.session.db.AgentSessionStore.AgentSession;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionResumePlanTest {

    private static void assertResumes(String expectedSessionId, SessionResumePlan plan) {
        assertEquals(Action.RESUME, plan.action());
        assertEquals(expectedSessionId, plan.agentSessionId());
    }

    private static void assertCopies(SessionResumePlan plan) {
        assertEquals(Action.COPY, plan.action());
        assertNull(plan.agentSessionId());
    }

    @Nested
    class NeedsExportToResume {

        @Test
        void openCodeResumesItsOwnSession() {
            assertFalse(SessionResumePlan.needsExportToResume("opencode"));
        }

        @Test
        void anAgentWithoutAnExportFormatResumesItsOwnSession() {
            assertFalse(SessionResumePlan.needsExportToResume("goose"));
        }

        @ParameterizedTest
        @ValueSource(strings = {"claude-cli", "copilot-cli", "codex", "kiro", "junie"})
        void agentsWithAnUnreliableOrUncheckedSessionGetACopy(String profileId) {
            assertTrue(SessionResumePlan.needsExportToResume(profileId));
        }
    }

    @Nested
    class Decide {

        @Test
        void aSessionThatTookTheLastTurnIsResumed() {
            assertResumes("ses_1",
                SessionResumePlan.decide(false, new AgentSession("ses_1", "turn-3"), "turn-3"));
        }

        @Test
        void aSessionBehindTheLastTurnGetsACopy() {
            assertCopies(SessionResumePlan.decide(false, new AgentSession("ses_1", "turn-2"), "turn-3"));
        }

        @Test
        void aSessionWithNoTurnYetIsBehindAConversationWithTurns() {
            assertCopies(SessionResumePlan.decide(false, new AgentSession("ses_1", null), "turn-1"));
        }

        @Test
        void noKnownSessionGetsACopy() {
            assertCopies(SessionResumePlan.decide(false, null, "turn-3"));
        }

        @Test
        void anEmptyConversationResumesASessionThatHadNoTurn() {
            assertResumes("ses_1", SessionResumePlan.decide(false, new AgentSession("ses_1", null), null));
        }

        @Test
        void anAgentThatNeedsAnExportGetsACopyEvenWhenUpToDate() {
            assertCopies(SessionResumePlan.decide(true, new AgentSession("ses_1", "turn-3"), "turn-3"));
        }
    }
}
