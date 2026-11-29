package com.github.catatafishen.agentbridge.session.db;

import com.intellij.openapi.diagnostic.Logger;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * The {@code agent_sessions} table: each agent's own session for a conversation and the last turn sent to it.
 * Writes run on {@link ConversationService}'s write queue, after the turns queued before them. A row is written only
 * for a conversation already in {@code sessions}.
 */
public final class AgentSessionStore {

    private static final Logger LOG = Logger.getInstance(AgentSessionStore.class);

    /** An agent's own session for a conversation; {@code lastTurnId} is null until a turn is sent to it. */
    public record AgentSession(@NotNull String agentSessionId, @Nullable String lastTurnId) {
    }

    private static final String LAST_TURN_OF_CONVERSATION =
        "(SELECT id FROM turns WHERE session_id = ?1 ORDER BY started_at DESC, rowid DESC LIMIT 1)";

    /** Parameters: ?1 conversation, ?2 profile, ?3 agent session, ?4 time; the two holes are SQL expressions. */
    private static final String UPSERT = """
        INSERT INTO agent_sessions (conversation_id, profile_id, agent_session_id, last_turn_id, updated_at)
        SELECT ?1, ?2, ?3, %s, ?4 WHERE EXISTS (SELECT 1 FROM sessions WHERE id = ?1)
        ON CONFLICT (conversation_id, profile_id) DO UPDATE SET
            last_turn_id = %s,
            agent_session_id = excluded.agent_session_id,
            updated_at = excluded.updated_at
        """;

    /** ?5 is the turn being recorded, already stored in {@code turns}. */
    private static final String PREVIOUS_TURN =
        "(SELECT id FROM turns WHERE session_id = ?1 AND id <> ?5 ORDER BY started_at DESC, rowid DESC LIMIT 1)";

    private static final String RECORD_TURN = UPSERT.formatted(
        "CASE WHEN " + PREVIOUS_TURN + " IS NULL THEN ?5 END",
        "CASE WHEN agent_session_id = excluded.agent_session_id AND last_turn_id IS " + PREVIOUS_TURN
            + " THEN ?5 END");
    private static final String RECORD_UP_TO_DATE =
        UPSERT.formatted(LAST_TURN_OF_CONVERSATION, "excluded.last_turn_id");
    // A session the agent started or resumed keeps its last turn; a different one has had no turn yet.
    private static final String RECORD_STARTED = UPSERT.formatted(
        "NULL", "CASE WHEN agent_session_id = excluded.agent_session_id THEN last_turn_id END");

    private final Supplier<@Nullable ConversationDatabase> database;
    private final BiConsumer<String, Runnable> enqueueWrite;

    AgentSessionStore(@NotNull Supplier<@Nullable ConversationDatabase> database,
                      @NotNull BiConsumer<String, Runnable> enqueueWrite) {
        this.database = database;
        this.enqueueWrite = enqueueWrite;
    }

    /**
     * Records that turn {@code turnId} of the conversation was sent to {@code agentSessionId}. It becomes the
     * session's last turn only if the session held the turn before it: a session started mid-conversation stays
     * behind until a copy brings the agent up to date.
     */
    public void recordTurnAsync(@NotNull String conversationId, @NotNull String profileId,
                                @NotNull String agentSessionId, @NotNull String turnId) {
        write("record agent turn", conn ->
            upsert(conn, RECORD_TURN, conversationId, profileId, agentSessionId, turnId));
    }

    /** Records {@code agentSessionId} as holding the whole conversation so far, such as a fresh copy of it. */
    public void recordUpToDateAsync(@NotNull String conversationId, @NotNull String profileId,
                                    @NotNull String agentSessionId) {
        write("record up-to-date agent session", conn ->
            upsert(conn, RECORD_UP_TO_DATE, conversationId, profileId, agentSessionId, null));
    }

    /** Records the session the agent is on after {@code session/new} or a resume. */
    public void recordStartedAsync(@NotNull String conversationId, @NotNull String profileId,
                                   @NotNull String agentSessionId) {
        write("record started agent session", conn ->
            upsert(conn, RECORD_STARTED, conversationId, profileId, agentSessionId, null));
    }

    /** Drops the agent's session for the conversation, e.g. after resuming it failed. */
    public void forgetAsync(@NotNull String conversationId, @NotNull String profileId) {
        write("forget agent session", conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                "DELETE FROM agent_sessions WHERE conversation_id = ? AND profile_id = ?")) {
                ps.setString(1, conversationId);
                ps.setString(2, profileId);
                ps.executeUpdate();
            }
            return null;
        });
    }

    /** The agent's own session for the conversation, or null when none is known. Does not wait for queued writes. */
    @Nullable
    public AgentSession find(@NotNull String conversationId, @NotNull String profileId) {
        return read("find agent session", conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                "SELECT agent_session_id, last_turn_id FROM agent_sessions"
                    + " WHERE conversation_id = ? AND profile_id = ?")) {
                ps.setString(1, conversationId);
                ps.setString(2, profileId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? new AgentSession(rs.getString(1), rs.getString(2)) : null;
                }
            }
        });
    }

    /** The conversation's most recent turn, or null when it has none. */
    @Nullable
    public String lastTurnId(@NotNull String conversationId) {
        return read("read last turn", conn -> {
            try (PreparedStatement ps = conn.prepareStatement("SELECT " + LAST_TURN_OF_CONVERSATION)) {
                ps.setString(1, conversationId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getString(1) : null;
                }
            }
        });
    }

    private static Void upsert(@NotNull Connection conn, @NotNull String sql, @NotNull String conversationId,
                               @NotNull String profileId, @NotNull String agentSessionId,
                               @Nullable String turnId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, conversationId);
            ps.setString(2, profileId);
            ps.setString(3, agentSessionId);
            ps.setString(4, Instant.now().toString());
            if (turnId != null) ps.setString(5, turnId);
            if (ps.executeUpdate() == 0) {
                LOG.debug("No agent session recorded for " + conversationId + ": the conversation is not stored yet");
            }
        }
        return null;
    }

    private void write(@NotNull String description, @NotNull ConversationDatabase.ConnectionCallback<Void> sql) {
        enqueueWrite.accept(description, () -> {
            ConversationDatabase db = database.get();
            if (db == null) throw new IllegalStateException("Conversation database unavailable");
            try {
                db.withConnection(sql);
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    @Nullable
    private <T> T read(@NotNull String description, @NotNull ConversationDatabase.ConnectionCallback<T> sql) {
        ConversationDatabase db = database.get();
        if (db == null) return null;
        try {
            return db.withConnection(sql);
        } catch (SQLException e) {
            LOG.warn("Failed to " + description, e);
            return null;
        }
    }
}
