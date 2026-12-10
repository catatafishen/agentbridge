package com.github.catatafishen.agentbridge.session.db;

import com.github.catatafishen.agentbridge.bridge.EntryData;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link ConversationReader#loadSessionTotals}: the session statistics restored after an IDE restart are the sums of
 * the session's finished turns as written by {@link ConversationWriter}.
 */
class SessionTotalsTest {

    private static final SessionTotals TURN_A = new SessionTotals(1, 5_000, 1_000, 200, 0.25, 3, 10, 2);
    private static final SessionTotals TURN_B = new SessionTotals(1, 7_000, 3_000, 400, 0.50, 4, 5, 1);

    private Connection conn;
    private ConversationWriter writer;
    private ConversationReader reader;

    @BeforeEach
    void setUp() throws Exception {
        conn = DriverManager.getConnection("jdbc:sqlite::memory:");
        ConversationDatabase database = new ConversationDatabase();
        database.initializeWithConnection(conn);
        writer = new ConversationWriter(database);
        reader = new ConversationReader(database);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (conn != null) conn.close();
    }

    @Test
    @DisplayName("the totals are the turn count and the sums of the session's turn statistics")
    void totalsSumEveryTurn() {
        recordTurn("sess-1", "t1", TURN_A);
        recordTurn("sess-1", "t2", TURN_B);

        assertEquals(new SessionTotals(2, 12_000, 4_000, 600, 0.75, 7, 15, 3), reader.loadSessionTotals("sess-1"));
    }

    @Test
    @DisplayName("a stopped turn counts as a turn but adds no statistics")
    void stoppedTurnCountsWithoutStatistics() {
        recordTurn("sess-1", "t1", TURN_A);
        writer.recordEntries("sess-1", "Agent", "agent", List.of(
            new EntryData.Prompt("Stopped", "2026-01-01T11:00:00Z", null, "t2", "t2")));

        assertEquals(new SessionTotals(2, 5_000, 1_000, 200, 0.25, 3, 10, 2), reader.loadSessionTotals("sess-1"));
    }

    @Test
    @DisplayName("another session's turns are not counted")
    void otherSessionIsNotCounted() {
        recordTurn("sess-1", "t1", TURN_A);
        recordTurn("sess-2", "t2", TURN_B);

        assertEquals(TURN_A, reader.loadSessionTotals("sess-1"));
    }

    @Test
    @DisplayName("a session without turns has all totals zero")
    void sessionWithoutTurnsIsZero() {
        assertEquals(new SessionTotals(0, 0, 0, 0, 0.0, 0, 0, 0), reader.loadSessionTotals("missing"));
    }

    /** Records a finished turn whose own statistics are {@code turn} (a one-turn total). */
    private void recordTurn(String sessionId, String turnId, SessionTotals turn) {
        writer.recordEntries(sessionId, "Agent", "agent", List.of(
            new EntryData.Prompt("Prompt " + turnId, "2026-01-01T10:00:00Z", null, turnId, turnId),
            new EntryData.TurnStats(
                turnId, turn.durationMs(), turn.inputTokens(), turn.outputTokens(), turn.costUsd(),
                turn.toolCalls(), turn.linesAdded(), turn.linesRemoved(), "model", "",
                0, 0, 0, 0.0, 0, 0, 0,
                "2026-01-01T10:05:00Z", turnId + "-stats", List.of())));
    }
}
