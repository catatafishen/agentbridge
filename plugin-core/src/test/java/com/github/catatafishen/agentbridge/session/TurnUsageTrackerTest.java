package com.github.catatafishen.agentbridge.session;

import com.github.catatafishen.agentbridge.model.SessionUpdate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TurnUsageTrackerTest {

    private static final double DELTA = 1e-9;

    private TurnUsageTracker usage;

    @BeforeEach
    void setUp() {
        usage = new TurnUsageTracker();
        usage.startTurn();
    }

    @Test
    void aNewTurnStartsWithNothingReported() {
        usage.add(new SessionUpdate.TurnUsage(10, 20, 0.5, 100L, 1000L));

        usage.startTurn();

        assertEquals(0, usage.inputTokens());
        assertEquals(0, usage.outputTokens());
        assertNull(usage.costUsd());
        assertFalse(usage.isCostFromSessionGauge());
        assertNull(usage.contextUsed());
        assertNull(usage.contextSize());
    }

    @Test
    void turnUsageGivesTheTurnsTokensAndCost() {
        usage.add(new SessionUpdate.TurnUsage(151, 2, 0.0006));

        assertEquals(151, usage.inputTokens());
        assertEquals(2, usage.outputTokens());
        assertEquals(0.0006, usage.costUsd(), DELTA);
        assertFalse(usage.isCostFromSessionGauge());
    }

    @Test
    void tokenOnlyTurnUsageKeepsTheCostAndContextOfTheUsageUpdate() {
        usage.add(new SessionUpdate.SessionUsage(13_290, 200_000, 0.02, "USD"));

        boolean contextChanged = usage.add(new SessionUpdate.TurnUsage(13_350, 147, null));

        assertFalse(contextChanged);
        assertEquals(13_350, usage.inputTokens());
        assertEquals(147, usage.outputTokens());
        assertEquals(0.02, usage.costUsd(), DELTA);
        assertTrue(usage.isCostFromSessionGauge());
        assertEquals(13_290L, usage.contextUsed());
        assertEquals(200_000L, usage.contextSize());
    }

    @Test
    void turnUsageWithContextReplacesTheContext() {
        usage.add(new SessionUpdate.SessionUsage(5_000, 100_000, null, null));

        boolean contextChanged = usage.add(new SessionUpdate.TurnUsage(1, 2, null, 6_000L, 128_000L));

        assertTrue(contextChanged);
        assertEquals(6_000L, usage.contextUsed());
        assertEquals(128_000L, usage.contextSize());
    }

    @Test
    void turnUsageWithHalfAContextKeepsTheWholeOne() {
        usage.add(new SessionUpdate.SessionUsage(9_000, 200_000, null, null));

        boolean contextChanged = usage.add(new SessionUpdate.TurnUsage(1, 2, null, 9_500L, null));

        assertFalse(contextChanged);
        assertEquals(9_000L, usage.contextUsed());
        assertEquals(200_000L, usage.contextSize());
    }

    @Test
    void turnUsageWithACostReplacesTheSessionGaugeCost() {
        usage.add(new SessionUpdate.SessionUsage(1, 10, 0.3, "USD"));

        usage.add(new SessionUpdate.TurnUsage(1, 2, 0.05));

        assertEquals(0.05, usage.costUsd(), DELTA);
        assertFalse(usage.isCostFromSessionGauge());
    }

    @Test
    void firstUsageUpdateOfASessionCostsItsWholeTotal() {
        usage.add(new SessionUpdate.SessionUsage(9_000, 200_000, 0.04, "USD"));

        assertEquals(0.04, usage.costUsd(), DELTA);
        assertTrue(usage.isCostFromSessionGauge());
    }

    @Test
    void laterTurnsCostTheRiseOfTheSessionTotal() {
        usage.add(new SessionUpdate.SessionUsage(9_000, 200_000, 0.04, "USD"));
        usage.startTurn();

        usage.add(new SessionUpdate.SessionUsage(12_000, 200_000, 0.07, "USD"));

        assertEquals(0.03, usage.costUsd(), DELTA);
    }

    @Test
    void aSessionTotalThatWentDownCountsWhole() {
        usage.add(new SessionUpdate.SessionUsage(9_000, 200_000, 0.04, "USD"));
        usage.startTurn();

        usage.add(new SessionUpdate.SessionUsage(1_000, 200_000, 0.01, "USD"));

        assertEquals(0.01, usage.costUsd(), DELTA);
    }

    @Test
    void usageUpdateWithoutACostKeepsTheLastTotal() {
        usage.add(new SessionUpdate.SessionUsage(9_000, 200_000, 0.04, "USD"));
        usage.startTurn();
        usage.add(new SessionUpdate.SessionUsage(10_000, 200_000, null, null));
        usage.add(new SessionUpdate.SessionUsage(11_000, 200_000, 0.06, "USD"));

        assertEquals(0.02, usage.costUsd(), DELTA);
        assertEquals(11_000L, usage.contextUsed());
    }

    @Test
    void afterASessionResetTheNextTotalCountsWhole() {
        usage.add(new SessionUpdate.SessionUsage(9_000, 200_000, 0.04, "USD"));
        usage.resetSession();
        usage.startTurn();

        usage.add(new SessionUpdate.SessionUsage(2_000, 200_000, 0.05, "USD"));

        assertEquals(0.05, usage.costUsd(), DELTA);
    }
}
