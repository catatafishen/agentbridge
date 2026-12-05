package com.github.catatafishen.agentbridge.client.claude;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ClaudeSessionCostTest {

    private static final double DELTA = 1e-9;

    private final ClaudeSessionCost cost = new ClaudeSessionCost();

    @Test
    void firstTurnOfASessionCostsTheWholeTotal() {
        assertEquals(0.0087, cost.turnCost("s1", null, 0.0087), DELTA);
    }

    @Test
    void laterTurnsCostTheDifferenceFromThePreviousTotal() {
        cost.turnCost("s1", null, 0.3775);
        assertEquals(0.0052, cost.turnCost("s1", null, 0.3827), DELTA);
        assertEquals(0.0051, cost.turnCost("s1", null, 0.3878), DELTA);
    }

    @Test
    void eachSessionKeepsItsOwnTotal() {
        cost.turnCost("s1", null, 0.20);
        assertEquals(0.01, cost.turnCost("s2", null, 0.01), DELTA);
        assertEquals(0.05, cost.turnCost("s1", null, 0.25), DELTA);
    }

    @Test
    void aTotalThatWentDownCountsAsTheTurnsCost() {
        cost.turnCost("s1", null, 0.40);
        assertEquals(0.03, cost.turnCost("s1", null, 0.03), DELTA);
    }

    @Test
    void aRestoredTotalIsTheBaselineForTheNextTurn() {
        cost.turnCost("s1", null, 0.18);
        ClaudeSessionCost afterRestart = new ClaudeSessionCost();
        afterRestart.restore(cost.save("s1"));
        assertEquals(0.02, afterRestart.turnCost("s1", null, 0.20), DELTA);
    }

    @Test
    void restoreDoesNotReplaceANewerTotal() {
        cost.turnCost("s1", null, 0.30);
        cost.restore("s1 0.10");
        assertEquals(0.01, cost.turnCost("s1", null, 0.31), DELTA);
    }

    @Test
    void anUnknownSessionHasNothingToSave() {
        assertNull(cost.save("s1"));
    }

    @Test
    void malformedSavedTotalsAreIgnored() {
        cost.restore(null);
        cost.restore("");
        cost.restore("s1");
        cost.restore("s1 abc");
        cost.restore(" 0.5");
        assertEquals(0.40, cost.turnCost("s1", null, 0.40), DELTA);
    }

    @Test
    void aSessionResumedUnderANewIdContinuesFromTheOldTotal() {
        cost.turnCost("s1", null, 0.0076);
        assertEquals(0.0026, cost.turnCost("s2", "s1", 0.0102), DELTA);
    }

    @Test
    void aSessionResumedUnderTheSameIdWithNoKnownTotalCostsItsWholeTotal() {
        assertEquals(0.0088, cost.turnCost("s1", "s1", 0.0088), DELTA);
    }

    @Test
    void aSessionResumedUnderTheSameIdContinuesFromItsTotal() {
        cost.turnCost("s1", null, 0.0035);
        assertEquals(0.0027, cost.turnCost("s1", "s1", 0.0062), DELTA);
    }

    @Test
    void aFreshSessionAfterAResumeFailureCountsItsWholeTotal() {
        cost.turnCost("s1", null, 0.40);
        assertEquals(0.01, cost.turnCost("s2", "s1", 0.01), DELTA);
    }

    @Test
    void clearForgetsEveryTotal() {
        cost.turnCost("s1", null, 0.20);
        cost.clear();
        assertNull(cost.save("s1"));
        assertEquals(0.25, cost.turnCost("s1", null, 0.25), DELTA);
    }
}
