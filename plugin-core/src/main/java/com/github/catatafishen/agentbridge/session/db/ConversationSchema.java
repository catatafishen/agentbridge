package com.github.catatafishen.agentbridge.session.db;

import com.intellij.openapi.diagnostic.Logger;
import org.jetbrains.annotations.NotNull;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * DDL for the unified conversation history database.
 *
 * <p>Implements the schema documented in {@code docs/CONVERSATION-DB-SCHEMA.md}
 * with one addition: the {@code hook_executions} table tracks each hook fire
 * for tool calls, capturing trigger, command, exit code, and input/output
 * payloads.
 *
 * <p>The {@code schema_version} table records the current
 * {@link ConversationDatabase#SCHEMA_VERSION} so future migrations can be applied
 * incrementally. On a fresh database all CREATE statements run; on an existing
 * one only migrations whose version is higher than the stored value run.
 */
final class ConversationSchema {

    private static final Logger LOG = Logger.getInstance(ConversationSchema.class);

    private ConversationSchema() {
    }

    /**
     * Creates the schema if missing, or applies any pending migrations on an
     * existing database. Idempotent.
     */
    static void createOrMigrate(@NotNull Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement()) {
            // Schema version tracking — must come first.
            stmt.execute("""
                CREATE TABLE IF NOT EXISTS schema_version (
                    version  INTEGER PRIMARY KEY,
                    applied_at TEXT NOT NULL
                )
                """);

            int currentVersion = readSchemaVersion(conn);
            if (currentVersion >= ConversationDatabase.SCHEMA_VERSION) {
                LOG.debug("ConversationDatabase schema is up to date at v" + currentVersion);
                return;
            }

            if (currentVersion < 1) applyV1(stmt);
            if (currentVersion < 2) applyV2(stmt);
            if (currentVersion < 3) applyV3(stmt);
            if (currentVersion < 4) applyV4(stmt);
            if (currentVersion < 5) applyV5(stmt);
            if (currentVersion < 6) applyV6(stmt);
            if (currentVersion < 7) applyV7(stmt);
            if (currentVersion < 8) applyV8(stmt);
            if (currentVersion < 9) applyV9(stmt);
            if (currentVersion < 10) applyV10(stmt);
            if (currentVersion < 11) applyV11(stmt);
            if (currentVersion < 12) applyV12(stmt);
            if (currentVersion < 13) applyV13(stmt);

            stmt.executeUpdate(
                "INSERT INTO schema_version (version, applied_at) VALUES ("
                    + ConversationDatabase.SCHEMA_VERSION
                    + ", datetime('now'))");
            LOG.info("ConversationDatabase migrated to schema v" + ConversationDatabase.SCHEMA_VERSION);
        }
    }

    private static int readSchemaVersion(@NotNull Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT MAX(version) FROM schema_version")) {
            if (rs.next()) {
                int v = rs.getInt(1);
                if (!rs.wasNull()) return v;
            }
            return 0;
        }
    }

    /**
     * Initial schema. Creates all tables and indexes.
     */
    private static void applyV1(@NotNull Statement stmt) throws SQLException {
        // ── Sessions ──────────────────────────────────────────────────────────
        stmt.execute("""
            CREATE TABLE sessions (
                id            TEXT PRIMARY KEY,
                agent_name    TEXT NOT NULL,
                client_id     TEXT NOT NULL,
                display_name  TEXT,
                started_at    TEXT NOT NULL,
                ended_at      TEXT
            )
            """);
        stmt.execute("CREATE INDEX idx_sessions_started ON sessions(started_at DESC)");

        // ── Turns (= prompts, 1 turn = 1 prompt) ─────────────────────────────
        stmt.execute("""
            CREATE TABLE turns (
                id                   TEXT PRIMARY KEY,
                session_id           TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
                prompt_text          TEXT NOT NULL,
                started_at           TEXT NOT NULL,
                ended_at             TEXT,
                model                TEXT,
                token_multiplier     REAL,
                input_tokens         INTEGER,
                output_tokens        INTEGER,
                cost_usd             REAL,
                duration_ms          INTEGER,
                tool_call_count      INTEGER,
                lines_added          INTEGER,
                lines_removed        INTEGER,
                git_branch_at_start  TEXT,
                git_branch_at_end    TEXT,
                git_commit_at_start  TEXT,
                git_commit_at_end    TEXT
            )
            """);
        stmt.execute("CREATE INDEX idx_turns_session_time ON turns(session_id, started_at DESC)");
        stmt.execute("CREATE INDEX idx_turns_started_at ON turns(started_at)");
        stmt.execute("CREATE INDEX idx_turns_branch ON turns(git_branch_at_start)");

        // ── Turn context files (files attached to the prompt) ────────────────
        stmt.execute("""
            CREATE TABLE turn_context_files (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                turn_id     TEXT NOT NULL REFERENCES turns(id) ON DELETE CASCADE,
                file_name   TEXT NOT NULL,
                file_path   TEXT NOT NULL,
                file_line   INTEGER NOT NULL DEFAULT 0
            )
            """);
        stmt.execute("CREATE INDEX idx_tcf_turn ON turn_context_files(turn_id)");

        // ── Events (parent table for all event subtypes) ─────────────────────
        // turn_id is nullable: standalone tool calls (outside any ACP turn)
        // have no turn — and consequently no session.
        stmt.execute("""
            CREATE TABLE events (
                id            TEXT PRIMARY KEY,
                turn_id       TEXT REFERENCES turns(id) ON DELETE CASCADE,
                sequence_num  INTEGER NOT NULL,
                event_type    TEXT NOT NULL,
                agent_name    TEXT,
                model         TEXT,
                timestamp     TEXT NOT NULL
            )
            """);
        stmt.execute("CREATE INDEX idx_events_turn_seq ON events(turn_id, sequence_num)");
        stmt.execute("CREATE INDEX idx_events_type_time ON events(event_type, timestamp)");
        stmt.execute(
            "CREATE INDEX idx_events_standalone ON events(event_type) WHERE turn_id IS NULL");

        // ── Event subtype tables ─────────────────────────────────────────────
        stmt.execute("""
            CREATE TABLE text_events (
                event_id  TEXT PRIMARY KEY REFERENCES events(id) ON DELETE CASCADE,
                content   TEXT NOT NULL
            )
            """);

        stmt.execute("""
            CREATE TABLE thinking_events (
                event_id  TEXT PRIMARY KEY REFERENCES events(id) ON DELETE CASCADE,
                content   TEXT NOT NULL
            )
            """);

        stmt.execute("""
            CREATE TABLE tool_call_events (
                event_id          TEXT PRIMARY KEY REFERENCES events(id) ON DELETE CASCADE,
                tool_name         TEXT NOT NULL,
                tool_kind         TEXT,
                category          TEXT,
                client_id         TEXT,
                display_name      TEXT,
                arguments         TEXT,
                result            TEXT,
                input_size_bytes  INTEGER NOT NULL DEFAULT 0,
                output_size_bytes INTEGER NOT NULL DEFAULT 0,
                duration_ms       INTEGER NOT NULL DEFAULT 0,
                success           INTEGER NOT NULL DEFAULT 1,
                error_message     TEXT,
                status            TEXT,
                file_path         TEXT,
                auto_denied       INTEGER NOT NULL DEFAULT 0,
                denial_reason     TEXT,
                is_mcp            INTEGER
            )
            """);
        stmt.execute("CREATE INDEX idx_tc_tool_name ON tool_call_events(tool_name)");
        stmt.execute("CREATE INDEX idx_tc_client ON tool_call_events(client_id)");
        stmt.execute("CREATE INDEX idx_tc_is_mcp ON tool_call_events(is_mcp)");

        stmt.execute("""
            CREATE TABLE sub_agent_events (
                event_id      TEXT PRIMARY KEY REFERENCES events(id) ON DELETE CASCADE,
                agent_type    TEXT NOT NULL,
                description   TEXT,
                prompt_text   TEXT,
                result_text   TEXT,
                status        TEXT,
                call_id       TEXT,
                auto_denied   INTEGER NOT NULL DEFAULT 0,
                denial_reason TEXT
            )
            """);

        stmt.execute("""
            CREATE TABLE nudge_events (
                event_id  TEXT PRIMARY KEY REFERENCES events(id) ON DELETE CASCADE,
                text      TEXT NOT NULL,
                nudge_id  TEXT
            )
            """);

        // ── Commits produced during a turn ───────────────────────────────────
        stmt.execute("""
            CREATE TABLE commits (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                turn_id     TEXT NOT NULL REFERENCES turns(id) ON DELETE CASCADE,
                commit_hash TEXT NOT NULL,
                UNIQUE(turn_id, commit_hash)
            )
            """);
        stmt.execute("CREATE INDEX idx_commits_turn ON commits(turn_id)");

        // ── Hook executions (one row per hook fire for a tool call) ──────────
        stmt.execute("""
            CREATE TABLE hook_executions (
                id              INTEGER PRIMARY KEY AUTOINCREMENT,
                tool_event_id   TEXT NOT NULL REFERENCES events(id) ON DELETE CASCADE,
                trigger_kind    TEXT NOT NULL,
                entry_id        TEXT NOT NULL,
                command         TEXT,
                exit_code       INTEGER,
                duration_ms     INTEGER NOT NULL DEFAULT 0,
                input_payload   TEXT,
                output_payload  TEXT,
                outcome         TEXT NOT NULL,
                outcome_reason  TEXT,
                timestamp       TEXT NOT NULL
            )
            """);
        stmt.execute("CREATE INDEX idx_hook_tool ON hook_executions(tool_event_id)");
        stmt.execute("CREATE INDEX idx_hook_time ON hook_executions(timestamp)");
    }

    /**
     * V2: add UNIQUE constraint to commits table (idempotent for existing databases).
     */
    private static void applyV2(@NotNull Statement stmt) throws SQLException {
        stmt.execute(
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_commits_unique ON commits(turn_id, commit_hash)");
    }

    /**
     * V3: make {@code is_mcp} nullable — {@code NULL} means unknown (pending MCP server
     * confirmation), {@code 1} means confirmed MCP, {@code 0} means confirmed non-MCP.
     *
     * <p>SQLite does not support {@code ALTER COLUMN}, so the table is rebuilt.
     * Existing rows are copied verbatim: previous {@code is_mcp = 1} values (confirmed
     * by {@code enrichToolCallStats}) are preserved; previous {@code is_mcp = 0} values
     * (set by the now-removed initial guess) remain as-is for historical data.
     */
    private static void applyV3(@NotNull Statement stmt) throws SQLException {
        stmt.execute("PRAGMA foreign_keys = OFF");
        stmt.execute("ALTER TABLE tool_call_events RENAME TO tool_call_events_old");
        stmt.execute("""
            CREATE TABLE tool_call_events (
                event_id          TEXT PRIMARY KEY REFERENCES events(id) ON DELETE CASCADE,
                tool_name         TEXT NOT NULL,
                tool_kind         TEXT,
                category          TEXT,
                client_id         TEXT,
                display_name      TEXT,
                arguments         TEXT,
                result            TEXT,
                input_size_bytes  INTEGER NOT NULL DEFAULT 0,
                output_size_bytes INTEGER NOT NULL DEFAULT 0,
                duration_ms       INTEGER NOT NULL DEFAULT 0,
                success           INTEGER NOT NULL DEFAULT 1,
                error_message     TEXT,
                status            TEXT,
                file_path         TEXT,
                auto_denied       INTEGER NOT NULL DEFAULT 0,
                denial_reason     TEXT,
                is_mcp            INTEGER
            )
            """);
        stmt.execute("""
            INSERT INTO tool_call_events (event_id, tool_name, tool_kind, category, client_id,
                display_name, arguments, result, input_size_bytes, output_size_bytes, duration_ms,
                success, error_message, status, file_path, auto_denied, denial_reason, is_mcp)
            SELECT event_id, tool_name, tool_kind, category, client_id,
                display_name, arguments, result, input_size_bytes, output_size_bytes, duration_ms,
                success, error_message, status, file_path, auto_denied, denial_reason, is_mcp
            FROM tool_call_events_old
            """);
        stmt.execute("DROP TABLE tool_call_events_old");
        stmt.execute("CREATE INDEX idx_tc_tool_name ON tool_call_events(tool_name)");
        stmt.execute("CREATE INDEX idx_tc_client ON tool_call_events(client_id)");
        stmt.execute("CREATE INDEX idx_tc_is_mcp ON tool_call_events(is_mcp)");
        stmt.execute("PRAGMA foreign_keys = ON");
    }

    /**
     * V4: add {@code source} column to {@code nudge_events}.
     * Default {@code 'human'} is used for existing rows where the source is unknown.
     * A best-effort update reclassifies rows whose old {@code nudge_id} prefix was {@code 'reprimand-'}
     * (the legacy numbered-ID format) to {@code 'native_tool_reprimand'}.
     */
    private static void applyV4(@NotNull Statement stmt) throws SQLException {
        stmt.execute(
            "ALTER TABLE nudge_events ADD COLUMN source TEXT NOT NULL DEFAULT 'human'");
        stmt.execute(
            "UPDATE nudge_events SET source = 'native_tool_reprimand' WHERE nudge_id LIKE 'reprimand-%'");
    }

    /**
     * V5: Adds a {@code plugin_version} column to {@code tool_call_events} so each
     * tool call record carries the plugin version that processed it.
     */
    private static void applyV5(@NotNull Statement stmt) throws SQLException {
        stmt.execute("ALTER TABLE tool_call_events ADD COLUMN plugin_version TEXT");
    }

    /**
     * V6: Knowledge Graph — PSI dependency graph stored alongside conversation history.
     * Three tables: nodes (named PSI elements), edges (typed directed dependencies),
     * and file_index (content hashes for incremental re-indexing).
     */
    private static void applyV6(@NotNull Statement stmt) throws SQLException {
        stmt.execute("""
            CREATE TABLE graph_nodes (
                id           TEXT    PRIMARY KEY,
                label        TEXT    NOT NULL,
                kind         TEXT    NOT NULL,
                fqn          TEXT,
                source_file  TEXT    NOT NULL,
                source_line  INTEGER,
                language     TEXT    NOT NULL,
                indexed_at   INTEGER NOT NULL
            )
            """);
        stmt.execute("CREATE INDEX idx_gn_file ON graph_nodes(source_file)");
        stmt.execute("CREATE INDEX idx_gn_fqn  ON graph_nodes(fqn) WHERE fqn IS NOT NULL");
        stmt.execute("CREATE INDEX idx_gn_kind ON graph_nodes(kind)");

        stmt.execute("""
            CREATE TABLE graph_edges (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                source_id   TEXT    NOT NULL REFERENCES graph_nodes(id) ON DELETE CASCADE,
                target_id   TEXT    NOT NULL REFERENCES graph_nodes(id) ON DELETE CASCADE,
                relation    TEXT    NOT NULL,
                source_file TEXT,
                source_line INTEGER
            )
            """);
        stmt.execute("CREATE INDEX idx_ge_src ON graph_edges(source_id)");
        stmt.execute("CREATE INDEX idx_ge_tgt ON graph_edges(target_id)");
        stmt.execute("CREATE INDEX idx_ge_rel ON graph_edges(relation)");

        stmt.execute("""
            CREATE TABLE graph_file_index (
                path         TEXT    PRIMARY KEY,
                content_hash TEXT    NOT NULL,
                indexed_at   INTEGER NOT NULL,
                node_count   INTEGER NOT NULL DEFAULT 0,
                edge_count   INTEGER NOT NULL DEFAULT 0
            )
            """);
    }

    /**
     * V7: Git commit history — stores commit metadata and file-level changes.
     * Enables "why was this file changed?" queries without running git blame in real-time.
     */
    private static void applyV7(@NotNull Statement stmt) throws SQLException {
        stmt.execute("""
            CREATE TABLE graph_commits (
                hash         TEXT PRIMARY KEY,
                short_hash   TEXT NOT NULL,
                message      TEXT NOT NULL,
                author       TEXT NOT NULL,
                author_email TEXT,
                timestamp    TEXT NOT NULL,
                branch       TEXT,
                indexed_at   INTEGER NOT NULL
            )
            """);
        stmt.execute("CREATE INDEX idx_gc_time ON graph_commits(timestamp DESC)");
        stmt.execute("CREATE INDEX idx_gc_author ON graph_commits(author)");
        stmt.execute("CREATE INDEX idx_gc_branch ON graph_commits(branch)");

        stmt.execute("""
            CREATE TABLE graph_commit_files (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                commit_hash TEXT NOT NULL REFERENCES graph_commits(hash) ON DELETE CASCADE,
                file_path   TEXT NOT NULL,
                change_type TEXT NOT NULL,
                UNIQUE(commit_hash, file_path)
            )
            """);
        stmt.execute("CREATE INDEX idx_gcf_commit ON graph_commit_files(commit_hash)");
        stmt.execute("CREATE INDEX idx_gcf_file ON graph_commit_files(file_path)");
    }

    /**
     * V8: Add root_type column to graph_file_index so files can be filtered
     * by directory type (sources, test_sources, resources, etc.) without
     * re-querying the IDE's ProjectFileIndex at read time.
     */
    private static void applyV8(@NotNull Statement stmt) throws SQLException {
        stmt.execute("ALTER TABLE graph_file_index ADD COLUMN root_type TEXT NOT NULL DEFAULT 'sources'");
        stmt.execute("CREATE INDEX idx_gfi_root_type ON graph_file_index(root_type)");
    }

    /**
     * V9: the conversation inside a sub-agent (its text, reasoning and tool calls).
     *
     * <p>Kept in a table of its own rather than as {@code events} rows so that everything that
     * queries {@code events} / {@code tool_call_events} (statistics, the code-graph dashboard, history
     * search, per-turn replay) keeps seeing only the main agent's activity. One row per child, with
     * the content columns of the three child types sharing the table; unused columns stay NULL.
     */
    private static void applyV9(@NotNull Statement stmt) throws SQLException {
        stmt.execute("""
            CREATE TABLE sub_agent_children (
                id                  TEXT PRIMARY KEY,
                sub_agent_event_id  TEXT NOT NULL REFERENCES events(id) ON DELETE CASCADE,
                sequence_num        INTEGER NOT NULL,
                child_type          TEXT NOT NULL,
                timestamp           TEXT,
                agent_name          TEXT,
                model               TEXT,
                content             TEXT,
                tool_name           TEXT,
                tool_kind           TEXT,
                arguments           TEXT,
                result              TEXT,
                status              TEXT
            )
            """);
        stmt.execute(
            "CREATE INDEX idx_sac_parent ON sub_agent_children(sub_agent_event_id, sequence_num)");
    }

    /**
     * V10: session navigation and prompt annotations.
     *
     * <ul>
     *   <li>{@code turns.git_info_inferred}: 1 when the branch was derived from linked commits
     *       rather than captured at turn time.</li>
     *   <li>Backfill of {@code git_branch_at_start/end} from {@code commits} joined to
     *       {@code graph_commits.branch}, for turns that never captured a branch.</li>
     *   <li>{@code idx_tc_file_path}: file to tool-call lookups (prompt annotations).</li>
     *   <li>{@code turns_fts}: FTS5 index over prompt text, kept in sync by triggers. Optional: if
     *       the SQLite build has no FTS5, the readers fall back to {@code LIKE}.</li>
     *   <li>{@code line_attribution}: which turn (prompt) last wrote which lines of a file through
     *       an editing tool call.</li>
     * </ul>
     */
    private static void applyV10(@NotNull Statement stmt) throws SQLException {
        stmt.execute("ALTER TABLE turns ADD COLUMN git_info_inferred INTEGER NOT NULL DEFAULT 0");

        // Indexes first: the backfill below correlates commits/turns per row.
        stmt.execute("CREATE INDEX IF NOT EXISTS idx_tc_file_path ON tool_call_events(file_path)");
        stmt.execute("CREATE INDEX IF NOT EXISTS idx_commits_hash ON commits(commit_hash)");
        stmt.execute("CREATE INDEX IF NOT EXISTS idx_commits_turn ON commits(turn_id)");

        stmt.execute("""
            UPDATE turns SET
                git_branch_at_start = (
                    SELECT gc.branch FROM commits c
                    JOIN graph_commits gc ON gc.hash = c.commit_hash
                    WHERE c.turn_id = turns.id AND gc.branch IS NOT NULL AND gc.branch != ''
                    ORDER BY gc.timestamp LIMIT 1),
                git_info_inferred = 1
            WHERE (git_branch_at_start IS NULL OR git_branch_at_start = '')
              AND EXISTS (
                    SELECT 1 FROM commits c
                    JOIN graph_commits gc ON gc.hash = c.commit_hash
                    WHERE c.turn_id = turns.id AND gc.branch IS NOT NULL AND gc.branch != '')
            """);
        stmt.execute("""
            UPDATE turns SET git_branch_at_end = git_branch_at_start
            WHERE git_info_inferred = 1 AND git_branch_at_end IS NULL
            """);

        createPromptSearchIndex(stmt);

        stmt.execute("""
            CREATE TABLE line_attribution (
                id             INTEGER PRIMARY KEY AUTOINCREMENT,
                turn_id        TEXT NOT NULL REFERENCES turns(id) ON DELETE CASCADE,
                file_path      TEXT NOT NULL,
                timestamp      TEXT NOT NULL,
                kind           TEXT NOT NULL,
                start_line     INTEGER NOT NULL,
                end_line       INTEGER NOT NULL,
                content_hash   TEXT NOT NULL,
                inferred       INTEGER NOT NULL DEFAULT 0
            )
            """);
        stmt.execute("CREATE INDEX idx_la_file ON line_attribution(file_path, timestamp)");
        stmt.execute("CREATE INDEX idx_la_turn ON line_attribution(turn_id)");
    }

    /**
     * V11: {@code line_attribution.file_hash} is the hash of the whole file at the time the rows were
     * written. On load it tells whether line numbers are still exact or must be re-anchored because
     * the file changed while the IDE was closed.
     */
    private static void applyV11(@NotNull Statement stmt) throws SQLException {
        stmt.execute("ALTER TABLE line_attribution ADD COLUMN file_hash TEXT");
    }

    /**
     * V12: {@code agent_sessions} maps a conversation to each agent's own session for it, so reopening the
     * conversation can resume that session instead of exporting a copy. {@code last_turn_id} is the last turn
     * sent to that agent session: when it is not the conversation's last turn, the session is missing turns.
     */
    private static void applyV12(@NotNull Statement stmt) throws SQLException {
        stmt.execute("""
            CREATE TABLE agent_sessions (
                conversation_id   TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
                profile_id        TEXT NOT NULL,
                agent_session_id  TEXT NOT NULL,
                last_turn_id      TEXT,
                updated_at        TEXT NOT NULL,
                PRIMARY KEY (conversation_id, profile_id)
            )
            """);
    }

    /**
     * V13: {@code idx_ge_file} on {@code graph_edges(source_file)}. Re-indexing one file deletes its edges
     * by {@code source_file}, and the dependents/dependencies walks join on it; without the index each of
     * those scanned the whole edge table.
     */
    private static void applyV13(@NotNull Statement stmt) throws SQLException {
        stmt.execute("CREATE INDEX IF NOT EXISTS idx_ge_file ON graph_edges(source_file)");
    }

    /**
     * Creates the FTS5 prompt index, its sync triggers and populates it from existing turns.
     * A SQLite build without FTS5 is tolerated: the index is simply absent.
     */
    private static void createPromptSearchIndex(@NotNull Statement stmt) {
        try {
            // Self-contained (not external-content): turns has a TEXT primary key, so its implicit rowid
            // is not stable across VACUUM. The index is keyed by turn id instead.
            stmt.execute("""
                CREATE VIRTUAL TABLE turns_fts USING fts5(
                    turn_id UNINDEXED, prompt_text, tokenize='unicode61')
                """);
            stmt.execute("""
                CREATE TRIGGER turns_fts_ai AFTER INSERT ON turns BEGIN
                    INSERT INTO turns_fts(turn_id, prompt_text) VALUES (new.id, new.prompt_text);
                END
                """);
            stmt.execute("""
                CREATE TRIGGER turns_fts_ad AFTER DELETE ON turns BEGIN
                    DELETE FROM turns_fts WHERE turn_id = old.id;
                END
                """);
            stmt.execute("""
                CREATE TRIGGER turns_fts_au AFTER UPDATE OF prompt_text ON turns BEGIN
                    DELETE FROM turns_fts WHERE turn_id = old.id;
                    INSERT INTO turns_fts(turn_id, prompt_text) VALUES (new.id, new.prompt_text);
                END
                """);
            stmt.execute("INSERT INTO turns_fts(turn_id, prompt_text) SELECT id, prompt_text FROM turns");
        } catch (SQLException e) {
            LOG.warn("FTS5 unavailable; session search will use LIKE matching: " + e.getMessage());
            // Never leave a half-built index behind: readers would treat it as usable.
            for (String drop : new String[]{
                "DROP TRIGGER IF EXISTS turns_fts_ai", "DROP TRIGGER IF EXISTS turns_fts_ad",
                "DROP TRIGGER IF EXISTS turns_fts_au", "DROP TABLE IF EXISTS turns_fts"}) {
                try {
                    stmt.execute(drop);
                } catch (SQLException ignored) {
                    // best effort
                }
            }
        }
    }
}
