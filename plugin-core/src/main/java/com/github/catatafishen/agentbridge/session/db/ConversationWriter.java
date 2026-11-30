package com.github.catatafishen.agentbridge.session.db;

import com.github.catatafishen.agentbridge.bridge.ContextFileRef;
import com.github.catatafishen.agentbridge.bridge.EntryData;
import com.github.catatafishen.agentbridge.bridge.FileRef;
import com.github.catatafishen.agentbridge.services.hooks.HookStageResult;
import com.intellij.openapi.diagnostic.Logger;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Maps {@link EntryData} batches to rows in the {@link ConversationDatabase}.
 *
 * <p>This is the single write path into the SQLite conversation history. During
 * Phase 1 of the JSONL→SQLite migration the writer runs in parallel with the
 * existing JSONL writes; once Phase 3 disables JSONL the writer becomes the
 * primary store.
 *
 * <p>Mapping rules (one row per {@link EntryData} subtype, joined to a parent
 * {@code events} row when applicable):
 * <ul>
 *   <li>{@link EntryData.Prompt} → opens a new {@code turns} row and becomes
 *       the "current turn" for the session.</li>
 *   <li>{@link EntryData.Text}/{@code Thinking}/{@code ToolCall}/{@code SubAgent}
 *       /{@code Nudge} (sent only) → append an {@code events} row plus the
 *       matching subtype row, linked to the current turn (or {@code NULL} for
 *       standalone tool calls).</li>
 *   <li>{@link EntryData.TurnStats} → finalises the current turn:
 *       fills in {@code ended_at} + totals, and inserts {@code commits} rows
 *       for any git hashes recorded.</li>
 *   <li>{@link EntryData.ContextFiles} → inserts {@code turn_context_files}
 *       rows for the current turn.</li>
 *   <li>{@link EntryData.Status}/{@code SessionSeparator} → ignored (UI-only,
 *       not part of the schema).</li>
 * </ul>
 *
 * <p>All write methods are best-effort: SQL failures are logged at WARN and
 * never propagate, mirroring the JSONL writer's behaviour. The writer is
 * thread-safe — every public entry point synchronises on the connection.
 */
public final class ConversationWriter implements AutoCloseable {

    private static final Logger LOG = Logger.getInstance(ConversationWriter.class);

    /**
     * {@code sub_agent_children.child_type} values; also read back by {@link ConversationReader}.
     */
    static final String SUB_AGENT_CHILD_TEXT = "text";
    static final String SUB_AGENT_CHILD_THINKING = "thinking";
    static final String SUB_AGENT_CHILD_TOOL_CALL = "tool_call";

    static final int MAX_PENDING_HOOK_EVENTS = 256;
    static final int MAX_PENDING_HOOK_STAGES_PER_EVENT = 32;
    static final int MAX_PENDING_TOOL_STATS = 256;

    private static final String INSERT_CONTEXT_FILE_SQL =
        "INSERT INTO turn_context_files (turn_id, file_name, file_path, file_line) VALUES (?, ?, ?, ?)";

    private final ConversationDatabase database;

    /**
     * Per-session cursor: tracks the most recently opened turn for sequencing.
     */
    private final Map<String, SessionCursor> cursors = new HashMap<>();
    // MCP metadata can arrive before the ACP tool-call entry is committed. Insertion order
    // supports deterministic eviction when orphaned parent IDs never reach the database.
    private final Map<String, List<HookStageResult>> pendingHookStages = new LinkedHashMap<>();
    private final Map<String, ToolCallStatsEnrichment> pendingToolCallStats = new LinkedHashMap<>();
    private boolean closed;

    public ConversationWriter(@NotNull ConversationDatabase database) {
        this.database = database;
    }

    /**
     * Records a batch of entries appended to {@code sessionId} in writer order.
     *
     * @param sessionId session UUID (matches JSONL session id)
     * @param agentName display name of the writing agent (e.g. "GitHub Copilot")
     * @param clientId  ACP client identifier (e.g. "copilot", "opencode"); may be empty
     * @param entries   batch of entries in chronological order
     * @return {@code true} when the transaction committed, or {@code false} when it could not be written
     */
    public boolean recordEntries(
        @NotNull String sessionId,
        @NotNull String agentName,
        @NotNull String clientId,
        @NotNull List<EntryData> entries
    ) {
        synchronized (database) {
            if (entries.isEmpty()) return true;
            Connection conn = database.getConnection();
            if (conn == null) {
                LOG.warn("ConversationDatabase not initialised — failed to write "
                    + entries.size() + " entries");
                return false;
            }
            try {
                writeEntriesInTransaction(conn, sessionId, agentName, clientId, entries);
                flushPendingToolCallStats(conn, entries);
                flushPendingHookStages(conn, entries);
                return true;
            } catch (SQLException e) {
                LOG.warn("ConversationWriter: failed to record " + entries.size()
                    + " entries for session " + sessionId, e);
                return false;
            } catch (IllegalArgumentException e) {
                LOG.error("ConversationWriter: invalid entry data for session " + sessionId
                    + " — " + e.getMessage(), e);
                return false;
            }
        }
    }

    private void writeEntriesInTransaction(
        @NotNull Connection conn,
        @NotNull String sessionId,
        @NotNull String agentName,
        @NotNull String clientId,
        @NotNull List<EntryData> entries
    ) throws SQLException {
        String startedAt = extractStartedAtOrNull(entries);
        if (startedAt == null && !sessionExists(conn, sessionId)) {
            throw new IllegalArgumentException(
                "None of the " + entries.size() + " entries carry a timestamp"
                    + " — cannot determine session start time");
        }
        conn.setAutoCommit(false);
        try {
            // ensureSession uses INSERT OR IGNORE: if the session already exists, startedAt is
            // irrelevant. Only pass a real timestamp when one is available.
            if (startedAt != null) {
                ensureSession(conn, sessionId, agentName, clientId, startedAt);
            }
            for (EntryData entry : entries) {
                writeEntry(conn, sessionId, clientId, entry);
            }
            updateSessionEndedAt(conn, sessionId);
            conn.commit();
        } catch (SQLException | IllegalArgumentException e) {
            conn.rollback();
            throw e;
        } finally {
            conn.setAutoCommit(true);
        }
    }

    private static boolean sessionExists(@NotNull Connection conn, @NotNull String sessionId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM sessions WHERE id = ? LIMIT 1")) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    // ── Per-entry mapping ─────────────────────────────────────────────────────

    private void writeEntry(
        @NotNull Connection conn,
        @NotNull String sessionId,
        @NotNull String clientId,
        @NotNull EntryData entry
    ) throws SQLException {
        if (entry instanceof EntryData.Prompt p) {
            openTurn(conn, sessionId, p);
        } else if (entry instanceof EntryData.Text t) {
            insertEvent(conn, sessionId, t.getEntryId(), SUB_AGENT_CHILD_TEXT, t.getTimestamp(),
                t.getAgent(), t.getModel());
            insertSubtype(conn,
                "INSERT OR IGNORE INTO text_events (event_id, content) VALUES (?, ?)",
                t.getEntryId(), t.getRaw());
        } else if (entry instanceof EntryData.Thinking th) {
            insertEvent(conn, sessionId, th.getEntryId(), SUB_AGENT_CHILD_THINKING, th.getTimestamp(),
                th.getAgent(), th.getModel());
            insertSubtype(conn,
                "INSERT OR IGNORE INTO thinking_events (event_id, content) VALUES (?, ?)",
                th.getEntryId(), th.getRaw());
        } else if (entry instanceof EntryData.ToolCall tc) {
            insertEvent(conn, sessionId, tc.getEntryId(), SUB_AGENT_CHILD_TOOL_CALL, tc.getTimestamp(),
                tc.getAgent(), tc.getModel());
            insertToolCall(conn, tc, clientId);
        } else if (entry instanceof EntryData.SubAgent sa) {
            insertEvent(conn, sessionId, sa.getEntryId(), "sub_agent", sa.getTimestamp(),
                sa.getAgent(), sa.getModel());
            insertSubAgent(conn, sa);
            insertSubAgentChildren(conn, sa.getEntryId(), sa.getChildren());
        } else if (entry instanceof EntryData.Nudge n) {
            writeNudge(conn, sessionId, n);
        } else if (entry instanceof EntryData.TurnStats ts) {
            finaliseTurn(conn, sessionId, ts);
        } else if (entry instanceof EntryData.ContextFiles cf) {
            insertContextFiles(conn, sessionId, cf.getFiles());
        }
        // Status / SessionSeparator are intentionally not persisted (UI markers only).
    }

    private void writeNudge(@NotNull Connection conn, @NotNull String sessionId,
                            @NotNull EntryData.Nudge n) throws SQLException {
        // Only persist sent nudges (pending nudges are transient UI state).
        if (!n.getSent()) return;
        insertEvent(conn, sessionId, n.getEntryId(), "nudge", n.getTimestamp(), "", "");
        insertSubtype(conn,
            "INSERT OR IGNORE INTO nudge_events (event_id, text, nudge_id, source) VALUES (?, ?, ?, ?)",
            n.getEntryId(), n.getText(), n.getId(), n.getSource().getSerialized());
    }

    // ── Sessions ──────────────────────────────────────────────────────────────

    private void ensureSession(
        @NotNull Connection conn,
        @NotNull String sessionId,
        @NotNull String agentName,
        @NotNull String clientId,
        @NotNull String startedAt
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
            "INSERT OR IGNORE INTO sessions (id, agent_name, client_id, started_at) VALUES (?, ?, ?, ?)")) {
            ps.setString(1, sessionId);
            ps.setString(2, agentName);
            ps.setString(3, clientId);
            ps.setString(4, startedAt);
            ps.executeUpdate();
        }
    }

    private void updateSessionEndedAt(@NotNull Connection conn, @NotNull String sessionId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
            UPDATE sessions
               SET ended_at = (
                     SELECT MAX(COALESCE(t.ended_at, t.started_at))
                     FROM turns t
                     WHERE t.session_id = ?
                   )
             WHERE id = ?
            """)) {
            ps.setString(1, sessionId);
            ps.setString(2, sessionId);
            ps.executeUpdate();
        }
    }

    // ── Turns ─────────────────────────────────────────────────────────────────

    private void openTurn(
        @NotNull Connection conn,
        @NotNull String sessionId,
        @NotNull EntryData.Prompt prompt
    ) throws SQLException {
        String turnId = prompt.getEntryId();
        String startedAt = prompt.getTimestamp();
        if (startedAt.isEmpty()) {
            throw new IllegalArgumentException(
                "Prompt entry has no timestamp — cannot determine turn start time: id=" + turnId);
        }
        String storedTurnId = insertOrResolveConflict(conn, sessionId, turnId, prompt.getText(), startedAt);
        updateSessionDisplayName(conn, sessionId, prompt.getText());
        SessionCursor cursor = cursors.computeIfAbsent(sessionId, k -> new SessionCursor());
        cursor.turnId = storedTurnId;
        cursor.sequenceNum = 0;

        List<ContextFileRef> contextFiles = prompt.getContextFiles();
        if (contextFiles != null && !contextFiles.isEmpty()) {
            insertPromptContextFiles(conn, storedTurnId, contextFiles);
        }
    }

    /**
     * Inserts a turn row, detecting cross-session ID collisions.
     * Returns the turn ID that was ultimately stored (may differ from {@code desiredId}
     * if a genuine collision was found and a fresh UUID was generated).
     */
    private String insertOrResolveConflict(
        @NotNull Connection conn,
        @NotNull String sessionId,
        @NotNull String desiredId,
        @Nullable String promptText,
        @NotNull String startedAt
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
            "INSERT OR IGNORE INTO turns (id, session_id, prompt_text, started_at) VALUES (?, ?, ?, ?)")) {
            ps.setString(1, desiredId);
            ps.setString(2, sessionId);
            ps.setString(3, promptText);
            ps.setString(4, startedAt);
            ps.executeUpdate();
            if (ps.getUpdateCount() > 0) {
                return desiredId; // inserted successfully, no collision
            }
        }
        // INSERT was ignored — check if existing row belongs to our session
        try (PreparedStatement check = conn.prepareStatement(
            "SELECT id FROM turns WHERE id = ? AND session_id = ?")) {
            check.setString(1, desiredId);
            check.setString(2, sessionId);
            try (java.sql.ResultSet rs = check.executeQuery()) {
                if (rs.next()) {
                    return desiredId; // our own row — idempotent re-insert, safe
                }
            }
        }
        // Genuine cross-session collision — generate a fresh UUID
        String newId = java.util.UUID.randomUUID().toString();
        try (PreparedStatement ps2 = conn.prepareStatement(
            "INSERT INTO turns (id, session_id, prompt_text, started_at) VALUES (?, ?, ?, ?)")) {
            ps2.setString(1, newId);
            ps2.setString(2, sessionId);
            ps2.setString(3, promptText);
            ps2.setString(4, startedAt);
            ps2.executeUpdate();
        }
        return newId;
    }

    /**
     * Sets the session display_name from the first prompt text (only if currently NULL).
     */
    private void updateSessionDisplayName(
        @NotNull Connection conn,
        @NotNull String sessionId,
        @Nullable String promptText
    ) throws SQLException {
        if (promptText == null || promptText.isBlank()) return;
        String truncated = promptText.length() > 60 ? promptText.substring(0, 60) : promptText;
        try (PreparedStatement ps = conn.prepareStatement(
            "UPDATE sessions SET display_name = ? WHERE id = ? AND display_name IS NULL")) {
            ps.setString(1, truncated);
            ps.setString(2, sessionId);
            ps.executeUpdate();
        }
    }

    /**
     * Names the session with an agent's {@code session_info_update} title, replacing the first-prompt name, while
     * the session has at most one turn. A later title comes from an agent session started mid-conversation, which
     * titles the prompt it started on rather than the conversation.
     */
    public void updateSessionTitle(@NotNull String sessionId, @NotNull String title) {
        if (title.isBlank()) return;
        synchronized (database) {
            Connection conn = database.getConnection();
            if (conn == null) return;
            try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE sessions SET display_name = ?1 WHERE id = ?2"
                    + " AND (SELECT COUNT(*) FROM turns WHERE session_id = ?2) <= 1")) {
                ps.setString(1, title);
                ps.setString(2, sessionId);
                if (ps.executeUpdate() == 0) {
                    LOG.debug("ConversationWriter: kept the name of " + sessionId + " instead of title \"" + title + "\"");
                }
            } catch (SQLException e) {
                LOG.warn("ConversationWriter: failed to update session title for " + sessionId, e);
            }
        }
    }

    private void finaliseTurn(
        @NotNull Connection conn,
        @NotNull String sessionId,
        @NotNull EntryData.TurnStats stats
    ) throws SQLException {
        String turnId = resolveTurnId(stats.getTurnId(), sessionId);
        if (turnId == null) return;
        updateTurnTotals(conn, turnId, stats);
        insertCommitHashes(conn, turnId, stats.getCommitHashes());
    }

    @Nullable
    private String resolveTurnId(@Nullable String explicitTurnId, @NotNull String sessionId) {
        if (explicitTurnId != null && !explicitTurnId.isEmpty()) {
            return explicitTurnId;
        }
        SessionCursor cursor = cursors.get(sessionId);
        return (cursor != null) ? cursor.turnId : null;
    }

    private void updateTurnTotals(
        @NotNull Connection conn,
        @NotNull String turnId,
        @NotNull EntryData.TurnStats stats
    ) throws SQLException {
        String endedAt = stats.getTimestamp();
        if (endedAt.isEmpty()) {
            throw new IllegalArgumentException(
                "TurnStats entry has no timestamp — cannot set turn end time: turnId=" + turnId);
        }
        try (PreparedStatement ps = conn.prepareStatement("""
            UPDATE turns SET
                ended_at            = COALESCE(?, ended_at),
                model               = COALESCE(?, model),
                token_multiplier    = COALESCE(?, token_multiplier),
                input_tokens        = ?,
                output_tokens       = ?,
                cost_usd            = ?,
                duration_ms         = ?,
                tool_call_count     = ?,
                lines_added         = ?,
                lines_removed       = ?,
                git_branch_at_start = COALESCE(git_branch_at_start, ?),
                git_branch_at_end   = COALESCE(git_branch_at_end, ?),
                git_commit_at_start = COALESCE(git_commit_at_start, ?),
                git_commit_at_end   = COALESCE(git_commit_at_end, ?)
            WHERE id = ?
            """)) {
            ps.setString(1, endedAt);
            ps.setString(2, emptyToNull(stats.getModel()));
            setMultiplier(ps, 3, stats.getMultiplier());
            ps.setLong(4, stats.getInputTokens());
            ps.setLong(5, stats.getOutputTokens());
            ps.setDouble(6, stats.getCostUsd());
            ps.setLong(7, stats.getDurationMs());
            ps.setInt(8, stats.getToolCallCount());
            ps.setInt(9, stats.getLinesAdded());
            ps.setInt(10, stats.getLinesRemoved());
            ps.setString(11, stats.getGitBranchAtStart());
            ps.setString(12, stats.getGitBranchAtEnd());
            ps.setString(13, emptyToNull(stats.getGitCommitAtStart()));
            ps.setString(14, emptyToNull(stats.getGitCommitAtEnd()));
            ps.setString(15, turnId);
            ps.executeUpdate();
        }
    }

    private static void setMultiplier(@NotNull PreparedStatement ps, int index,
                                      @Nullable String multiplier) throws SQLException {
        if (multiplier == null || multiplier.isEmpty()) {
            ps.setNull(index, Types.REAL);
            return;
        }
        try {
            ps.setDouble(index, Double.parseDouble(multiplier));
        } catch (NumberFormatException e) {
            ps.setNull(index, Types.REAL);
        }
    }

    private void insertCommitHashes(
        @NotNull Connection conn,
        @NotNull String turnId,
        @Nullable List<String> hashes
    ) throws SQLException {
        if (hashes == null || hashes.isEmpty()) return;
        try (PreparedStatement ps = conn.prepareStatement(
            "INSERT OR IGNORE INTO commits (turn_id, commit_hash) VALUES (?, ?)")) {
            ps.setString(1, turnId);
            for (String hash : hashes) {
                if (hash == null || hash.isEmpty()) continue;
                ps.setString(2, hash);
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    // ── Events + subtypes ─────────────────────────────────────────────────────

    private void insertEvent(
        @NotNull Connection conn,
        @NotNull String sessionId,
        @NotNull String eventId,
        @NotNull String eventType,
        @NotNull String timestamp,
        @NotNull String agentName,
        @NotNull String model
    ) throws SQLException {
        if (timestamp.isEmpty()) {
            throw new IllegalArgumentException(
                "Event has no timestamp: id=" + eventId + " type=" + eventType);
        }
        SessionCursor cursor = cursors.computeIfAbsent(sessionId, k -> new SessionCursor());
        int seq = cursor.nextSequence();
        try (PreparedStatement ps = conn.prepareStatement(
            "INSERT OR IGNORE INTO events "
                + "(id, turn_id, sequence_num, event_type, agent_name, model, timestamp) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, eventId);
            if (cursor.turnId == null) {
                ps.setNull(2, Types.VARCHAR);
            } else {
                ps.setString(2, cursor.turnId);
            }
            ps.setInt(3, seq);
            ps.setString(4, eventType);
            ps.setString(5, emptyToNull(agentName));
            ps.setString(6, emptyToNull(model));
            ps.setString(7, timestamp);
            ps.executeUpdate();
        }
    }

    private void insertSubtype(
        @NotNull Connection conn,
        @NotNull String sql,
        @NotNull String... params
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setString(i + 1, params[i]);
            }
            ps.executeUpdate();
        }
    }

    private void insertToolCall(
        @NotNull Connection conn,
        @NotNull EntryData.ToolCall tc,
        @NotNull String clientId
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
            INSERT OR IGNORE INTO tool_call_events (
                event_id, tool_name, tool_kind, client_id, category,
                arguments, result, status, file_path, auto_denied, denial_reason,
                input_size_bytes, output_size_bytes, duration_ms, is_mcp, display_name
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """)) {
            ps.setString(1, tc.getEntryId());
            ps.setString(2, canonicalToolName(tc));
            ps.setString(3, tc.getKind());
            ps.setString(4, emptyToNull(clientId));
            // category mirrors tool_kind initially; enrichToolCallStats overwrites with
            // the authoritative value from the ToolDefinition on MCP completion.
            ps.setString(5, tc.getKind());
            ps.setString(6, tc.getArguments());
            ps.setString(7, tc.getResult());
            ps.setString(8, tc.getStatus());
            ps.setString(9, tc.getFilePath());
            ps.setInt(10, tc.getAutoDenied() ? 1 : 0);
            ps.setString(11, tc.getDenialReason());
            // Stat fields: populated by onMcpCompleted when it fires before the 30s-throttled
            // INSERT (Path 1). If INSERT races ahead, enrichToolCallStats UPDATE fills them in
            // afterwards (Path 2). Both paths use record.recordId as the stable DB event_id.
            ps.setLong(12, tc.getInputSizeBytes());
            ps.setLong(13, tc.getOutputSizeBytes());
            ps.setLong(14, tc.getDurationMs()); // column is NOT NULL DEFAULT 0; 0 = not yet measured
            Boolean isMcp = tc.isMcp();
            if (isMcp != null) {
                ps.setInt(15, isMcp ? 1 : 0);
            } else if (tc.getPluginTool() != null) {
                // pluginTool set = ACP↔MCP correlation confirmed before flush.
                ps.setInt(15, 1);
            } else {
                ps.setNull(15, Types.INTEGER);
            }
            // ACP title is always a display string — store it as display_name on initial insert.
            ps.setString(16, tc.getTitle());
            ps.executeUpdate();
        }
    }

    /**
     * Returns the canonical tool name for DB storage: uses pluginTool when available (confirms
     * MCP correlation), then acpName (canonical ACP name: MCP name for bridged tools, kind for
     * native tools). Falls back to stripping known MCP prefixes from the title (for legacy data
     * that predates acpName). Titles without a known prefix are returned as-is.
     */
    @NotNull
    private static String canonicalToolName(@NotNull EntryData.ToolCall tc) {
        if (tc.getPluginTool() != null) return tc.getPluginTool();
        if (tc.getAcpName() != null) return tc.getAcpName();
        return stripKnownMcpPrefix(tc.getTitle());
    }

    private static final String[] KNOWN_MCP_PREFIXES = {
        "agentbridge-", "agentbridge_", "mcp_agentbridge_", "@agentbridge/"
    };

    /**
     * Strips known MCP server prefixes from a title. Only strips prefixes that
     * unambiguously identify an MCP tool — arbitrary dashes in human-readable
     * descriptions are left intact.
     */
    @NotNull
    private static String stripKnownMcpPrefix(@NotNull String title) {
        for (String prefix : KNOWN_MCP_PREFIXES) {
            if (title.startsWith(prefix)) {
                return title.substring(prefix.length());
            }
        }
        return title;
    }

    private void insertSubAgent(
        @NotNull Connection conn,
        @NotNull EntryData.SubAgent sa
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
            INSERT OR IGNORE INTO sub_agent_events (
                event_id, agent_type, description, prompt_text, result_text,
                status, call_id, auto_denied, denial_reason
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """)) {
            ps.setString(1, sa.getEntryId());
            ps.setString(2, sa.getAgentType());
            ps.setString(3, sa.getDescription());
            ps.setString(4, sa.getPrompt());
            ps.setString(5, sa.getResult());
            ps.setString(6, sa.getStatus());
            ps.setString(7, sa.getCallId());
            ps.setInt(8, sa.getAutoDenied() ? 1 : 0);
            ps.setString(9, sa.getDenialReason());
            ps.executeUpdate();
        }
    }

    /**
     * Writes the conversation inside a sub-agent that is already in the database. A sub-agent
     * is usually persisted before its transcript is known, so the transcript arrives separately.
     *
     * <p>If the sub-agent row has not been written yet this does nothing and returns {@code false}:
     * the children are then written together with the sub-agent itself by {@link #recordEntries}.
     * The children replace any written before, so a later, fuller transcript (the client's own, or
     * text recorded after an earlier write) wins, and writing the same list twice changes nothing.
     *
     * @return {@code true} when the children are in the database after this call
     */
    public boolean recordSubAgentChildren(
        @NotNull String subAgentEventId,
        @NotNull List<EntryData> children
    ) {
        synchronized (database) {
            if (closed || children.isEmpty()) return false;
            Connection conn = database.getConnection();
            if (conn == null) return false;
            try {
                if (!subAgentEventExists(conn, subAgentEventId)) return false;
                replaceSubAgentChildrenInTransaction(conn, subAgentEventId, children);
                return true;
            } catch (SQLException e) {
                LOG.warn("ConversationWriter: failed to record " + children.size()
                    + " sub-agent children for " + subAgentEventId, e);
                return false;
            }
        }
    }

    private static void replaceSubAgentChildrenInTransaction(
        @NotNull Connection conn,
        @NotNull String subAgentEventId,
        @NotNull List<EntryData> children
    ) throws SQLException {
        conn.setAutoCommit(false);
        try {
            try (PreparedStatement ps = conn.prepareStatement(
                "DELETE FROM sub_agent_children WHERE sub_agent_event_id = ?")) {
                ps.setString(1, subAgentEventId);
                ps.executeUpdate();
            }
            insertSubAgentChildren(conn, subAgentEventId, children);
            conn.commit();
        } catch (SQLException e) {
            conn.rollback();
            throw e;
        } finally {
            conn.setAutoCommit(true);
        }
    }

    private static boolean subAgentEventExists(
        @NotNull Connection conn, @NotNull String eventId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
            "SELECT 1 FROM sub_agent_events WHERE event_id = ? LIMIT 1")) {
            ps.setString(1, eventId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static void insertSubAgentChildren(
        @NotNull Connection conn,
        @NotNull String subAgentEventId,
        @NotNull List<EntryData> children
    ) throws SQLException {
        if (children.isEmpty()) return;
        try (PreparedStatement ps = conn.prepareStatement("""
            INSERT OR IGNORE INTO sub_agent_children (
                id, sub_agent_event_id, sequence_num, child_type, timestamp, agent_name, model,
                content, tool_name, tool_kind, arguments, result, status
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """)) {
            for (int i = 0; i < children.size(); i++) {
                if (bindSubAgentChild(ps, subAgentEventId, i, children.get(i))) {
                    ps.addBatch();
                }
            }
            ps.executeBatch();
        }
    }

    /**
     * Binds one child to the insert statement; returns {@code false} (and logs) for entry types a
     * sub-agent transcript is not expected to contain.
     */
    private static boolean bindSubAgentChild(
        @NotNull PreparedStatement ps,
        @NotNull String subAgentEventId,
        int sequence,
        @NotNull EntryData child
    ) throws SQLException {
        ps.setString(1, child.getEntryId());
        ps.setString(2, subAgentEventId);
        ps.setInt(3, sequence);
        ps.setString(5, emptyToNull(child.getTimestamp()));
        for (int column = 6; column <= 13; column++) {
            ps.setNull(column, Types.VARCHAR);
        }
        switch (child) {
            case EntryData.Text t -> {
                ps.setString(4, SUB_AGENT_CHILD_TEXT);
                ps.setString(6, emptyToNull(t.getAgent()));
                ps.setString(7, emptyToNull(t.getModel()));
                ps.setString(8, t.getRaw());
            }
            case EntryData.Thinking th -> {
                ps.setString(4, SUB_AGENT_CHILD_THINKING);
                ps.setString(6, emptyToNull(th.getAgent()));
                ps.setString(7, emptyToNull(th.getModel()));
                ps.setString(8, th.getRaw());
            }
            case EntryData.ToolCall tc -> {
                ps.setString(4, SUB_AGENT_CHILD_TOOL_CALL);
                ps.setString(6, emptyToNull(tc.getAgent()));
                ps.setString(7, emptyToNull(tc.getModel()));
                ps.setString(9, tc.getTitle());
                ps.setString(10, tc.getKind());
                ps.setString(11, tc.getArguments());
                ps.setString(12, tc.getResult());
                ps.setString(13, tc.getStatus());
            }
            default -> {
                LOG.warn("ConversationWriter: skipping unsupported sub-agent child "
                    + child.getClass().getSimpleName() + " " + child.getEntryId());
                return false;
            }
        }
        return true;
    }

    private void insertContextFiles(
        @NotNull Connection conn,
        @NotNull String sessionId,
        @NotNull List<FileRef> files
    ) throws SQLException {
        SessionCursor cursor = cursors.get(sessionId);
        if (cursor == null || cursor.turnId == null) return;
        if (files.isEmpty()) return;
        String turnId = cursor.turnId;
        try (PreparedStatement ps = conn.prepareStatement(INSERT_CONTEXT_FILE_SQL)) {
            ps.setString(1, turnId);
            ps.setInt(4, 0);
            for (FileRef ref : files) {
                ps.setString(2, ref.getName());
                ps.setString(3, ref.getPath());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private void insertPromptContextFiles(
        @NotNull Connection conn,
        @NotNull String turnId,
        @NotNull List<ContextFileRef> files
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(INSERT_CONTEXT_FILE_SQL)) {
            ps.setString(1, turnId);
            for (ContextFileRef ref : files) {
                ps.setString(2, ref.getName());
                ps.setString(3, ref.getPath());
                ps.setInt(4, ref.getLine());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    // ── MCP stats enrichment + hook executions ─────────────────────────────────

    public void enrichToolCallStats(@NotNull ToolCallStatsEnrichment stats) {
        synchronized (database) {
            if (closed) return;
            Connection conn = database.getConnection();
            if (conn == null) return;
            try {
                if (!applyToolCallStats(conn, stats)) {
                    bufferPendingToolCallStats(stats);
                }
            } catch (SQLException e) {
                LOG.warn("ConversationWriter: failed to enrich stats for event " + stats.dbEventId(), e);
            }
        }
    }

    private static boolean applyToolCallStats(
        @NotNull Connection conn,
        @NotNull ToolCallStatsEnrichment stats
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
            UPDATE tool_call_events SET
                input_size_bytes  = ?,
                output_size_bytes = ?,
                duration_ms       = ?,
                success           = ?,
                error_message     = COALESCE(?, error_message),
                category          = COALESCE(?, category),
                display_name      = COALESCE(?, display_name),
                plugin_version    = COALESCE(?, plugin_version),
                file_path         = COALESCE(?, file_path),
                is_mcp            = 1
            WHERE event_id = ?
            """)) {
            ps.setLong(1, stats.inputSizeBytes());
            ps.setLong(2, stats.outputSizeBytes());
            ps.setLong(3, stats.durationMs());
            ps.setInt(4, stats.success() ? 1 : 0);
            ps.setString(5, stats.errorMessage());
            ps.setString(6, stats.category());
            ps.setString(7, stats.displayName());
            ps.setString(8, stats.pluginVersion());
            ps.setString(9, stats.filePath());
            ps.setString(10, stats.dbEventId());
            return ps.executeUpdate() > 0;
        }
    }

    private void bufferPendingToolCallStats(@NotNull ToolCallStatsEnrichment stats) {
        String eventId = stats.dbEventId();
        if (!pendingToolCallStats.containsKey(eventId)
            && pendingToolCallStats.size() >= MAX_PENDING_TOOL_STATS) {
            Iterator<String> oldest = pendingToolCallStats.keySet().iterator();
            if (oldest.hasNext()) {
                oldest.next();
                oldest.remove();
            }
        }
        pendingToolCallStats.put(eventId, stats);
    }

    public void markToolCallNonMcp(@NotNull String eventId) {
        synchronized (database) {
            Connection conn = database.getConnection();
            if (conn == null) return;
            try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE tool_call_events SET is_mcp = 0 WHERE event_id = ? AND is_mcp IS NULL")) {
                ps.setString(1, eventId);
                ps.executeUpdate();
            } catch (SQLException e) {
                LOG.warn("ConversationWriter: failed to mark non-MCP for event " + eventId, e);
            }
        }
    }

    public void markToolCallMcp(@NotNull String eventId) {
        synchronized (database) {
            Connection conn = database.getConnection();
            if (conn == null) return;
            try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE tool_call_events SET is_mcp = 1 WHERE event_id = ?")) {
                ps.setString(1, eventId);
                ps.executeUpdate();
            } catch (SQLException e) {
                LOG.warn("ConversationWriter: failed to mark MCP for event " + eventId, e);
            }
        }
    }

    /**
     * Writes the current content of text and thinking entries that were saved while still being streamed;
     * {@link #recordEntries} inserts with {@code INSERT OR IGNORE} and never rewrites them. Other entry types
     * are ignored; an entry not saved yet is left alone (0 rows affected), since its insert writes its content.
     *
     * @return {@code false} when the update could not be written
     */
    public boolean updateStreamedContent(@NotNull List<EntryData> entries) {
        synchronized (database) {
            Connection conn = database.getConnection();
            if (conn == null) {
                LOG.warn("ConversationDatabase not initialised — failed to update " + entries.size()
                    + " streamed entries");
                return false;
            }
            try (PreparedStatement text = conn.prepareStatement(
                "UPDATE text_events SET content = ? WHERE event_id = ?");
                 PreparedStatement thinking = conn.prepareStatement(
                     "UPDATE thinking_events SET content = ? WHERE event_id = ?")) {
                for (EntryData entry : entries) {
                    if (entry instanceof EntryData.Text t) {
                        executeContentUpdate(text, t.getRaw(), t.getEntryId());
                    } else if (entry instanceof EntryData.Thinking th) {
                        executeContentUpdate(thinking, th.getRaw(), th.getEntryId());
                    }
                }
                return true;
            } catch (SQLException e) {
                LOG.warn("ConversationWriter: failed to update " + entries.size() + " streamed entries", e);
                return false;
            }
        }
    }

    private static void executeContentUpdate(
        @NotNull PreparedStatement ps, @NotNull String content, @NotNull String eventId
    ) throws SQLException {
        ps.setString(1, content);
        ps.setString(2, eventId);
        ps.executeUpdate();
    }

    /**
     * Updates a tool call's result and status in the database after completion.
     *
     * <p>This handles the case where the tool call was persisted early (before its result
     * arrived) via {@code INSERT OR IGNORE}. Without this UPDATE, the result would be lost
     * because the entry's position in the store is past {@code persistedEntryCount} and
     * re-insertion is silently ignored.
     *
     * <p>Safe to call even if the row doesn't exist yet (0 rows affected).
     */
    public void updateToolCallCompletion(
        @NotNull String eventId,
        @Nullable String result,
        @NotNull String status,
        boolean autoDenied,
        @Nullable String denialReason
    ) {
        synchronized (database) {
            Connection conn = database.getConnection();
            if (conn == null) return;
            try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE tool_call_events SET
                    result        = COALESCE(?, result),
                    status        = ?,
                    auto_denied   = CASE WHEN ? THEN 1 ELSE auto_denied END,
                    denial_reason = COALESCE(?, denial_reason)
                WHERE event_id = ?
                """)) {
                ps.setString(1, result);
                ps.setString(2, status);
                ps.setBoolean(3, autoDenied);
                ps.setString(4, denialReason);
                ps.setString(5, eventId);
                ps.executeUpdate();
            } catch (SQLException e) {
                LOG.warn("ConversationWriter: failed to update tool call completion for " + eventId, e);
            }
        }
    }

    /**
     * Updates a sub-agent's result and status in the database after completion.
     *
     * <p>Same rationale as {@link #updateToolCallCompletion} — sub-agent entries are often
     * persisted early (while still running) because their internal tool calls trigger
     * {@code appendNewEntries()}. When the sub-agent finally completes, the in-memory
     * mutation is not reflected in the DB without this explicit UPDATE.
     */
    public void updateSubAgentCompletion(
        @NotNull String eventId,
        @Nullable String result,
        @NotNull String status,
        boolean autoDenied,
        @Nullable String denialReason
    ) {
        synchronized (database) {
            Connection conn = database.getConnection();
            if (conn == null) return;
            try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE sub_agent_events SET
                    result_text   = COALESCE(?, result_text),
                    status        = ?,
                    auto_denied   = CASE WHEN ? THEN 1 ELSE auto_denied END,
                    denial_reason = COALESCE(?, denial_reason)
                WHERE event_id = ?
                """)) {
                ps.setString(1, result);
                ps.setString(2, status);
                ps.setBoolean(3, autoDenied);
                ps.setString(4, denialReason);
                ps.setString(5, eventId);
                ps.executeUpdate();
            } catch (SQLException e) {
                LOG.warn("ConversationWriter: failed to update sub-agent completion for " + eventId, e);
            }
        }
    }

    /**
     * Fills in a sub-agent's type, description and prompt after it was persisted without them (OpenCode
     * reveals them in a later tool_call_update). Null arguments keep the stored value. Safe to call
     * if the row does not exist yet (0 rows affected): the in-memory entry then already holds them.
     */
    public void updateSubAgentDetails(
        @NotNull String eventId,
        @Nullable String agentType,
        @Nullable String description,
        @Nullable String prompt
    ) {
        synchronized (database) {
            Connection conn = database.getConnection();
            if (conn == null) return;
            try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE sub_agent_events SET
                    agent_type = COALESCE(?, agent_type),
                    description = COALESCE(?, description),
                    prompt_text = COALESCE(?, prompt_text)
                WHERE event_id = ?
                """)) {
                ps.setString(1, agentType);
                ps.setString(2, description);
                ps.setString(3, prompt);
                ps.setString(4, eventId);
                ps.executeUpdate();
            } catch (SQLException e) {
                LOG.warn("ConversationWriter: failed to update sub-agent details for " + eventId, e);
            }
        }
    }

    public void recordHookStages(
        @NotNull String toolEventId,
        @NotNull List<HookStageResult> stages
    ) {
        synchronized (database) {
            if (closed || stages.isEmpty()) return;
            Connection conn = database.getConnection();
            if (conn == null) return;
            try {
                if (!toolCallEventExists(conn, toolEventId)) {
                    bufferPendingHookStages(toolEventId, stages);
                    return;
                }
                insertHookStages(conn, toolEventId, stages);
            } catch (SQLException e) {
                LOG.warn("ConversationWriter: failed to record hook stages for " + toolEventId, e);
            }
        }
    }

    private void bufferPendingHookStages(@NotNull String toolEventId,
                                         @NotNull List<HookStageResult> stages) {
        List<HookStageResult> pending = pendingHookStages.get(toolEventId);
        if (pending == null) {
            if (pendingHookStages.size() >= MAX_PENDING_HOOK_EVENTS) {
                Iterator<String> oldest = pendingHookStages.keySet().iterator();
                if (oldest.hasNext()) {
                    oldest.next();
                    oldest.remove();
                }
            }
            pending = new ArrayList<>();
            pendingHookStages.put(toolEventId, pending);
        }
        int remaining = MAX_PENDING_HOOK_STAGES_PER_EVENT - pending.size();
        if (remaining > 0) {
            pending.addAll(stages.subList(0, Math.min(remaining, stages.size())));
        }
    }

    private void flushPendingHookStages(
        @NotNull Connection conn,
        @NotNull List<EntryData> entries
    ) {
        for (EntryData entry : entries) {
            if (!(entry instanceof EntryData.ToolCall toolCall)) continue;
            String eventId = toolCall.getEntryId();
            List<HookStageResult> stages = pendingHookStages.get(eventId);
            if (stages != null) {
                try {
                    insertHookStages(conn, eventId, stages);
                    pendingHookStages.remove(eventId);
                } catch (SQLException e) {
                    LOG.warn("ConversationWriter: failed to flush pending hook stages for " + eventId, e);
                }
            }
        }
    }

    private void flushPendingToolCallStats(
        @NotNull Connection conn,
        @NotNull List<EntryData> entries
    ) {
        for (EntryData entry : entries) {
            if (entry instanceof EntryData.ToolCall toolCall) {
                String eventId = toolCall.getEntryId();
                ToolCallStatsEnrichment stats = pendingToolCallStats.get(eventId);
                if (stats != null) {
                    try {
                        if (applyToolCallStats(conn, stats)) {
                            pendingToolCallStats.remove(eventId);
                        }
                    } catch (SQLException e) {
                        LOG.warn("ConversationWriter: failed to flush pending stats for " + eventId, e);
                    }
                }
            }
        }
    }

    private static boolean toolCallEventExists(
        @NotNull Connection conn,
        @NotNull String eventId
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
            "SELECT 1 FROM tool_call_events WHERE event_id = ? LIMIT 1")) {
            ps.setString(1, eventId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static void insertHookStages(
        @NotNull Connection conn,
        @NotNull String toolEventId,
        @NotNull List<HookStageResult> stages
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
            INSERT INTO hook_executions (
                tool_event_id, trigger_kind, entry_id, command,
                duration_ms, input_payload, output_payload, outcome, outcome_reason, timestamp
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """)) {
            String now = Instant.now().toString();
            ps.setString(1, toolEventId);
            ps.setString(10, now);
            ps.setNull(6, Types.VARCHAR);
            ps.setNull(7, Types.VARCHAR);
            for (HookStageResult stage : stages) {
                ps.setString(2, stage.trigger());
                ps.setString(3, stage.scriptName());
                ps.setString(4, stage.scriptName());
                ps.setLong(5, stage.durationMs());
                ps.setString(8, stage.outcome());
                ps.setString(9, stage.detail());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    public void recordHookExecution(@NotNull HookExecutionRecord execution) {
        synchronized (database) {
            Connection conn = database.getConnection();
            if (conn == null) return;
            try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO hook_executions (
                    tool_event_id, trigger_kind, entry_id, command, exit_code,
                    duration_ms, input_payload, output_payload, outcome, outcome_reason, timestamp
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
                ps.setString(1, execution.toolEventId());
                ps.setString(2, execution.triggerKind());
                ps.setString(3, execution.entryId());
                ps.setString(4, execution.command());
                if (execution.exitCode() == null) ps.setNull(5, Types.INTEGER);
                else ps.setInt(5, execution.exitCode());
                ps.setLong(6, execution.durationMs());
                ps.setString(7, execution.input());
                ps.setString(8, execution.output());
                ps.setString(9, execution.outcome());
                ps.setString(10, execution.outcomeReason());
                ps.setString(11, Instant.now().toString());
                ps.executeUpdate();
            } catch (SQLException e) {
                LOG.warn("ConversationWriter: failed to record hook execution for "
                    + execution.toolEventId(), e);
            }
        }
    }

    /**
     * Full-detail hook execution record — used when per-entry granularity is available.
     */
    public record HookExecutionRecord(
        @NotNull String toolEventId,
        @NotNull String triggerKind,
        @NotNull String entryId,
        @Nullable String command,
        @Nullable Integer exitCode,
        long durationMs,
        @Nullable String input,
        @Nullable String output,
        @NotNull String outcome,
        @Nullable String outcomeReason
    ) {
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    @Nullable
    private static String emptyToNull(@Nullable String value) {
        return (value == null || value.isEmpty()) ? null : value;
    }

    /**
     * Returns the first non-null, non-empty timestamp found in {@code entries}, or {@code null}
     * if no entry carries a timestamp. Callers that need a timestamp for a new session must
     * handle the null case explicitly.
     */
    @Nullable
    private static String extractStartedAtOrNull(@NotNull List<EntryData> entries) {
        for (EntryData entry : entries) {
            String ts = entry.getTimestamp();
            if (!ts.isEmpty()) {
                return ts;
            }
        }
        return null;
    }

    /**
     * Per-session position cursor: latest turn id and next event sequence number.
     */
    private static final class SessionCursor {
        @Nullable String turnId;
        int sequenceNum;

        int nextSequence() {
            return sequenceNum++;
        }
    }

    @Override
    public void close() {
        synchronized (database) {
            closed = true;
            pendingHookStages.clear();
            pendingToolCallStats.clear();
            cursors.clear();
        }
    }

    public void restoreCursor(@NotNull String sessionId) {
        synchronized (database) {
            Connection conn = database.getConnection();
            if (conn == null) return;
            try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id FROM turns WHERE session_id = ? ORDER BY started_at DESC LIMIT 1")) {
                ps.setString(1, sessionId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return;
                    String turnId = rs.getString(1);
                    SessionCursor cursor = cursors.computeIfAbsent(sessionId,
                        k -> new SessionCursor());
                    cursor.turnId = turnId;
                    try (PreparedStatement ps2 = conn.prepareStatement(
                        "SELECT COALESCE(MAX(sequence_num), -1) + 1 FROM events WHERE turn_id = ?")) {
                        ps2.setString(1, turnId);
                        try (ResultSet rs2 = ps2.executeQuery()) {
                            if (rs2.next()) cursor.sequenceNum = rs2.getInt(1);
                        }
                    }
                }
            } catch (SQLException e) {
                LOG.warn("ConversationWriter: failed to restore cursor for " + sessionId, e);
            }
        }
    }
}
