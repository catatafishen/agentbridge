package com.github.catatafishen.agentbridge.session.db;

import com.github.catatafishen.agentbridge.bridge.EntryData;
import com.github.catatafishen.agentbridge.session.db.AgentSessionStore.AgentSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentSessionStoreTest {

    private static final String CONVERSATION = "conv-1";
    private static final String OPENCODE = "opencode";

    private Connection conn;
    private ConversationService service;
    private ConversationWriter writer;
    private AgentSessionStore store;

    @BeforeEach
    void setUp() throws ClassNotFoundException, SQLException {
        Class.forName("org.sqlite.JDBC");
        conn = DriverManager.getConnection("jdbc:sqlite::memory:");
        ConversationDatabase database = new ConversationDatabase();
        database.initializeWithConnection(conn);
        writer = new ConversationWriter(database);
        service = new ConversationService(database);
        store = service.agentSessions();
    }

    @AfterEach
    void tearDown() throws SQLException {
        if (conn != null) conn.close();
    }

    /** Stores a turn after the queued writes, as the prompt of a turn is stored before it is recorded. */
    private void addTurn(String conversationId, String turnId, String startedAt) {
        service.awaitPendingSave(5_000);
        assertTrue(writer.recordEntries(conversationId, "OpenCode", OPENCODE, List.of(
            new EntryData.Prompt("prompt " + turnId, startedAt, null, turnId, turnId))));
    }

    private AgentSession find(String profileId) {
        service.awaitPendingSave(5_000);
        return store.find(CONVERSATION, profileId);
    }

    @Test
    void aTurnSentToASessionIsRecordedAsItsLastTurn() {
        addTurn(CONVERSATION, "t1", "2026-01-01T10:00:00Z");
        store.recordTurnAsync(CONVERSATION, OPENCODE, "ses_a", "t1");

        assertEquals(new AgentSession("ses_a", "t1"), find(OPENCODE));
    }

    @Test
    void aStartedSessionWithNoRowHasNoTurnYet() {
        addTurn(CONVERSATION, "t1", "2026-01-01T10:00:00Z");
        store.recordStartedAsync(CONVERSATION, OPENCODE, "ses_a");

        assertEquals(new AgentSession("ses_a", null), find(OPENCODE));
    }

    @Test
    void resumingTheSameSessionKeepsItsLastTurn() {
        addTurn(CONVERSATION, "t1", "2026-01-01T10:00:00Z");
        store.recordTurnAsync(CONVERSATION, OPENCODE, "ses_a", "t1");
        store.recordStartedAsync(CONVERSATION, OPENCODE, "ses_a");

        assertEquals(new AgentSession("ses_a", "t1"), find(OPENCODE));
    }

    @Test
    void startingAnotherSessionClearsTheLastTurn() {
        addTurn(CONVERSATION, "t1", "2026-01-01T10:00:00Z");
        store.recordTurnAsync(CONVERSATION, OPENCODE, "ses_a", "t1");
        store.recordStartedAsync(CONVERSATION, OPENCODE, "ses_b");

        assertEquals(new AgentSession("ses_b", null), find(OPENCODE));
    }

    @Test
    void anUpToDateSessionTakesTheConversationsLastTurn() {
        addTurn(CONVERSATION, "t1", "2026-01-01T10:00:00Z");
        addTurn(CONVERSATION, "t2", "2026-01-01T10:05:00Z");
        store.recordUpToDateAsync(CONVERSATION, OPENCODE, "ses_copy");

        assertEquals(new AgentSession("ses_copy", "t2"), find(OPENCODE));
        assertEquals("t2", store.lastTurnId(CONVERSATION));
    }

    @Test
    void aSessionThatHeldThePreviousTurnTakesTheNext() {
        addTurn(CONVERSATION, "t1", "2026-01-01T10:00:00Z");
        store.recordTurnAsync(CONVERSATION, OPENCODE, "ses_a", "t1");
        addTurn(CONVERSATION, "t2", "2026-01-01T10:05:00Z");
        store.recordTurnAsync(CONVERSATION, OPENCODE, "ses_a", "t2");

        assertEquals(new AgentSession("ses_a", "t2"), find(OPENCODE));
    }

    @Test
    void aSessionStartedMidConversationStaysBehind() {
        addTurn(CONVERSATION, "t1", "2026-01-01T10:00:00Z");
        store.recordTurnAsync(CONVERSATION, OPENCODE, "ses_a", "t1");
        store.recordStartedAsync(CONVERSATION, OPENCODE, "ses_b");
        addTurn(CONVERSATION, "t2", "2026-01-01T10:05:00Z");
        store.recordTurnAsync(CONVERSATION, OPENCODE, "ses_b", "t2");
        addTurn(CONVERSATION, "t3", "2026-01-01T10:10:00Z");
        store.recordTurnAsync(CONVERSATION, OPENCODE, "ses_b", "t3");

        assertEquals(new AgentSession("ses_b", null), find(OPENCODE));
    }

    @Test
    void aFirstRecordedTurnAfterUnrecordedOnesStaysBehind() {
        addTurn(CONVERSATION, "t1", "2026-01-01T10:00:00Z");
        addTurn(CONVERSATION, "t2", "2026-01-01T10:05:00Z");
        store.recordTurnAsync(CONVERSATION, OPENCODE, "ses_a", "t2");

        assertEquals(new AgentSession("ses_a", null), find(OPENCODE));
    }

    @Test
    void aTurnSentToAnotherSessionLeavesItBehind() {
        addTurn(CONVERSATION, "t1", "2026-01-01T10:00:00Z");
        store.recordTurnAsync(CONVERSATION, OPENCODE, "ses_a", "t1");
        addTurn(CONVERSATION, "t2", "2026-01-01T10:05:00Z");
        store.recordTurnAsync(CONVERSATION, OPENCODE, "ses_b", "t2");

        assertEquals(new AgentSession("ses_b", null), find(OPENCODE));
    }

    @Test
    void aCopyBringsASessionBackInStep() {
        addTurn(CONVERSATION, "t1", "2026-01-01T10:00:00Z");
        addTurn(CONVERSATION, "t2", "2026-01-01T10:05:00Z");
        store.recordTurnAsync(CONVERSATION, OPENCODE, "ses_a", "t2");
        store.recordUpToDateAsync(CONVERSATION, OPENCODE, "ses_copy");
        addTurn(CONVERSATION, "t3", "2026-01-01T10:10:00Z");
        store.recordTurnAsync(CONVERSATION, OPENCODE, "ses_copy", "t3");

        assertEquals(new AgentSession("ses_copy", "t3"), find(OPENCODE));
    }

    @Test
    void eachAgentHasItsOwnRowPerConversation() {
        addTurn(CONVERSATION, "t1", "2026-01-01T10:00:00Z");
        store.recordTurnAsync(CONVERSATION, OPENCODE, "ses_a", "t1");
        store.recordTurnAsync(CONVERSATION, "claude-cli", "uuid-1", "t1");

        assertEquals(new AgentSession("ses_a", "t1"), find(OPENCODE));
        assertEquals(new AgentSession("uuid-1", "t1"), find("claude-cli"));
    }

    @Test
    void forgettingRemovesTheRow() {
        addTurn(CONVERSATION, "t1", "2026-01-01T10:00:00Z");
        store.recordTurnAsync(CONVERSATION, OPENCODE, "ses_a", "t1");
        store.forgetAsync(CONVERSATION, OPENCODE);

        assertNull(find(OPENCODE));
    }

    @Test
    void aConversationNotYetStoredGetsNoRow() {
        store.recordStartedAsync(CONVERSATION, OPENCODE, "ses_a");

        assertNull(find(OPENCODE));
    }

    @Test
    void aConversationWithoutTurnsHasNoLastTurn() {
        assertNull(store.lastTurnId(CONVERSATION));
    }

    @Test
    void deletingTheConversationDeletesItsRows() throws SQLException {
        addTurn(CONVERSATION, "t1", "2026-01-01T10:00:00Z");
        store.recordTurnAsync(CONVERSATION, OPENCODE, "ses_a", "t1");
        service.awaitPendingSave(5_000);

        try (Statement s = conn.createStatement()) {
            s.execute("DELETE FROM sessions WHERE id = '" + CONVERSATION + "'");
        }
        assertNull(store.find(CONVERSATION, OPENCODE));
    }

    @Test
    void migratingAnExistingDatabaseCreatesTheTable() throws SQLException {
        try (Statement s = conn.createStatement()) {
            s.execute("DROP TABLE agent_sessions");
            s.execute("DELETE FROM schema_version WHERE version = " + ConversationDatabase.SCHEMA_VERSION);
            s.execute("INSERT INTO schema_version (version, applied_at) VALUES (11, '2026-01-01')");
        }
        ConversationSchema.createOrMigrate(conn);

        try (Statement s = conn.createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM agent_sessions")) {
            assertTrue(rs.next());
            assertEquals(0, rs.getInt(1));
        }
        addTurn(CONVERSATION, "t1", "2026-01-01T10:00:00Z");
        store.recordTurnAsync(CONVERSATION, OPENCODE, "ses_a", "t1");
        assertEquals(new AgentSession("ses_a", "t1"), find(OPENCODE));
    }
}
