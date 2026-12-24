package com.github.catatafishen.agentbridge.session.db;

import com.github.catatafishen.agentbridge.bridge.EntryData;
import com.github.catatafishen.agentbridge.psi.PlatformApiCompat;
import com.github.catatafishen.agentbridge.services.hooks.HookStageResult;
import com.github.catatafishen.agentbridge.session.exporters.ExportUtils;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.util.concurrency.AppExecutorUtil;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Project-level facade for conversation persistence via SQLite.
 *
 * <p>Provides the public API for reading, writing, and managing conversation sessions.
 * Replaces the legacy {@code SessionStoreV2} facade which now only retains static
 * JSONL parsing utilities for the migration layer.
 *
 * <p>Callers obtain the singleton via {@link #getInstance(Project)}. Read operations
 * delegate to {@link ConversationReader}, write operations to {@link ConversationWriter},
 * both backed by the project's {@link ConversationDatabase}.
 */
@Service(Service.Level.PROJECT)
public final class ConversationService implements Disposable {

    private static final Logger LOG = Logger.getInstance(ConversationService.class);
    private static final String DB_INIT_FAILED = "ConversationDatabase initialization failed: ";

    private static final String CURRENT_SESSION_FILE = ".current-session-id";
    private static final int MAX_SESSION_NAME_LENGTH = 60;
    /**
     * Turns loaded when a conversation is restored; older ones load on demand.
     */
    private static final int RECENT_TURNS_LIMIT = 50;

    private final Project project;
    /**
     * Set only by the test constructor; production code reaches the database through {@link #project}.
     */
    private final @Nullable ConversationDatabase injectedDatabase;
    private final AgentSessionStore agentSessions =
        new AgentSessionStore(this::agentSessionDatabase, this::enqueueWrite);

    @SuppressWarnings("java:S3077") // volatile reference to immutable writer is safe for our use
    private volatile ConversationWriter conversationWriter;
    @SuppressWarnings("java:S3077") // volatile reference to immutable reader is safe for our use
    private volatile ConversationReader conversationReader;

    /**
     * Tracks the most recent async save so that {@link #awaitPendingSave(long)} can
     * block until the write completes before reading.
     */
    private CompletableFuture<Void> pendingSave = CompletableFuture.completedFuture(null);
    private final Object saveLock = new Object();

    /**
     * Cached transient session ID used when the session-id file is unreadable (I/O error).
     */
    private volatile String transientSessionId;

    /**
     * Display name of the agent currently writing sessions (e.g. "GitHub Copilot").
     */
    private volatile String currentAgent = "Unknown";

    // ── Records ──────────────────────────────────────────────────────────────

    /**
     * Metadata record for an archived or active session.
     *
     * @param id        session UUID
     * @param agent     display name of the agent (e.g. "GitHub Copilot")
     * @param name      human-readable session name, empty if not set
     * @param createdAt epoch millis when the session was created
     * @param updatedAt epoch millis when the session was last updated
     * @param turnCount number of user turns in the session
     */
    public record SessionRecord(
        @NotNull String id,
        @NotNull String agent,
        @NotNull String name,
        long createdAt,
        long updatedAt,
        int turnCount) {
    }

    /**
     * Result of a tail-limited session load.
     *
     * @param entries       loaded entries in chronological order
     * @param hasMoreOnDisk {@code true} when older entries exist that were not loaded
     * @param sessionTotals the turn count and summed statistics of all the session's turns, loaded or not;
     *                      null when they could not be read
     */
    public record RecentEntriesResult(
        @NotNull List<EntryData> entries,
        boolean hasMoreOnDisk,
        @Nullable SessionTotals sessionTotals) {
    }

    /**
     * A prompt entry paired with the session it belongs to and its optional turn statistics.
     *
     * @param sessionId the UUID of the session this prompt came from
     * @param prompt    the prompt entry
     * @param stats     the TurnStats immediately following the prompt, or {@code null}
     */
    public record PromptWithContext(
        @NotNull String sessionId,
        @NotNull EntryData.Prompt prompt,
        @Nullable EntryData.TurnStats stats) {
    }

    // ── Construction ─────────────────────────────────────────────────────────

    @SuppressWarnings("unused") // instantiated by IntelliJ service container
    public ConversationService(@NotNull Project project) {
        this.project = project;
        this.injectedDatabase = null;
    }

    /**
     * Test constructor that injects a database directly, bypassing project lookup.
     */
    public ConversationService(@NotNull ConversationDatabase database) {
        this.project = null;
        this.injectedDatabase = database;
        this.conversationWriter = new ConversationWriter(database);
        this.conversationReader = new ConversationReader(database);
    }

    @NotNull
    public static ConversationService getInstance(@NotNull Project project) {
        return PlatformApiCompat.getService(project, ConversationService.class);
    }

    /**
     * Each agent's own session per conversation.
     */
    @NotNull
    public AgentSessionStore agentSessions() {
        return agentSessions;
    }

    @Nullable
    private ConversationDatabase agentSessionDatabase() {
        return injectedDatabase != null ? injectedDatabase : getInitializedDbOrNull();
    }

    // ── Agent tracking ───────────────────────────────────────────────────────

    public void setCurrentAgent(@NotNull String agent) {
        this.currentAgent = agent;
    }

    // ── Write operations ─────────────────────────────────────────────────────

    /**
     * Appends entries synchronously via SQLite.
     */
    public void appendEntries(@Nullable String basePath, @NotNull List<EntryData> entries) {
        if (entries.isEmpty()) return;
        appendEntriesChecked(basePath, entries);
    }

    /**
     * Appends entries on the serialized write queue.
     *
     * @return a future that completes only after SQLite commits the batch; failures complete it exceptionally
     */
    public @NotNull CompletableFuture<Void> appendEntriesAsync(
        @Nullable String basePath,
        @NotNull List<EntryData> entries
    ) {
        if (entries.isEmpty()) return CompletableFuture.completedFuture(null);
        List<EntryData> snapshot = List.copyOf(entries);
        return enqueueWrite("append conversation entries", () -> {
            if (!appendEntriesChecked(basePath, snapshot)) {
                throw new IllegalStateException("Conversation entries were not committed to SQLite");
            }
        });
    }

    /**
     * Writes the current content of text and thinking entries saved while they were still being streamed,
     * after any queued insert (see {@link ConversationWriter#updateStreamedContent}).
     *
     * @return a future that completes after SQLite commits the update; failures complete it exceptionally
     */
    public @NotNull CompletableFuture<Void> updateStreamedContentAsync(@NotNull List<EntryData> entries) {
        if (entries.isEmpty()) return CompletableFuture.completedFuture(null);
        List<EntryData> snapshot = List.copyOf(entries);
        return enqueueWrite("update streamed entries", () -> {
            ConversationWriter writer = getOrCreateWriter();
            if (writer == null || !writer.updateStreamedContent(snapshot)) {
                throw new IllegalStateException("Streamed entries were not updated in SQLite");
            }
        });
    }

    private boolean appendEntriesChecked(@Nullable String basePath, @NotNull List<EntryData> entries) {
        try {
            String agent = currentAgent;
            String sessionId = getCurrentSessionId(basePath);
            ConversationWriter writer = getOrCreateWriter();
            if (writer == null) {
                LOG.warn("Failed to append entries: ConversationWriter not available");
                return false;
            }
            return writer.recordEntries(sessionId, agent, "", entries);
        } catch (Exception e) {
            LOG.warn("Failed to append entries to SQLite session store", e);
            return false;
        }
    }

    private @NotNull CompletableFuture<Void> enqueueWrite(
        @NotNull String description,
        @NotNull Runnable write
    ) {
        synchronized (saveLock) {
            CompletableFuture<Void> operation = pendingSave.thenRunAsync(
                write,
                AppExecutorUtil.getAppExecutorService());
            pendingSave = operation.exceptionally(error -> {
                LOG.warn("Failed to " + description, error);
                return null;
            });
            return operation;
        }
    }

    /**
     * Runs {@code action} on a pooled thread after all pending saves have completed.
     * Use this to schedule work that must see the fully-persisted state (e.g. a UI refresh
     * that reads from SQLite after a write has been queued with {@link #appendEntriesAsync}).
     */
    public void runAfterPendingSave(@NotNull Runnable action) {
        synchronized (saveLock) {
            pendingSave.thenRunAsync(action, AppExecutorUtil.getAppExecutorService());
        }
    }

    /**
     * Updates a tool call's completion state (result, status) asynchronously.
     *
     * <p>Chained through the serialized write queue to guarantee it runs after any pending INSERT.
     * This fixes the race where a tool call is persisted early (while running) and its result is
     * lost because {@code INSERT OR IGNORE} skips the re-insert attempt. A failed update is logged
     * without preventing later queued writes from running.
     */
    public void updateToolCallCompletionAsync(
        @NotNull String eventId,
        @Nullable String result,
        @NotNull String status,
        boolean autoDenied,
        @Nullable String denialReason
    ) {
        enqueueWrite("update tool call completion", () -> {
            ConversationWriter writer = getOrCreateWriter();
            if (writer != null) {
                writer.updateToolCallCompletion(eventId, result, status, autoDenied, denialReason);
            }
        });
    }

    /**
     * Updates a sub-agent after any queued insert.
     */
    public void updateSubAgentCompletionAsync(
        @NotNull String eventId,
        @Nullable String result,
        @NotNull String status,
        boolean autoDenied,
        @Nullable String denialReason
    ) {
        enqueueWrite("update sub-agent completion", () -> {
            ConversationWriter writer = getOrCreateWriter();
            if (writer != null) {
                writer.updateSubAgentCompletion(eventId, result, status, autoDenied, denialReason);
            }
        });
    }

    /**
     * Fills in a sub-agent's type, description and prompt after any queued insert.
     */
    public void updateSubAgentDetailsAsync(
        @NotNull String eventId,
        @Nullable String agentType,
        @Nullable String description,
        @Nullable String prompt
    ) {
        enqueueWrite("update sub-agent details", () -> {
            ConversationWriter writer = getOrCreateWriter();
            if (writer != null) {
                writer.updateSubAgentDetails(eventId, agentType, description, prompt);
            }
        });
    }

    /**
     * Stores the conversation inside a sub-agent after any queued insert.
     *
     * <p>If the sub-agent row is not in the database yet (it is written by a later
     * {@code appendEntriesAsync}), this is a no-op: the children are in memory on the
     * {@link com.github.catatafishen.agentbridge.bridge.EntryData.SubAgent} and are written
     * together with it.
     */
    public void recordSubAgentChildrenAsync(
        @NotNull String subAgentEventId,
        @NotNull List<EntryData> children
    ) {
        enqueueWrite("record sub-agent children", () -> {
            ConversationWriter writer = getOrCreateWriter();
            if (writer != null) {
                writer.recordSubAgentChildren(subAgentEventId, children);
            }
        });
    }

    /**
     * Names the current session {@code title}, after any queued insert. The agent's own session id is not a
     * session id of this store, so the title goes to the session that is current when it arrives; with no current
     * session it is dropped.
     *
     * @return a future that completes once the title is written or dropped
     */
    public @NotNull CompletableFuture<Void> updateCurrentSessionTitle(@Nullable String basePath, @NotNull String title) {
        String sessionId = findCurrentSessionId(basePath);
        if (sessionId == null) {
            LOG.debug("No current session to name \"" + title + "\"");
            return CompletableFuture.completedFuture(null);
        }
        return enqueueWrite("update session title", () -> {
            ConversationWriter writer = getOrCreateWriter();
            if (writer != null) {
                writer.updateSessionTitle(sessionId, title);
            }
        });
    }

    /**
     * Blocks until the most recent async append completes, or until timeout elapses.
     */
    public void awaitPendingSave(long timeoutMs) {
        CompletableFuture<Void> future;
        synchronized (saveLock) {
            future = pendingSave;
        }
        if (future.isDone()) return;
        try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            LOG.warn("Timed out waiting for pending save (" + timeoutMs + " ms)");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warn("Interrupted waiting for pending save", e);
        } catch (Exception e) {
            LOG.warn("Error waiting for pending save", e);
        }
    }

    // ── Read operations ──────────────────────────────────────────────────────

    /**
     * Lists all sessions ordered by most recently updated first.
     */
    @NotNull
    public List<SessionRecord> listSessions() {
        ConversationReader reader = getOrCreateReader();
        if (reader == null) return List.of();
        List<ConversationReader.SessionRecord> dbSessions = reader.listSessions();
        List<SessionRecord> result = new ArrayList<>();
        for (ConversationReader.SessionRecord sr : dbSessions) {
            result.add(new SessionRecord(
                sr.id(),
                sr.agentName(),
                sr.displayName(),
                parseIsoToEpochMillis(sr.startedAt()),
                parseIsoToEpochMillis(sr.lastActivity()),
                sr.turnCount()
            ));
        }
        return result;
    }

    /**
     * Loads all entries for the current session.
     */
    @Nullable
    public List<EntryData> loadEntries(@Nullable String basePath) {
        ConversationReader reader = getOrCreateReader();
        if (reader == null) return null;
        try {
            String sessionId = getCurrentSessionId(basePath);
            List<EntryData> entries = reader.loadEntries(sessionId);
            if (!entries.isEmpty()) return entries;
        } catch (Exception e) {
            LOG.warn("Failed to load entries from SQLite", e);
        }
        return null;
    }

    /**
     * Loads entries for a specific session by ID.
     */
    @Nullable
    public List<EntryData> loadEntriesBySessionId(@NotNull String sessionId) {
        ConversationReader reader = getOrCreateReader();
        if (reader == null) return null;
        try {
            List<EntryData> entries = reader.loadEntries(sessionId);
            return entries.isEmpty() ? null : entries;
        } catch (Exception e) {
            LOG.warn("Failed to load entries for session " + sessionId, e);
            return null;
        }
    }

    /**
     * Loads the most recent entries from the current session.
     */
    @Nullable
    public RecentEntriesResult loadRecentEntries(@Nullable String basePath) {
        ConversationReader reader = getOrCreateReader();
        if (reader == null) return null;
        try {
            String sessionId = readCurrentSessionId(basePath);
            if (sessionId.isEmpty()) return null;

            List<EntryData> entries = reader.loadRecentEntries(sessionId, RECENT_TURNS_LIMIT);
            if (entries.isEmpty()) return null;
            boolean hasMore = reader.countTurns(sessionId) > RECENT_TURNS_LIMIT;
            return new RecentEntriesResult(entries, hasMore, reader.loadSessionTotals(sessionId));
        } catch (IOException e) {
            LOG.warn("Could not read current-session-id", e);
            return null;
        } catch (Exception e) {
            LOG.warn("Failed to load recent entries from SQLite", e);
            return null;
        }
    }

    /**
     * The persisted current session id, or null when none is set. Unlike {@link #getCurrentSessionId}, never
     * creates one.
     */
    @Nullable
    public String findCurrentSessionId(@Nullable String basePath) {
        try {
            String id = readCurrentSessionId(basePath);
            return id.isEmpty() ? null : id;
        } catch (IOException e) {
            LOG.warn("Could not read current-session-id", e);
            return null;
        }
    }

    @NotNull
    private String readCurrentSessionId(@Nullable String basePath) throws IOException {
        // Only use the persisted session-id file. If absent, the session was intentionally reset
        // (SessionChoice.None) or never started — return empty so loadRecentEntries() returns null
        // and the chat opens empty. Never fall back to listSessions(): that would silently restore
        // the last session after the user explicitly chose to start fresh.
        File idFile = currentSessionIdFile(basePath);
        if (idFile.exists()) {
            String id = Files.readString(idFile.toPath(), StandardCharsets.UTF_8).trim();
            if (!id.isEmpty()) return id;
        }
        return "";
    }

    /**
     * Loads prompts and their associated turn statistics from all sessions.
     */
    @NotNull
    public List<PromptWithContext> loadPromptsFromAllSessions() {
        ConversationReader reader = getOrCreateReader();
        if (reader == null) return List.of();
        List<ConversationReader.PromptWithStats> dbPrompts = reader.loadAllPrompts();
        List<PromptWithContext> result = new ArrayList<>();
        for (ConversationReader.PromptWithStats p : dbPrompts) {
            result.add(new PromptWithContext(p.sessionId(), p.prompt(), p.stats()));
        }
        result.sort(java.util.Comparator.comparing(p -> p.prompt().getTimestamp()));
        return result;
    }

    @NotNull
    public List<ConversationQuery.TurnSummary> query(@NotNull ConversationQuery.QueryParams params) {
        ConversationDatabase db = getInitializedDbOrNull();
        if (db == null) return List.of();
        return new ConversationQuery(db).query(params);
    }

    @NotNull
    public List<String> listDistinctBranches() {
        ConversationDatabase db = getInitializedDbOrNull();
        if (db == null) return List.of();
        return new ConversationQuery(db).listDistinctBranches();
    }

    @NotNull
    public List<String> listDistinctAgents() {
        ConversationDatabase db = getInitializedDbOrNull();
        if (db == null) return List.of();
        return new ConversationQuery(db).listDistinctAgents();
    }

    /**
     * Searches sessions for the session picker. Git facts (branches, commits) are aggregated over
     * all turns of each session. See {@link SessionSearch}.
     */
    @NotNull
    public List<SessionSearch.SessionSummary> searchSessions(@NotNull SessionSearch.Params params) {
        ConversationDatabase db = getInitializedDbOrNull();
        if (db == null) return List.of();
        return new SessionSearch(db).search(params);
    }

    /**
     * Turns of one session with the commits each produced, for the picker preview pane.
     */
    @NotNull
    public List<SessionSearch.TurnPreview> listSessionTurns(@NotNull String sessionId) {
        ConversationDatabase db = getInitializedDbOrNull();
        if (db == null) return List.of();
        return new SessionSearch(db).listTurns(sessionId);
    }

    /**
     * All branches any session has touched, most recently used first.
     */
    @NotNull
    public List<String> listSessionBranches() {
        ConversationDatabase db = getInitializedDbOrNull();
        if (db == null) return List.of();
        return new SessionSearch(db).listBranches();
    }

    /**
     * The turns whose work produced the given commit (hash prefix of at least 4 characters).
     */
    @NotNull
    public List<SessionSearch.CommitTurn> turnsForCommit(@NotNull String hashPrefix) {
        ConversationDatabase db = getInitializedDbOrNull();
        if (db == null) return List.of();
        return new SessionSearch(db).turnsForCommit(hashPrefix);
    }

    /**
     * Loads recent tool call history from the conversation database.
     * Used by the MCP tab to populate historic tool calls on startup.
     */
    @NotNull
    public List<ConversationQuery.ToolCallHistoryEntry> loadToolCallHistory(
        int limit, @Nullable String beforeEventId) {
        ConversationDatabase db = getInitializedDbOrNull();
        if (db == null) return List.of();
        return new ConversationQuery(db).loadToolCallHistory(limit, beforeEventId);
    }

    /**
     * Returns a ready {@link ConversationDatabase} instance, initializing it if necessary.
     * Returns {@code null} if there is no project, or if initialization fails.
     */
    @Nullable
    private ConversationDatabase getInitializedDbOrNull() {
        if (project == null) return null;
        ConversationDatabase db = ConversationDatabase.getInstance(project);
        if (!db.isReady()) {
            try {
                db.initialize();
            } catch (Exception e) {
                LOG.debug(DB_INIT_FAILED + e.getMessage());
                return null;
            }
        }
        return db;
    }

    // ── Session ID management ────────────────────────────────────────────────

    /**
     * Returns the current active session UUID, creating and persisting one if needed.
     */
    @NotNull
    public String getCurrentSessionId(@Nullable String basePath) {
        File idFile = currentSessionIdFile(basePath);
        try {
            if (idFile.exists()) {
                String id = Files.readString(idFile.toPath(), StandardCharsets.UTF_8).trim();
                if (!id.isEmpty()) return id;
            }
            String newId = UUID.randomUUID().toString();
            //noinspection ResultOfMethodCallIgnored
            idFile.getParentFile().mkdirs();
            Files.writeString(idFile.toPath(), newId, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            return newId;
        } catch (IOException e) {
            LOG.warn("Could not read/write current-session-id, using cached transient UUID", e);
            if (transientSessionId == null) {
                transientSessionId = UUID.randomUUID().toString();
            }
            return transientSessionId;
        }
    }

    /**
     * Signals that the current conversation session has ended.
     *
     * <p>The SQLite data and the {@code .current-session-id} file are deliberately left intact
     * so that {@link #loadRecentEntries} can restore them immediately after
     * {@code buildAndShowChatPanel()} calls {@code archiveConversation()}. Explicit deletion of
     * the session ID file is handled only by {@link #resetCurrentSessionId}, which callers must
     * invoke separately when a genuinely fresh session is required.
     */
    public void archive() {
        // Intentional no-op: the session ID file must survive for restoreConversation() to read.
    }

    /**
     * Makes {@code sessionId} the current session, the one the chat restores and continues.
     *
     * @throws IOException when the {@code .current-session-id} file cannot be written
     */
    public void setCurrentSessionId(@Nullable String basePath, @NotNull String sessionId) throws IOException {
        File idFile = currentSessionIdFile(basePath);
        Files.createDirectories(idFile.getParentFile().toPath());
        Files.writeString(idFile.toPath(), sessionId, StandardCharsets.UTF_8);
    }

    /**
     * Deletes the {@code .current-session-id} file so the next call generates a fresh UUID.
     */
    public void resetCurrentSessionId(@Nullable String basePath) {
        File sessionIdFile = currentSessionIdFile(basePath);
        try {
            Files.deleteIfExists(sessionIdFile.toPath());
        } catch (IOException e) {
            LOG.warn("Could not delete current-session-id file", e);
        }
    }

    public void branchCurrentSession() {
        LOG.warn("branchCurrentSession: branch not yet supported with SQLite storage");
    }

    // ── Utilities ────────────────────────────────────────────────────────────

    static String truncateSessionName(@NotNull String promptText) {
        String name = promptText.replaceAll("\\s+", " ").trim();
        if (name.length() <= MAX_SESSION_NAME_LENGTH) return name;
        return name.substring(0, MAX_SESSION_NAME_LENGTH - 1) + "…";
    }

    /**
     * Loads all entries for a single turn by its turn ID.
     */
    @NotNull
    public List<EntryData> loadTurnEntries(@NotNull String turnId) {
        ConversationReader reader = getOrCreateReader();
        if (reader == null) return List.of();
        return reader.loadTurnEntries(turnId);
    }

    /**
     * Returns adjacent turn IDs for a session relative to a reference turn.
     * Negative count = earlier turns, positive = later turns.
     */
    @NotNull
    public List<String> loadAdjacentTurnIds(@NotNull String sessionId,
                                            @NotNull String referenceTurnId, int count) {
        ConversationReader reader = getOrCreateReader();
        if (reader == null) return List.of();
        return reader.loadAdjacentTurnIds(sessionId, referenceTurnId, count);
    }

    public void enrichToolCallStats(@NotNull ToolCallStatsEnrichment stats) {
        ConversationWriter writer = getOrCreateWriter();
        if (writer == null) return;
        writer.enrichToolCallStats(stats);
    }

    /**
     * Marks a tool-call event as non-MCP (ACP-only) if it was previously unknown (NULL).
     * Called when ACP completes a tool call that was never correlated with an MCP execution.
     * Best-effort — silently returns if the writer is unavailable.
     */
    public void markToolCallNonMcp(@NotNull String eventId) {
        ConversationWriter writer = getOrCreateWriter();
        if (writer == null) return;
        writer.markToolCallNonMcp(eventId);
    }

    /**
     * Records hook execution stages for a tool call.
     * Best-effort — silently returns if the writer is unavailable.
     */
    public void recordHookStages(@NotNull String toolEventId,
                                 @NotNull List<HookStageResult> stages) {
        ConversationWriter writer = getOrCreateWriter();
        if (writer == null) return;
        writer.recordHookStages(toolEventId, stages);
    }

    @Override
    public void dispose() {
        awaitPendingSave(3_000);
        ConversationWriter writer = conversationWriter;
        if (writer != null) {
            writer.close();
        }
    }

    // ── Private ──────────────────────────────────────────────────────────────

    @Nullable
    private ConversationWriter getOrCreateWriter() {
        ConversationWriter local = conversationWriter;
        if (local != null) return local;
        synchronized (this) {
            if (conversationWriter != null) return conversationWriter;
            if (project == null) return null;
            ConversationDatabase db = ConversationDatabase.getInstance(project);
            if (!db.isReady()) {
                try {
                    db.initialize();
                } catch (Exception e) {
                    LOG.debug(DB_INIT_FAILED + e.getMessage());
                    return null;
                }
            }
            conversationWriter = new ConversationWriter(db);
            return conversationWriter;
        }
    }

    @Nullable
    private ConversationReader getOrCreateReader() {
        ConversationReader local = conversationReader;
        if (local != null) return local;
        synchronized (this) {
            if (conversationReader != null) return conversationReader;
            if (project == null) return null;
            ConversationDatabase db = ConversationDatabase.getInstance(project);
            if (!db.isReady()) {
                try {
                    db.initialize();
                } catch (Exception e) {
                    LOG.debug(DB_INIT_FAILED + e.getMessage());
                    return null;
                }
            }
            conversationReader = new ConversationReader(db);
            return conversationReader;
        }
    }

    @NotNull
    @SuppressWarnings("deprecation")
    private File currentSessionIdFile(@Nullable String basePath) {
        if (project != null) {
            // Production path: use the configured storage root via ExportUtils
            return new File(ExportUtils.sessionsDir(project), CURRENT_SESSION_FILE);
        }
        // Test path (project == null): fall back to legacy basePath-based resolution
        return new File(ExportUtils.sessionsDir(basePath), CURRENT_SESSION_FILE);
    }

    private static long parseIsoToEpochMillis(@Nullable String isoTimestamp) {
        if (isoTimestamp == null || isoTimestamp.isEmpty()) return 0;
        try {
            return Instant.parse(isoTimestamp).toEpochMilli();
        } catch (Exception e) {
            return 0;
        }
    }
}
