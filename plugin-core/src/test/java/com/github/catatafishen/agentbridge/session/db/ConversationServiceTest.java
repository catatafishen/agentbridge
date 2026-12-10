package com.github.catatafishen.agentbridge.session.db;

import com.github.catatafishen.agentbridge.bridge.EntryData;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link ConversationService} — session ID management, entry append/load
 * round-trips, session listing, and agent preservation.
 *
 * <p>Uses an in-memory SQLite database via the test constructor
 * {@link ConversationService#ConversationService(ConversationDatabase)},
 * completely decoupled from the IntelliJ platform.
 */
class ConversationServiceTest {

    @TempDir
    Path tempDir;

    private ConversationDatabase database;

    @BeforeEach
    void setUp() throws Exception {
        database = new ConversationDatabase();
        Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:");
        database.initializeWithConnection(conn);
    }

    @AfterEach
    void tearDown() {
        database.dispose();
    }

    private ConversationService newService() {
        ConversationService service = new ConversationService(database);
        service.setCurrentAgent("test-agent");
        return service;
    }

    private Path currentSessionIdFile() {
        return tempDir.resolve(".agentbridge").resolve("sessions").resolve(".current-session-id");
    }

    // ── getCurrentSessionId ───────────────────────────────────────────────

    @Test
    @DisplayName("getCurrentSessionId creates the .current-session-id file on first call")
    void getCurrentSessionIdCreatesFileOnFirstCall() {
        ConversationService service = newService();

        String id = service.getCurrentSessionId(tempDir.toString());

        assertNotNull(id);
        assertFalse(id.isBlank());
        assertTrue(currentSessionIdFile().toFile().exists(),
            ".current-session-id file should exist after first call");
    }

    @Test
    @DisplayName("getCurrentSessionId returns the same ID on repeated calls (cached on disk)")
    void getCurrentSessionIdReturnsSameIdOnRepeatedCalls() {
        ConversationService service = newService();

        String first = service.getCurrentSessionId(tempDir.toString());
        String second = service.getCurrentSessionId(tempDir.toString());
        String third = service.getCurrentSessionId(tempDir.toString());

        assertEquals(first, second);
        assertEquals(second, third);
    }

    @Test
    @DisplayName("after resetCurrentSessionId the next call generates a new ID")
    void getCurrentSessionIdNewIdAfterReset() {
        ConversationService service = newService();

        String original = service.getCurrentSessionId(tempDir.toString());
        service.resetCurrentSessionId(tempDir.toString());
        String fresh = service.getCurrentSessionId(tempDir.toString());

        assertNotEquals(original, fresh, "a new UUID should be generated after reset");
    }

    @Test
    @DisplayName("two different basePaths produce different session IDs")
    void getCurrentSessionIdDifferentBasePaths() throws IOException {
        ConversationService service = newService();
        Path otherDir = Files.createDirectories(tempDir.resolve("other"));

        String id1 = service.getCurrentSessionId(tempDir.toString());
        String id2 = service.getCurrentSessionId(otherDir.toString());

        assertNotEquals(id1, id2, "different base paths should produce different session IDs");
    }

    // ── findCurrentSessionId ──────────────────────────────────────────────

    @Test
    @DisplayName("findCurrentSessionId is null and creates nothing when no session is current")
    void findCurrentSessionIdNullWithoutFile() {
        ConversationService service = newService();

        assertNull(service.findCurrentSessionId(tempDir.toString()));
        assertFalse(currentSessionIdFile().toFile().exists(), "must not create a session id");
    }

    @Test
    @DisplayName("findCurrentSessionId is null when the id file is blank")
    void findCurrentSessionIdNullForBlankFile() throws IOException {
        ConversationService service = newService();
        Files.createDirectories(currentSessionIdFile().getParent());
        Files.writeString(currentSessionIdFile(), "  \n");

        assertNull(service.findCurrentSessionId(tempDir.toString()));
    }

    @Test
    @DisplayName("findCurrentSessionId returns the persisted id")
    void findCurrentSessionIdReturnsPersistedId() {
        ConversationService service = newService();
        String id = service.getCurrentSessionId(tempDir.toString());

        assertEquals(id, service.findCurrentSessionId(tempDir.toString()));
    }

    // ── resetCurrentSessionId ─────────────────────────────────────────────

    @Test
    @DisplayName("resetCurrentSessionId deletes the .current-session-id file when it exists")
    void resetCurrentSessionIdDeletesFile() {
        ConversationService service = newService();
        service.getCurrentSessionId(tempDir.toString()); // create the file
        assertTrue(currentSessionIdFile().toFile().exists(), "prerequisite: file must exist");

        service.resetCurrentSessionId(tempDir.toString());

        assertFalse(currentSessionIdFile().toFile().exists(), "file should be deleted");
    }

    @Test
    @DisplayName("resetCurrentSessionId is a no-op when the file does not exist")
    void resetCurrentSessionIdNoOpWhenFileMissing() {
        ConversationService service = newService();
        assertFalse(currentSessionIdFile().toFile().exists(), "prerequisite: file must not exist");

        assertDoesNotThrow(() -> service.resetCurrentSessionId(tempDir.toString()));
    }

    // ── listSessions ──────────────────────────────────────────────────────

    @Test
    @DisplayName("listSessions returns empty list when no sessions exist in the database")
    void listSessionsEmptyWhenNoSessions() {
        ConversationService service = newService();

        List<ConversationService.SessionRecord> sessions = service.listSessions();

        assertNotNull(sessions);
        assertTrue(sessions.isEmpty());
    }

    @Test
    @DisplayName("listSessions returns sessions after appendEntries creates them")
    void listSessionsReturnsSessionsAfterAppend() {
        ConversationService service = newService();

        service.appendEntries(tempDir.toString(),
            List.of(new EntryData.Prompt("Hello", "2024-01-01T00:00:00Z", null, "p1", "p1")));

        List<ConversationService.SessionRecord> sessions = service.listSessions();

        assertEquals(1, sessions.size());
        assertEquals("test-agent", sessions.getFirst().agent());
        assertEquals(1, sessions.getFirst().turnCount());
    }

    @Test
    @DisplayName("listSessions returns session with display name from first prompt")
    void listSessionsDisplaysNameFromFirstPrompt() {
        ConversationService service = newService();

        service.appendEntries(tempDir.toString(),
            List.of(new EntryData.Prompt("Fix the auth bug", "2024-01-01T00:00:00Z", null, "p1", "p1")));

        List<ConversationService.SessionRecord> sessions = service.listSessions();

        assertEquals(1, sessions.size());
        assertFalse(sessions.getFirst().name().isEmpty());
    }

    // ── appendEntries + loadEntries round-trip ────────────────────────────

    @Test
    @DisplayName("appendEntries + loadEntries round-trips a Prompt entry")
    void appendAndLoadPromptRoundTrip() {
        ConversationService service = newService();
        EntryData.Prompt prompt = new EntryData.Prompt("Hello world", "2024-01-01T00:00:00Z",
            null, "eid-1", "eid-1");

        service.appendEntries(tempDir.toString(), List.of(prompt));
        List<EntryData> loaded = service.loadEntries(tempDir.toString());

        assertNotNull(loaded);
        assertFalse(loaded.isEmpty());
        assertTrue(loaded.stream().anyMatch(e -> e instanceof EntryData.Prompt));
        EntryData.Prompt loadedPrompt = loaded.stream()
            .filter(e -> e instanceof EntryData.Prompt)
            .map(e -> (EntryData.Prompt) e)
            .findFirst().orElseThrow();
        assertEquals("Hello world", loadedPrompt.getText());
    }

    @Test
    @DisplayName("appendEntries + loadEntries round-trips Text, ToolCall, and Thinking entries")
    void appendAndLoadMultipleEntryTypesRoundTrip() {
        ConversationService service = newService();
        List<EntryData> entries = List.of(
            new EntryData.Prompt("Question", "2024-01-01T00:00:00Z", null, "p1", "p1"),
            new EntryData.Text("Answer", "2024-01-01T00:00:01Z", "test-agent", "gpt-4", "t1"),
            new EntryData.Thinking("hmm...", "2024-01-01T00:00:02Z", "test-agent", "gpt-4", "th1"),
            new EntryData.ToolCall("readFile", "{\"path\":\"a.txt\"}", "filesystem",
                "contents", "completed", "Read a file", "/a.txt",
                false, null, null, "2024-01-01T00:00:03Z", "test-agent", "gpt-4", "tc1")
        );

        service.appendEntries(tempDir.toString(), entries);
        List<EntryData> loaded = service.loadEntries(tempDir.toString());

        assertNotNull(loaded);
        assertTrue(loaded.stream().anyMatch(e -> e instanceof EntryData.Prompt));
        assertTrue(loaded.stream().anyMatch(e -> e instanceof EntryData.Text));
        assertTrue(loaded.stream().anyMatch(e -> e instanceof EntryData.Thinking));
        assertTrue(loaded.stream().anyMatch(e -> e instanceof EntryData.ToolCall));
        EntryData.ToolCall loadedTc = loaded.stream()
            .filter(e -> e instanceof EntryData.ToolCall)
            .map(e -> (EntryData.ToolCall) e)
            .findFirst().orElseThrow();
        assertEquals("readFile", loadedTc.getTitle());
    }

    @Test
    @DisplayName("loadEntries returns null when no session exists")
    void loadEntriesNullWhenNoSession() {
        ConversationService service = newService();

        List<EntryData> loaded = service.loadEntries(tempDir.toString());

        assertNull(loaded);
    }

    @Test
    @DisplayName("multiple appendEntries calls accumulate entries")
    void appendEntriesMultipleAppendsAccumulate() {
        ConversationService service = newService();

        service.appendEntries(tempDir.toString(),
            List.of(new EntryData.Prompt("First", "2024-01-01T00:00:00Z", null, "p1", "p1")));
        service.appendEntries(tempDir.toString(),
            List.of(new EntryData.Prompt("Second", "2024-01-01T00:00:01Z", null, "p2", "p2")));

        List<EntryData> loaded = service.loadEntries(tempDir.toString());

        assertNotNull(loaded);
        long promptCount = loaded.stream().filter(e -> e instanceof EntryData.Prompt).count();
        assertEquals(2, promptCount, "both prompts should be stored");
    }

    @Test
    @DisplayName("appendEntriesAsync completes only after the prompt is readable from SQLite")
    void appendEntriesAsyncCompletesAfterCommit() throws Exception {
        ConversationService service = newService();
        EntryData.Prompt prompt = new EntryData.Prompt(
            "Persist before dispatch", "2026-09-24T18:00:00Z", null, "async-p1", "async-p1");

        service.appendEntriesAsync(tempDir.toString(), List.of(prompt)).get(2, TimeUnit.SECONDS);

        List<EntryData> loaded = service.loadEntries(tempDir.toString());
        assertNotNull(loaded);
        assertTrue(loaded.stream().anyMatch(entry ->
            entry instanceof EntryData.Prompt loadedPrompt
                && "Persist before dispatch".equals(loadedPrompt.getText())));
    }

    @Test
    @DisplayName("a failed async append does not poison later writes")
    void appendEntriesAsyncRecoversAfterFailedWrite() throws Exception {
        ConversationService service = newService();
        database.dispose();
        EntryData.Prompt failedPrompt = new EntryData.Prompt(
            "First attempt", "2026-09-24T18:00:00Z", null, "failed-p1", "failed-p1");

        assertThrows(ExecutionException.class, () ->
            service.appendEntriesAsync(tempDir.toString(), List.of(failedPrompt))
                .get(2, TimeUnit.SECONDS));

        Connection replacement = DriverManager.getConnection("jdbc:sqlite::memory:");
        database.initializeWithConnection(replacement);
        EntryData.Prompt retryPrompt = new EntryData.Prompt(
            "Retry succeeds", "2026-09-24T18:00:01Z", null, "retry-p2", "retry-p2");
        service.appendEntriesAsync(tempDir.toString(), List.of(retryPrompt))
            .get(2, TimeUnit.SECONDS);

        List<EntryData> loaded = service.loadEntries(tempDir.toString());
        assertNotNull(loaded);
        assertTrue(loaded.stream().anyMatch(entry ->
            entry instanceof EntryData.Prompt loadedPrompt
                && loadedPrompt.getText().equals("Retry succeeds")));
    }

    // ── sessions metadata via appendEntries ───────────────────────────────

    @Test
    @DisplayName("after appendEntries the session appears in listSessions")
    void appendEntriesSessionAppearsInListSessions() {
        ConversationService service = newService();

        service.appendEntries(tempDir.toString(),
            List.of(new EntryData.Prompt("Fix the bug", "2024-01-01T00:00:00Z", null, "p1", "p1")));

        List<ConversationService.SessionRecord> sessions = service.listSessions();

        assertEquals(1, sessions.size());
        assertEquals("test-agent", sessions.getFirst().agent());
        assertEquals(1, sessions.getFirst().turnCount());
    }

    @Test
    @DisplayName("appendEntries increments turnCount for each Prompt in the batch")
    void appendEntriesIncrementsTurnCount() {
        ConversationService service = newService();

        service.appendEntries(tempDir.toString(), List.of(
            new EntryData.Prompt("First turn", "2024-01-01T00:00:00Z", null, "p1", "p1"),
            new EntryData.Text("Reply", "2024-01-01T00:00:01Z", "test-agent", "gpt-4", "t1"),
            new EntryData.Prompt("Second turn", "2024-01-01T00:00:02Z", null, "p2", "p2")
        ));

        List<ConversationService.SessionRecord> sessions = service.listSessions();
        assertEquals(1, sessions.size());
        assertEquals(2, sessions.getFirst().turnCount());
    }

    @Test
    @DisplayName("appendEntries does not overwrite existing session name on second call")
    void appendEntriesDoesNotOverwriteExistingName() {
        ConversationService service = newService();

        service.appendEntries(tempDir.toString(),
            List.of(new EntryData.Prompt("First prompt", "2024-01-01T00:00:00Z", null, "p1", "p1")));
        service.appendEntries(tempDir.toString(),
            List.of(new EntryData.Prompt("Second prompt", "2024-01-01T00:00:01Z", null, "p2", "p2")));

        List<ConversationService.SessionRecord> sessions = service.listSessions();
        assertFalse(sessions.isEmpty());
        String name = sessions.getFirst().name();
        assertTrue(name.contains("First") || !name.contains("Second"),
            "session name should be from the first prompt, not overwritten");
    }

    // ── updateCurrentSessionTitle ─────────────────────────────────────────

    private String nameOf(ConversationService service, String sessionId) {
        return service.listSessions().stream()
            .filter(s -> s.id().equals(sessionId))
            .findFirst().orElseThrow()
            .name();
    }

    @Test
    @DisplayName("a title from the agent replaces the first-prompt name of the current session")
    void agentTitleReplacesFirstPromptName() throws Exception {
        ConversationService service = newService();
        service.appendEntries(tempDir.toString(),
            List.of(new EntryData.Prompt("Read pom.xml and tell me", "2026-11-26T10:00:00Z", null, "p1", "p1")));

        service.updateCurrentSessionTitle(tempDir.toString(), "Reading pom.xml to identify project")
            .get(2, TimeUnit.SECONDS);

        assertEquals("Reading pom.xml to identify project",
            nameOf(service, service.getCurrentSessionId(tempDir.toString())));
    }

    @Test
    @DisplayName("a later prompt keeps the title from the agent")
    void agentTitleIsKeptAfterNextPrompt() throws Exception {
        ConversationService service = newService();
        service.appendEntries(tempDir.toString(),
            List.of(new EntryData.Prompt("First prompt", "2026-11-26T10:00:00Z", null, "p1", "p1")));
        service.updateCurrentSessionTitle(tempDir.toString(), "Agent title").get(2, TimeUnit.SECONDS);

        service.appendEntries(tempDir.toString(),
            List.of(new EntryData.Prompt("Second prompt", "2026-11-26T10:01:00Z", null, "p2", "p2")));

        assertEquals("Agent title", nameOf(service, service.getCurrentSessionId(tempDir.toString())));
    }

    @Test
    @DisplayName("a title that arrives after the first turn keeps the conversation's name")
    void agentTitleAfterFirstTurnIsIgnored() throws Exception {
        ConversationService service = newService();
        service.appendEntries(tempDir.toString(),
            List.of(new EntryData.Prompt("Which build tool?", "2026-11-26T10:00:00Z", null, "p1", "p1")));
        service.updateCurrentSessionTitle(tempDir.toString(), "Project build tool").get(2, TimeUnit.SECONDS);
        service.appendEntries(tempDir.toString(),
            List.of(new EntryData.Prompt("Name a lifecycle phase", "2026-11-26T10:01:00Z", null, "p2", "p2")));

        service.updateCurrentSessionTitle(tempDir.toString(), "Maven lifecycle phase").get(2, TimeUnit.SECONDS);

        assertEquals("Project build tool", nameOf(service, service.getCurrentSessionId(tempDir.toString())));
    }

    @Test
    @DisplayName("a title names only the session that is current, not an earlier one")
    void agentTitleNamesOnlyTheCurrentSession() throws Exception {
        ConversationService service = newService();
        service.appendEntries(tempDir.toString(),
            List.of(new EntryData.Prompt("Old session", "2026-11-26T10:00:00Z", null, "p1", "p1")));
        String oldId = service.getCurrentSessionId(tempDir.toString());
        service.resetCurrentSessionId(tempDir.toString());
        service.appendEntries(tempDir.toString(),
            List.of(new EntryData.Prompt("New session", "2026-11-26T11:00:00Z", null, "p2", "p2")));

        service.updateCurrentSessionTitle(tempDir.toString(), "New title").get(2, TimeUnit.SECONDS);

        assertEquals("New title", nameOf(service, service.getCurrentSessionId(tempDir.toString())));
        assertEquals("Old session", nameOf(service, oldId));
    }

    @Test
    @DisplayName("a title with no current session is dropped and starts no session")
    void agentTitleWithoutCurrentSessionIsDropped() throws Exception {
        ConversationService service = newService();

        service.updateCurrentSessionTitle(tempDir.toString(), "Late title").get(2, TimeUnit.SECONDS);

        assertFalse(currentSessionIdFile().toFile().exists(), "no .current-session-id should be created");
        assertTrue(service.listSessions().isEmpty());
    }

    // ── branchCurrentSession ──────────────────────────────────────────────

    @Test
    @DisplayName("branchCurrentSession is a no-op (logs warning, does not throw)")
    void branchCurrentSessionNoOp() {
        ConversationService service = newService();

        assertDoesNotThrow(service::branchCurrentSession);
    }

    // ── loadEntriesBySessionId ────────────────────────────────────────────

    @Test
    @DisplayName("loadEntriesBySessionId returns entries for the given session")
    void loadEntriesBySessionIdReturnsEntriesForSession() {
        ConversationService service = newService();

        service.appendEntries(tempDir.toString(),
            List.of(new EntryData.Prompt("Hello", "2024-01-01T00:00:00Z", null, "p1", "p1")));
        String sessionId = service.getCurrentSessionId(tempDir.toString());

        List<EntryData> entries = service.loadEntriesBySessionId(sessionId);
        assertNotNull(entries);
        assertFalse(entries.isEmpty());
        assertTrue(entries.stream().anyMatch(e -> e instanceof EntryData.Prompt));
    }

    @Test
    @DisplayName("loadEntriesBySessionId returns null for unknown session")
    void loadEntriesBySessionIdNullForUnknownSession() {
        ConversationService service = newService();

        List<EntryData> entries = service.loadEntriesBySessionId("nonexistent-id");
        assertNull(entries);
    }

    // ── agent preservation ────────────────────────────────────────────────

    @Test
    @DisplayName("agent is not overwritten on subsequent appendEntries calls")
    void appendEntriesAgentPreservedOnSubsequentAppend() {
        ConversationService service = newService();
        service.setCurrentAgent("agent-one");

        service.appendEntries(tempDir.toString(),
            List.of(new EntryData.Prompt("First prompt", "2024-01-01T00:00:00Z", null, "p1", "p1")));
        String sessionId = service.getCurrentSessionId(tempDir.toString());

        service.setCurrentAgent("agent-two");
        service.appendEntries(tempDir.toString(),
            List.of(new EntryData.Prompt("Second prompt", "2024-01-01T00:01:00Z", null, "p2", "p2")));

        Optional<ConversationService.SessionRecord> rec = service.listSessions()
            .stream().filter(r -> r.id().equals(sessionId)).findFirst();
        assertTrue(rec.isPresent(), "session should exist");
        assertEquals("agent-one", rec.get().agent(),
            "original agent must not be overwritten by subsequent appends");
    }

    @Test
    @DisplayName("appendEntries preserves original agent after agent switch")
    void appendEntriesPreservesOriginalAgent() {
        ConversationService service = newService(); // currentAgent = "test-agent"

        service.appendEntries(tempDir.toString(),
            List.of(new EntryData.Prompt("Hello", "2024-01-01T00:00:00Z", null, "p1", "p1")));

        service.setCurrentAgent("different-agent");
        service.appendEntries(tempDir.toString(),
            List.of(new EntryData.Text("Reply", "2024-01-01T00:00:01Z", "different-agent", "gpt-4", "t1")));

        List<ConversationService.SessionRecord> sessions = service.listSessions();
        assertEquals(1, sessions.size());
        assertEquals("test-agent", sessions.getFirst().agent(),
            "session agent should remain from the first append, not be overwritten");
    }

    // ── appendEntries empty list ──────────────────────────────────────────

    @Test
    @DisplayName("appendEntries with empty list is a no-op")
    void appendEntriesEmptyListNoOp() {
        ConversationService service = newService();

        service.appendEntries(tempDir.toString(), List.of());

        List<ConversationService.SessionRecord> sessions = service.listSessions();
        assertTrue(sessions.isEmpty(), "no sessions should be created for empty entry list");
    }

    // ── loadRecentEntries ──────────────────────────────────────────────────

    @Test
    @DisplayName("loadRecentEntries returns null when no session-id file exists")
    void loadRecentEntriesNullWhenNoSessionIdFile() {
        ConversationService service = newService();
        // No file, no entries — must return null (empty chat on startup).
        assertNull(service.loadRecentEntries(tempDir.toString()));
    }

    @Test
    @DisplayName("loadRecentEntries returns null after resetCurrentSessionId even when DB has entries")
    void loadRecentEntriesNullAfterReset() {
        ConversationService service = newService();
        service.appendEntries(tempDir.toString(),
            List.of(new EntryData.Prompt("Hello", "2024-01-01T00:00:00Z", null, "p1", "p1")));
        assertTrue(currentSessionIdFile().toFile().exists(), "prerequisite: session-id file must exist");

        service.resetCurrentSessionId(tempDir.toString());

        // Even though DB still has entries for the old session, loadRecentEntries must return null
        // because the session-id file was deleted (user chose SessionChoice.None → fresh start).
        assertNull(service.loadRecentEntries(tempDir.toString()),
            "loadRecentEntries should return null when session-id file is absent, regardless of DB content");
    }

    @Test
    @DisplayName("loadRecentEntries returns entries for the current session")
    void loadRecentEntriesReturnsEntriesForCurrentSession() {
        ConversationService service = newService();
        service.appendEntries(tempDir.toString(),
            List.of(new EntryData.Prompt("Hello", "2024-01-01T00:00:00Z", null, "p1", "p1")));
        assertTrue(currentSessionIdFile().toFile().exists(),
            "prerequisite: appendEntries must have created the session-id file");

        ConversationService.RecentEntriesResult result = service.loadRecentEntries(tempDir.toString());

        assertNotNull(result);
        assertFalse(result.entries().isEmpty());
    }

    @Test
    @DisplayName("loadRecentEntries sums the statistics of all the session's turns, also those not loaded")
    void loadRecentEntriesSumsAllTurnsOfTheSession() {
        ConversationService service = newService();
        int turns = 51; // one more than a restore loads
        for (int i = 0; i < turns; i++) {
            String turnId = "turn-" + i;
            service.appendEntries(tempDir.toString(), List.of(
                new EntryData.Prompt("Prompt " + i, "2026-01-01T10:00:00Z", null, turnId, turnId),
                new EntryData.TurnStats(
                    turnId, 1_000, 100, 10, 0.5, 2, 3, 1, "model", "",
                    0, 0, 0, 0.0, 0, 0, 0,
                    "2026-01-01T10:01:00Z", turnId + "-stats", List.of())));
        }

        ConversationService.RecentEntriesResult result = service.loadRecentEntries(tempDir.toString());

        assertNotNull(result);
        assertTrue(result.hasMoreOnDisk(), "prerequisite: the oldest turn is not loaded");
        assertEquals(new SessionTotals(turns, turns * 1_000L, turns * 100L, turns * 10L, turns * 0.5,
            turns * 2, turns * 3, turns), result.sessionTotals());
    }

    @Test
    @DisplayName("runAfterPendingSave runs action immediately when no save is pending")
    void runAfterPendingSaveRunsImmediatelyWhenNoPendingSave() throws Exception {
        ConversationService service = newService();

        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        service.runAfterPendingSave(latch::countDown);

        assertTrue(latch.await(2, TimeUnit.SECONDS),
            "action should have run after the (empty) pending save chain");
    }

    @Test
    @DisplayName("runAfterPendingSave runs action after a synchronous append")
    void runAfterPendingSaveRunsAfterSynchronousAppend() throws Exception {
        ConversationService service = newService();
        EntryData.Prompt entry = new EntryData.Prompt("hello", "2026-01-01T10:00:00Z", null, "eid-2", "eid-2");

        // Sync append keeps the DB connection on the test thread (avoids SQLite cross-thread issues)
        service.appendEntries(tempDir.toString(), List.of(entry));

        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        service.runAfterPendingSave(latch::countDown);

        assertTrue(latch.await(2, TimeUnit.SECONDS),
            "action should run after the synchronous append has completed");
    }
}
