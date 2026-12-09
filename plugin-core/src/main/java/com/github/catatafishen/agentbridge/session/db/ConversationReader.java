package com.github.catatafishen.agentbridge.session.db;

import com.github.catatafishen.agentbridge.bridge.ContextFileRef;
import com.github.catatafishen.agentbridge.bridge.EntryData;
import com.github.catatafishen.agentbridge.bridge.NudgeSource;
import com.intellij.openapi.diagnostic.Logger;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads conversation history from the {@link ConversationDatabase} and
 * reconstructs {@link EntryData} objects from the normalised SQL schema.
 *
 * <p>This is the read counterpart to {@link ConversationWriter}. All methods
 * are pure JDBC — no IntelliJ platform dependencies — making this class
 * trivially testable against an in-memory SQLite database.
 *
 * <p>Thread-safety: all public methods synchronise on the database connection,
 * matching the writer's behaviour.
 */
public final class ConversationReader {

    private static final Logger LOG = Logger.getInstance(ConversationReader.class);

    private static final String[] KNOWN_MCP_PREFIXES = {
        "agentbridge-", "agentbridge_", "mcp_agentbridge_", "@agentbridge/"
    };

    private final ConversationDatabase database;

    public ConversationReader(@NotNull ConversationDatabase database) {
        this.database = database;
    }

    /**
     * Metadata record for a session, suitable for display in a session picker.
     *
     * <p>{@code lastActivity} equals {@code sessions.ended_at}, which is set by
     * {@link ConversationWriter} after every entry batch write. Falls back to
     * {@code sessions.started_at} only for sessions with no turns yet.
     */
    public record SessionRecord(
        @NotNull String id,
        @NotNull String agentName,
        @NotNull String displayName,
        @NotNull String startedAt,
        @NotNull String lastActivity,
        int turnCount
    ) {
    }

    /**
     * A prompt paired with optional turn statistics from the same turn.
     */
    public record PromptWithStats(
        @NotNull String sessionId,
        @NotNull EntryData.Prompt prompt,
        @Nullable EntryData.TurnStats stats
    ) {
    }

    @NotNull
    public List<SessionRecord> listSessions() {
        synchronized (database) {
            Connection conn = database.getConnection();
            if (conn == null) return List.of();
            try (PreparedStatement ps = conn.prepareStatement("""
                SELECT s.id, s.agent_name, COALESCE(s.display_name, ''), s.started_at,
                       COALESCE(s.ended_at, s.started_at) AS last_activity,
                       (SELECT COUNT(*) FROM turns WHERE session_id = s.id) AS turn_count
                FROM sessions s
                ORDER BY last_activity DESC
                """)) {
                ResultSet rs = ps.executeQuery();
                List<SessionRecord> result = new ArrayList<>();
                while (rs.next()) {
                    result.add(new SessionRecord(
                        rs.getString(1),
                        rs.getString(2),
                        rs.getString(3),
                        rs.getString(4),
                        rs.getString(5),
                        rs.getInt(6)
                    ));
                }
                return result;
            } catch (SQLException e) {
                LOG.warn("ConversationReader: failed to list sessions", e);
                return List.of();
            }
        }
    }

    @NotNull
    public List<EntryData> loadEntries(@NotNull String sessionId) {
        synchronized (database) {
            Connection conn = database.getConnection();
            if (conn == null) return List.of();
            try {
                return loadEntriesInternal(conn, sessionId);
            } catch (SQLException e) {
                LOG.warn("ConversationReader: failed to load entries for session " + sessionId, e);
                return List.of();
            }
        }
    }

    @NotNull
    public List<EntryData> loadRecentEntries(@NotNull String sessionId, int maxTurns) {
        synchronized (database) {
            Connection conn = database.getConnection();
            if (conn == null) return List.of();
            try {
                return loadRecentEntriesInternal(conn, sessionId, maxTurns);
            } catch (SQLException e) {
                LOG.warn("ConversationReader: failed to load recent entries for session " + sessionId, e);
                return List.of();
            }
        }
    }

    /**
     * Returns the total number of turns in the given session.
     * Used by {@link ConversationService#loadRecentEntries} to determine whether
     * older turns exist beyond the page limit.
     */
    public int countTurns(@NotNull String sessionId) {
        synchronized (database) {
            Connection conn = database.getConnection();
            if (conn == null) return 0;
            try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) FROM turns WHERE session_id = ?")) {
                ps.setString(1, sessionId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getInt(1) : 0;
                }
            } catch (SQLException e) {
                LOG.warn("ConversationReader: failed to count turns for session " + sessionId, e);
                return 0;
            }
        }
    }

    /**
     * Returns the session's turn count and summed turn statistics, or null when the database cannot be read.
     */
    @Nullable
    public SessionTotals loadSessionTotals(@NotNull String sessionId) {
        synchronized (database) {
            Connection conn = database.getConnection();
            if (conn == null) return null;
            try {
                return SessionTotals.read(conn, sessionId);
            } catch (SQLException e) {
                LOG.warn("ConversationReader: failed to sum turn statistics for session " + sessionId, e);
                return null;
            }
        }
    }

    @NotNull
    public List<PromptWithStats> loadAllPrompts() {
        synchronized (database) {
            Connection conn = database.getConnection();
            if (conn == null) return List.of();
            try {
                return loadAllPromptsInternal(conn);
            } catch (SQLException e) {
                LOG.warn("ConversationReader: failed to load all prompts", e);
                return List.of();
            }
        }
    }

    @NotNull
    public List<EntryData> loadTurnEntries(@NotNull String turnId) {
        synchronized (database) {
            Connection conn = database.getConnection();
            if (conn == null) return List.of();
            try {
                return loadTurnEntriesInternal(conn, turnId);
            } catch (SQLException e) {
                LOG.warn("ConversationReader: failed to load turn " + turnId, e);
                return List.of();
            }
        }
    }

    @NotNull
    public List<String> loadAdjacentTurnIds(
        @NotNull String sessionId, @NotNull String referenceTurnId, int count) {
        synchronized (database) {
            Connection conn = database.getConnection();
            if (conn == null) return List.of();
            try {
                return loadAdjacentTurnIdsInternal(conn, sessionId, referenceTurnId, count);
            } catch (SQLException e) {
                LOG.warn("ConversationReader: failed to load adjacent turns for " + referenceTurnId, e);
                return List.of();
            }
        }
    }

    public boolean sessionExists(@NotNull String sessionId) {
        synchronized (database) {
            Connection conn = database.getConnection();
            if (conn == null) return false;
            try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM sessions WHERE id = ?")) {
                ps.setString(1, sessionId);
                return ps.executeQuery().next();
            } catch (SQLException e) {
                return false;
            }
        }
    }

    // ── Internal query implementations ────────────────────────────────────────

    @NotNull
    private List<EntryData> loadEntriesInternal(
        @NotNull Connection conn, @NotNull String sessionId) throws SQLException {
        List<EntryData> result = new ArrayList<>();

        // Load turns in order
        try (PreparedStatement ps = conn.prepareStatement(
            "SELECT id, prompt_text, started_at FROM turns WHERE session_id = ? ORDER BY started_at ASC")) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String turnId = rs.getString(1);
                    String promptText = rs.getString(2);
                    String startedAt = rs.getString(3);

                    // Reconstruct prompt with context files
                    List<ContextFileRef> ctxFiles = loadContextFiles(conn, turnId);
                    result.add(new EntryData.Prompt(promptText, startedAt,
                        ctxFiles.isEmpty() ? null : ctxFiles, turnId, turnId));

                    loadTurnEventsAndStats(conn, turnId, result);
                }
            }
        }
        return result;
    }

    @NotNull
    private List<EntryData> loadRecentEntriesInternal(
        @NotNull Connection conn, @NotNull String sessionId, int maxTurns) throws SQLException {
        List<EntryData> result = new ArrayList<>();

        // Get most recent N turn IDs
        List<String> turnIds = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
            "SELECT id FROM turns WHERE session_id = ? ORDER BY started_at DESC LIMIT ?")) {
            ps.setString(1, sessionId);
            ps.setInt(2, maxTurns);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) turnIds.add(rs.getString(1));
            }
        }
        // Reverse to chronological order
        java.util.Collections.reverse(turnIds);

        try (PreparedStatement prompt = conn.prepareStatement(
            "SELECT prompt_text, started_at FROM turns WHERE id = ?")) {
            for (String turnId : turnIds) {
                prompt.setString(1, turnId);
                try (ResultSet rs = prompt.executeQuery()) {
                    if (rs.next()) {
                        List<ContextFileRef> ctxFiles = loadContextFiles(conn, turnId);
                        result.add(new EntryData.Prompt(rs.getString(1), rs.getString(2),
                            ctxFiles.isEmpty() ? null : ctxFiles, turnId, turnId));
                    }
                }
                loadTurnEventsAndStats(conn, turnId, result);
            }
        }
        return result;
    }

    @NotNull
    private List<PromptWithStats> loadAllPromptsInternal(@NotNull Connection conn) throws SQLException {
        List<PromptWithStats> result = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
            SELECT t.id, t.session_id, t.prompt_text, t.started_at, t.ended_at,
                   t.model, t.token_multiplier, t.input_tokens, t.output_tokens,
                   t.cost_usd, t.duration_ms, t.tool_call_count, t.lines_added, t.lines_removed,
                   t.git_branch_at_start, t.git_branch_at_end
            FROM turns t
            ORDER BY t.started_at ASC
            """)) {
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String turnId = rs.getString(1);
                    String sessionId = rs.getString(2);
                    String promptText = rs.getString(3);
                    String startedAt = rs.getString(4);

                    List<ContextFileRef> ctxFiles = loadContextFiles(conn, turnId);
                    EntryData.Prompt prompt = new EntryData.Prompt(promptText, startedAt,
                        ctxFiles.isEmpty() ? null : ctxFiles, turnId, turnId);

                    EntryData.TurnStats stats = reconstructTurnStats(rs, turnId, List.of());
                    result.add(new PromptWithStats(sessionId, prompt, stats));
                }
            }
        }
        return result;
    }

    @NotNull
    private List<EntryData> loadTurnEntriesInternal(
        @NotNull Connection conn, @NotNull String turnId) throws SQLException {
        List<EntryData> result = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
            "SELECT id, prompt_text, started_at FROM turns WHERE id = ?")) {
            ps.setString(1, turnId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String promptText = rs.getString(2);
                    String startedAt = rs.getString(3);
                    List<ContextFileRef> ctxFiles = loadContextFiles(conn, turnId);
                    result.add(new EntryData.Prompt(promptText, startedAt,
                        ctxFiles.isEmpty() ? null : ctxFiles, turnId, turnId));
                    loadTurnEventsAndStats(conn, turnId, result);
                }
            }
        }
        return result;
    }

    @NotNull
    private List<String> loadAdjacentTurnIdsInternal(
        @NotNull Connection conn, @NotNull String sessionId,
        @NotNull String referenceTurnId, int count) throws SQLException {
        // Get the started_at of the reference turn for comparison
        String refStartedAt = null;
        try (PreparedStatement ps = conn.prepareStatement(
            "SELECT started_at FROM turns WHERE id = ?")) {
            ps.setString(1, referenceTurnId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) refStartedAt = rs.getString(1);
            }
        }
        if (refStartedAt == null) return List.of();

        List<String> ids = new ArrayList<>();
        if (count < 0) {
            // Earlier turns
            try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id FROM turns
                WHERE session_id = ? AND started_at < ?
                ORDER BY started_at DESC LIMIT ?
                """)) {
                ps.setString(1, sessionId);
                ps.setString(2, refStartedAt);
                ps.setInt(3, -count);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) ids.add(rs.getString(1));
                }
            }
            java.util.Collections.reverse(ids);
        } else {
            // Later turns
            try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id FROM turns
                WHERE session_id = ? AND started_at > ?
                ORDER BY started_at ASC LIMIT ?
                """)) {
                ps.setString(1, sessionId);
                ps.setString(2, refStartedAt);
                ps.setInt(3, count);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) ids.add(rs.getString(1));
                }
            }
        }
        return ids;
    }

    // ── Event loading ─────────────────────────────────────────────────────────

    /**
     * Adds the turn's events and, if it has them, its stats. The stats go before the first event saved after
     * the turn ended, as they did live: the agent can go on sending after its turn (a background sub-agent's
     * report).
     */
    private void loadTurnEventsAndStats(
        @NotNull Connection conn, @NotNull String turnId,
        @NotNull List<EntryData> result) throws SQLException {
        int eventsStart = result.size();
        loadEventsForTurn(conn, turnId, result);
        int statsAt = result.size();
        addTurnStatsIfPresent(conn, turnId, result);
        if (result.size() > statsAt) {
            EntryData stats = result.remove(statsAt);
            result.add(indexAfterTurnEnd(result, eventsStart, stats.getTimestamp()), stats);
        }
    }

    /**
     * The index of the first entry from {@code from} on that is later than {@code endedAt}, or the list's size.
     * Entries without a parseable timestamp count as part of the turn, as do all of them when the turn has no
     * end time (stats that only carry commit hashes).
     */
    static int indexAfterTurnEnd(@NotNull List<EntryData> entries, int from, @NotNull String endedAt) {
        Instant end = parseInstant(endedAt);
        if (end == null) return entries.size();
        for (int i = from; i < entries.size(); i++) {
            Instant at = parseInstant(entries.get(i).getTimestamp());
            if (at != null && at.isAfter(end)) return i;
        }
        return entries.size();
    }

    @Nullable
    private static Instant parseInstant(@NotNull String timestamp) {
        if (timestamp.isEmpty()) return null;
        try {
            return Instant.parse(timestamp);
        } catch (DateTimeParseException e) {
            LOG.warn("ConversationReader: unparseable timestamp '" + timestamp + "'", e);
            return null;
        }
    }

    private void loadEventsForTurn(
        @NotNull Connection conn, @NotNull String turnId,
        @NotNull List<EntryData> result) throws SQLException {

        try (PreparedStatement ps = conn.prepareStatement("""
            SELECT id, event_type, agent_name, model, timestamp
            FROM events
            WHERE turn_id = ?
            ORDER BY sequence_num ASC
            """)) {
            ps.setString(1, turnId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String eventId = rs.getString(1);
                    String eventType = rs.getString(2);
                    String agent = nullToEmpty(rs.getString(3));
                    String model = nullToEmpty(rs.getString(4));
                    String timestamp = rs.getString(5);

                    EntryData entry = loadEventSubtype(conn, eventId, eventType, agent, model, timestamp);
                    if (entry != null) result.add(entry);
                }
            }
        }
    }

    @Nullable
    private EntryData loadEventSubtype(
        @NotNull Connection conn, @NotNull String eventId, @NotNull String eventType,
        @NotNull String agent, @NotNull String model, @NotNull String timestamp
    ) throws SQLException {
        return switch (eventType) {
            case "text" -> loadTextEvent(conn, eventId, agent, model, timestamp);
            case "thinking" -> loadThinkingEvent(conn, eventId, agent, model, timestamp);
            case "tool_call" -> loadToolCallEvent(conn, eventId, agent, model, timestamp);
            case "sub_agent" -> loadSubAgentEvent(conn, eventId, agent, model, timestamp);
            case "nudge" -> loadNudgeEvent(conn, eventId, timestamp);
            default -> null;
        };
    }

    @Nullable
    private EntryData loadTextEvent(
        @NotNull Connection conn, @NotNull String eventId,
        @NotNull String agent, @NotNull String model, @NotNull String timestamp
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
            "SELECT content FROM text_events WHERE event_id = ?")) {
            ps.setString(1, eventId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return new EntryData.Text(rs.getString(1), timestamp, agent, model, eventId);
            }
        }
    }

    @Nullable
    private EntryData loadThinkingEvent(
        @NotNull Connection conn, @NotNull String eventId,
        @NotNull String agent, @NotNull String model, @NotNull String timestamp
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
            "SELECT content FROM thinking_events WHERE event_id = ?")) {
            ps.setString(1, eventId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return new EntryData.Thinking(rs.getString(1), timestamp, agent, model, eventId);
            }
        }
    }

    @Nullable
    private EntryData loadToolCallEvent(
        @NotNull Connection conn, @NotNull String eventId,
        @NotNull String agent, @NotNull String model, @NotNull String timestamp
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
            SELECT tool_name, arguments, tool_kind, result, status, file_path,
                   auto_denied, denial_reason, is_mcp
            FROM tool_call_events WHERE event_id = ?
            """)) {
            ps.setString(1, eventId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                String toolName = rs.getString(1);
                // Derive pluginTool from is_mcp + tool_name.
                // Old rows: tool_name may still carry the ACP prefix ("agentbridge-read_file") →
                // stripMcpPrefix normalises them. New rows already store the canonical name.
                int isMcpVal = rs.getInt(9);
                boolean isMcpPresent = !rs.wasNull();
                String pluginTool = (isMcpPresent && isMcpVal == 1) ? stripMcpPrefix(toolName) : null;
                return new EntryData.ToolCall(
                    toolName,          // title = canonical tool name
                    rs.getString(2),   // arguments
                    nullToEmpty(rs.getString(3)),  // kind
                    rs.getString(4),   // result
                    rs.getString(5),   // status
                    null,              // description
                    rs.getString(6),   // filePath
                    rs.getInt(7) == 1, // autoDenied
                    rs.getString(8),   // denialReason
                    pluginTool,        // from is_mcp + tool_name
                    timestamp, agent, model, eventId
                );
            }
        }
    }

    @Nullable
    private EntryData loadSubAgentEvent(
        @NotNull Connection conn, @NotNull String eventId,
        @NotNull String agent, @NotNull String model, @NotNull String timestamp
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
            SELECT agent_type, description, prompt_text, result_text, status,
                   call_id, auto_denied, denial_reason
            FROM sub_agent_events WHERE event_id = ?
            """)) {
            ps.setString(1, eventId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                EntryData.SubAgent subAgent = new EntryData.SubAgent(
                    rs.getString(1),  // agentType
                    nullToEmpty(rs.getString(2)),  // description
                    rs.getString(3),  // prompt
                    rs.getString(4),  // result
                    rs.getString(5),  // status
                    0,                // colorIndex (UI-only, not persisted)
                    rs.getString(6),  // callId
                    rs.getInt(7) == 1, // autoDenied
                    rs.getString(8),  // denialReason
                    timestamp, agent, model, eventId
                );
                subAgent.setChildren(loadSubAgentChildren(conn, eventId));
                return subAgent;
            }
        }
    }

    /**
     * Loads the conversation recorded inside a sub-agent, in order; empty when none was captured.
     */
    @NotNull
    private List<EntryData> loadSubAgentChildren(
        @NotNull Connection conn, @NotNull String subAgentEventId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
            SELECT id, child_type, timestamp, agent_name, model, content,
                   tool_name, tool_kind, arguments, result, status
            FROM sub_agent_children
            WHERE sub_agent_event_id = ?
            ORDER BY sequence_num
            """)) {
            ps.setString(1, subAgentEventId);
            List<EntryData> children = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    EntryData child = reconstructSubAgentChild(rs);
                    if (child != null) children.add(child);
                }
            }
            return children;
        }
    }

    @Nullable
    private static EntryData reconstructSubAgentChild(@NotNull ResultSet rs) throws SQLException {
        String id = rs.getString(1);
        String type = rs.getString(2);
        String timestamp = nullToEmpty(rs.getString(3));
        String agent = nullToEmpty(rs.getString(4));
        String model = nullToEmpty(rs.getString(5));
        return switch (type) {
            case ConversationWriter.SUB_AGENT_CHILD_TEXT ->
                new EntryData.Text(nullToEmpty(rs.getString(6)), timestamp, agent, model, id);
            case ConversationWriter.SUB_AGENT_CHILD_THINKING ->
                new EntryData.Thinking(nullToEmpty(rs.getString(6)), timestamp, agent, model, id);
            case ConversationWriter.SUB_AGENT_CHILD_TOOL_CALL -> new EntryData.ToolCall(
                nullToEmpty(rs.getString(7)),  // title (tool name)
                rs.getString(9),               // arguments
                nullToEmpty(rs.getString(8)),  // kind
                rs.getString(10),              // result
                rs.getString(11),              // status
                null, null, false, null, null, // description, filePath, autoDenied, denialReason, pluginTool
                timestamp, agent, model, id
            );
            default -> {
                LOG.warn("ConversationReader: ignoring sub-agent child " + id + " of unknown type " + type);
                yield null;
            }
        };
    }

    @Nullable
    private EntryData loadNudgeEvent(
        @NotNull Connection conn, @NotNull String eventId, @NotNull String timestamp
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
            "SELECT text, nudge_id, source FROM nudge_events WHERE event_id = ?")) {
            ps.setString(1, eventId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return new EntryData.Nudge(
                    rs.getString(1),  // text
                    nullToEmpty(rs.getString(2)),  // nudge_id
                    true,             // sent (only sent nudges are persisted)
                    timestamp, eventId,
                    NudgeSource.fromSerialized(nullToEmpty(rs.getString(3)))  // source
                );
            }
        }
    }

    // ── Context files ─────────────────────────────────────────────────────────

    @NotNull
    private List<ContextFileRef> loadContextFiles(
        @NotNull Connection conn, @NotNull String turnId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
            "SELECT file_name, file_path, file_line FROM turn_context_files WHERE turn_id = ? ORDER BY rowid")) {
            ps.setString(1, turnId);
            List<ContextFileRef> files = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    files.add(new ContextFileRef(rs.getString(1), rs.getString(2), rs.getInt(3)));
                }
            }
            return files;
        }
    }

    // ── TurnStats reconstruction ──────────────────────────────────────────────

    private void addTurnStatsIfPresent(
        @NotNull Connection conn, @NotNull String turnId,
        @NotNull List<EntryData> result) throws SQLException {

        // Always load commit hashes — they exist independent of whether the turn ended.
        List<String> hashes = loadCommitHashes(conn, turnId);

        try (PreparedStatement ps = conn.prepareStatement("""
            SELECT ended_at, model, token_multiplier, input_tokens, output_tokens,
                   cost_usd, duration_ms, tool_call_count, lines_added, lines_removed,
                    git_branch_at_start, git_branch_at_end, git_commit_at_start, git_commit_at_end
            FROM turns WHERE id = ? AND ended_at IS NOT NULL
            """)) {
            ps.setString(1, turnId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    // Full stats available — build TurnStats with hashes in one shot.
                    EntryData.TurnStats stats = reconstructTurnStats(rs, turnId, hashes);
                    if (stats != null) result.add(stats);
                    return;
                }
            }
        }

        // Turn has no ended_at yet (in-progress or abandoned) but may still have commits.
        if (!hashes.isEmpty()) {
            result.add(new EntryData.TurnStats(
                turnId, 0, 0, 0, 0.0, 0, 0, 0, "", "",
                0, 0, 0, 0.0, 0, 0, 0,
                "", turnId + "-stats",
                hashes, null, null
            ));
        }
    }

    @Nullable
    private EntryData.TurnStats reconstructTurnStats(@NotNull ResultSet rs, @NotNull String turnId,
                                                     @NotNull List<String> commitHashes) throws SQLException {
        // For the allPrompts query, columns start at 5 (ended_at)
        // For the addTurnStatsIfPresent query, columns start at 1
        // We use column names to be safe
        String endedAt = rs.getString("ended_at");
        if (endedAt == null) return null;

        String model = nullToEmpty(rs.getString("model"));
        double multiplier = rs.getDouble("token_multiplier");
        String multiplierStr = rs.wasNull() ? "" : String.valueOf(multiplier);
        long inputTokens = rs.getLong("input_tokens");
        long outputTokens = rs.getLong("output_tokens");
        double costUsd = rs.getDouble("cost_usd");
        long durationMs = rs.getLong("duration_ms");
        int toolCallCount = rs.getInt("tool_call_count");
        int linesAdded = rs.getInt("lines_added");
        int linesRemoved = rs.getInt("lines_removed");
        String branchAtStart = rs.getString("git_branch_at_start");
        String branchAtEnd = rs.getString("git_branch_at_end");
        String commitAtStart = columnOrNull(rs, "git_commit_at_start");
        String commitAtEnd = columnOrNull(rs, "git_commit_at_end");

        return new EntryData.TurnStats(
            turnId, durationMs, inputTokens, outputTokens, costUsd,
            toolCallCount, linesAdded, linesRemoved, model, multiplierStr,
            0, 0, 0, 0.0, 0, 0, 0,
            endedAt, turnId + "-stats",
            commitHashes, branchAtStart, branchAtEnd, null, null,
            commitAtStart, commitAtEnd
        );
    }

    /**
     * Reads an optional column; returns null when the result set does not include it.
     */
    @Nullable
    private static String columnOrNull(@NotNull ResultSet rs, @NotNull String column) {
        try {
            return rs.getString(column);
        } catch (SQLException e) {
            return null;
        }
    }

    @NotNull
    private List<String> loadCommitHashes(@NotNull Connection conn, @NotNull String turnId)
        throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
            "SELECT commit_hash FROM commits WHERE turn_id = ?")) {
            ps.setString(1, turnId);
            List<String> hashes = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) hashes.add(rs.getString(1));
            }
            return hashes;
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /**
     * Strips known MCP server prefixes from a tool name to get the canonical MCP name.
     * Only strips prefixes that unambiguously identify an MCP tool — arbitrary dashes
     * in human-readable descriptions are left intact.
     */
    @NotNull
    private static String stripMcpPrefix(@NotNull String toolName) {
        for (String prefix : KNOWN_MCP_PREFIXES) {
            if (toolName.startsWith(prefix)) {
                return toolName.substring(prefix.length());
            }
        }
        return toolName;
    }

    @NotNull
    private static String nullToEmpty(@Nullable String value) {
        return value == null ? "" : value;
    }
}
