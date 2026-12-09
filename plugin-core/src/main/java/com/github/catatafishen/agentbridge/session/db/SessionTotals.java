package com.github.catatafishen.agentbridge.session.db;

import org.jetbrains.annotations.NotNull;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * The turn count and the summed per-turn statistics of one session, read from the {@code turns} table.
 *
 * <p>The chat's session statistics are restored from these after an IDE restart. Only the per-turn values are
 * stored, so the session values are summed here rather than kept as running totals. Every turn counts, as it does
 * in the live chat (a stopped prompt is still a turn and a request); a stopped turn has no statistics written, and
 * {@code SUM} skips its empty columns.
 */
public record SessionTotals(
    int turnCount,
    long durationMs,
    long inputTokens,
    long outputTokens,
    double costUsd,
    int toolCalls,
    int linesAdded,
    int linesRemoved
) {

    private static final String SQL = """
        SELECT COUNT(*)                         AS turns,
               COALESCE(SUM(duration_ms),     0) AS duration_ms,
               COALESCE(SUM(input_tokens),    0) AS input_tokens,
               COALESCE(SUM(output_tokens),   0) AS output_tokens,
               COALESCE(SUM(cost_usd),        0) AS cost_usd,
               COALESCE(SUM(tool_call_count), 0) AS tool_calls,
               COALESCE(SUM(lines_added),     0) AS lines_added,
               COALESCE(SUM(lines_removed),   0) AS lines_removed
        FROM turns
        WHERE session_id = ?
        """;

    /**
     * Reads the totals of {@code sessionId}; all zero when the session has no turn. The caller holds
     * the database lock.
     */
    @NotNull
    static SessionTotals read(@NotNull Connection conn, @NotNull String sessionId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SQL)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    // An aggregate without GROUP BY always returns one row.
                    throw new SQLException("Session totals query returned no row for session " + sessionId);
                }
                return new SessionTotals(
                    rs.getInt("turns"),
                    rs.getLong("duration_ms"),
                    rs.getLong("input_tokens"),
                    rs.getLong("output_tokens"),
                    rs.getDouble("cost_usd"),
                    rs.getInt("tool_calls"),
                    rs.getInt("lines_added"),
                    rs.getInt("lines_removed"));
            }
        }
    }
}
