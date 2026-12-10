package com.github.catatafishen.agentbridge.session.exporters;

import com.github.catatafishen.agentbridge.bridge.EntryData;
import com.github.catatafishen.agentbridge.services.AgentProfileManager;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.util.SystemProperties;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * Exports {@link EntryData} list into OpenCode's native SQLite format.
 *
 * <p>OpenCode 2 stores sessions in {@code opencode.db} with drizzle-managed tables. The rows
 * written here have the shape OpenCode 2 reads, so {@code session/resume} can pick the
 * conversation up:</p>
 *
 * <ul>
 *   <li>{@code session_v2} requires {@code project_id}, {@code slug}, {@code directory},
 *       {@code version}, {@code time_created}, {@code time_updated}</li>
 *   <li>Messages live in {@code session_message} ({@code type}/{@code seq} columns, parts
 *       embedded as a {@code content} array inside {@code data}); the legacy
 *       {@code message}/{@code part} tables are not read for new sessions</li>
 *   <li>{@code event_sequence} must carry the last used {@code seq} for the session</li>
 *   <li>Session lookup by id does not scope by project; the {@code directory} column must
 *       match the cwd the ACP client sends with the resume request</li>
 * </ul>
 *
 * <p>Without a {@code session_v2} table (no database yet, one OpenCode has not migrated, or
 * one from OpenCode 1) the export is skipped: tables written here would not match what
 * OpenCode's own migrations later expect.</p>
 */
public final class OpenCodeClientExporter {

    private static final Logger LOG = Logger.getInstance(OpenCodeClientExporter.class);
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final String SELF_AGENT = AgentProfileManager.OPENCODE_PROFILE_ID;
    private static final String IMPORTED_TITLE = "AgentBridge Session";
    private static final String FIELD_INPUT = "input";
    private static final String ROLE_ASSISTANT = "assistant";
    private static final String REASONING = "reasoning";
    private static final String FIELD_CREATED = "created";
    private static final String COMPLETED = "completed";
    private static final String IMPORTED = "imported";
    private static final String DEFAULT_AGENT = "build";
    private static final String FIELD_AGENT = "agent";
    private static final String FIELD_PROVIDER_ID = "providerID";
    private static final String FIELD_OUTPUT = "output";
    private static final String FIELD_STATUS = "status";

    private OpenCodeClientExporter() {
    }

    @NotNull
    public static Path defaultDbPath() {
        String xdgData = System.getenv("XDG_DATA_HOME");
        if (xdgData != null && !xdgData.isEmpty()) {
            return Path.of(xdgData, "opencode", "opencode.db");
        }
        return Path.of(SystemProperties.getUserHome(), ".local", "share", "opencode", "opencode.db");
    }

    /**
     * Opens a SQLite connection, ensuring the JDBC driver is loaded first.
     * IntelliJ plugins use a custom classloader that {@link java.sql.DriverManager}
     * does not search, so we must explicitly load the driver class.
     */
    @NotNull
    private static Connection openSqlite(@NotNull Path dbPath) throws SQLException {
        try {
            Class.forName("org.sqlite.JDBC");
        } catch (ClassNotFoundException e) {
            throw new SQLException("SQLite JDBC driver not found on classpath", e);
        }
        Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        try (Statement stmt = conn.createStatement()) {
            stmt.execute("PRAGMA journal_mode=WAL");
        }
        return conn;
    }

    /**
     * Exports a list of {@link EntryData} entries to OpenCode's native SQLite database.
     *
     * @param entries       the UI entries to export
     * @param dbPath        path to the OpenCode database file
     * @param projectDir    the project directory (used as the session's {@code directory} field)
     * @param maxTotalChars budget for the exported text, or 0 for no limit
     * @return the new session ID (e.g. {@code ses_XXXX}), or {@code null} if export failed
     */
    @Nullable
    public static String exportSession(
        @NotNull List<EntryData> entries,
        @NotNull Path dbPath,
        @NotNull String projectDir,
        int maxTotalChars) {

        entries = trimEntriesToBudget(entries, maxTotalChars);
        entries = stripTrailingPendingPrompt(entries);

        if (entries.isEmpty()) return null;

        if (!hasExportableEntries(entries)) return null;

        if (!Files.exists(dbPath)) {
            LOG.warn("No OpenCode database at " + dbPath + "; skipping the session export");
            return null;
        }

        try (Connection conn = openSqlite(dbPath)) {
            if (!tableExists(conn, "session_v2")) {
                LOG.warn("OpenCode database at " + dbPath + " has no session_v2 table; skipping the session export");
                return null;
            }
            return exportSessionV2(conn, generateId("ses"), entries, projectDir);
        } catch (SQLException e) {
            LOG.warn("Failed to export session to OpenCode database: " + dbPath, e);
            return null;
        }
    }

    private static boolean hasExportableEntries(@NotNull List<EntryData> entries) {
        for (EntryData e : entries) {
            if (e instanceof EntryData.Prompt || e instanceof EntryData.Text
                || e instanceof EntryData.Thinking || e instanceof EntryData.ToolCall
                || e instanceof EntryData.SubAgent) {
                return true;
            }
        }
        return false;
    }

    /**
     * The parts of the assistant message being built, with the agent and model of its first entry.
     */
    private static final class PendingAssistant {
        private List<JsonObject> parts = new ArrayList<>();
        private String agent;
        private String model;

        void add(@NotNull JsonObject part, @Nullable String agent, @Nullable String model) {
            if (parts.isEmpty()) {
                this.agent = agent;
                this.model = model;
            }
            parts.add(part);
        }

        boolean isEmpty() {
            return parts.isEmpty();
        }

        /**
         * The parts, with the foreign-agent note applied; starts an empty message.
         */
        @NotNull
        List<JsonObject> takeParts() {
            List<JsonObject> taken = parts;
            applyForeignAgentPrefix(taken, agent);
            parts = new ArrayList<>();
            return taken;
        }

        /**
         * The message as v2 {@code data}; starts an empty message.
         */
        @NotNull
        JsonObject takeV2(long time) {
            String takenAgent = agent;
            String takenModel = model;
            return buildV2AssistantData(takenAgent, takenModel, takeParts(), time);
        }
    }

    @NotNull
    private static JsonObject textPart(@NotNull String text) {
        JsonObject part = new JsonObject();
        part.addProperty("type", "text");
        part.addProperty("text", text);
        return part;
    }

    private static JsonObject buildSubAgentPart(@NotNull EntryData.SubAgent subAgent) {
        return textPart(SubAgentReport.exportText(subAgent));
    }

    private static @NotNull List<EntryData> trimEntriesToBudget(@NotNull List<EntryData> entries, int maxTotalChars) {
        return EntryBudgetTrimmer.trimEntriesToBudget(entries, maxTotalChars);
    }

    /**
     * Removes the trailing pending {@link EntryData.Prompt} from the entry list, if present.
     *
     * <p>When exporting conversation history to OpenCode, the most recent user prompt is always
     * the <em>current pending message</em> — it will be sent again via {@code session/prompt}.
     * Including it in the exported history causes OpenCode to see it twice (once in history,
     * once as the new {@code session/prompt} message), leading to confused responses where the
     * model tries to answer "both" the historical and the current copy.
     *
     * <p>Orphaned prompts that appear <em>earlier</em> in the list (unanswered turns from failed
     * sessions) are intentionally preserved — they provide useful recovery context.
     */
    @NotNull
    static List<EntryData> stripTrailingPendingPrompt(@NotNull List<EntryData> entries) {
        for (int i = entries.size() - 1; i >= 0; i--) {
            EntryData e = entries.get(i);
            if (e instanceof EntryData.Prompt) {
                List<EntryData> trimmed = new ArrayList<>(entries);
                trimmed.remove(i);
                return trimmed;
            }
            if (e instanceof EntryData.Text || e instanceof EntryData.Thinking
                || e instanceof EntryData.ToolCall || e instanceof EntryData.SubAgent) {
                // Last meaningful entry has an assistant response — nothing trailing to strip
                return entries;
            }
            // Non-content entries (Status, TurnStats, SessionSeparator, ContextFiles): keep scanning
        }
        return entries;
    }

    /**
     * Prefixes the first text part of an assistant message with a foreign-agent attribution note.
     *
     * <p>When a turn was answered by a different agent (e.g. "copilot"), OpenCode would otherwise
     * interpret that response as its own prior work. Adding a clear attribution prevents the model
     * from treating another agent's analysis as something it did itself.
     *
     * <p>No-ops if {@code agent} is null, empty, or matches {@value #SELF_AGENT} (case-insensitive).
     * The case-insensitive comparison is intentional: {@link com.github.catatafishen.agentbridge.bridge.EntryData.Text#getAgent()}
     * stores the profile's display name (e.g. {@code "OpenCode"}), while {@code SELF_AGENT} is the
     * profile ID ({@code "opencode"}).
     */
    static void applyForeignAgentPrefix(@NotNull List<JsonObject> parts, @Nullable String agent) {
        if (agent == null || agent.isEmpty() || SELF_AGENT.equalsIgnoreCase(agent)) return;
        String note = "[Note: this response was provided by agent '" + agent + "', not by you.]\n\n";
        for (JsonObject part : parts) {
            if ("text".equals(part.has("type") ? part.get("type").getAsString() : "")) {
                part.addProperty("text", note + part.get("text").getAsString());
                return;
            }
        }
        // No text part found — prepend a dedicated text note
        parts.add(0, textPart(note.strip()));
    }

    /**
     * Generates an OpenCode-style prefixed ID (e.g. {@code ses_abc123...}).
     * Uses a UUID as the random component, encoded as base-36 alphanumeric.
     */
    @NotNull
    private static String generateId(@NotNull String prefix) {
        return EntryBudgetTrimmer.generateId(prefix);
    }

    /** Returns {@code true} when the database contains the given table. */
    static boolean tableExists(@NotNull Connection conn, @NotNull String table) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /**
     * Writes the conversation against the OpenCode 2.x schema: one {@code session_v2} row,
     * {@code session_message} rows with parts embedded in a {@code content} array, and an
     * {@code event_sequence} watermark matching the last used {@code seq}. Project rows are
     * never created here; v2 resolves and persists projects itself on startup.
     */
    @Nullable
    private static String exportSessionV2(
        @NotNull Connection conn,
        @NotNull String sessionId,
        @NotNull List<EntryData> entries,
        @NotNull String projectDir) throws SQLException {

        long now = System.currentTimeMillis();
        boolean previousAutoCommit = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try {
            String projectId = resolveProjectIdV2(conn, projectDir);
            insertSessionV2(conn, sessionId, projectId, projectDir, latestSessionVersionV2(conn), now);

            int messageCount = processEntriesV2(conn, sessionId, entries, now);
            upsertEventSequence(conn, sessionId, Math.max(messageCount - 1, 0));

            conn.commit();
            LOG.info("Exported session to OpenCode 2.x storage: " + sessionId
                + " (project=" + projectId + ", messages=" + messageCount + ")");
            return sessionId;
        } catch (SQLException | RuntimeException e) {
            conn.rollback();
            throw e;
        } finally {
            conn.setAutoCommit(previousAutoCommit);
        }
    }

    /**
     * Finds the project id v2 associates with this directory: the row whose worktree is the
     * enclosing git repository root, else the row for the directory itself, else the literal
     * {@code global} id v2 assigns to sessions with no resolvable project.
     */
    @NotNull
    static String resolveProjectIdV2(@NotNull Connection conn, @NotNull String projectDir) throws SQLException {
        Path gitRoot = findGitRoot(projectDir);
        if (gitRoot != null) {
            String id = findProjectByWorktree(conn, gitRoot.toString());
            if (id != null) return id;
        }
        String id = findProjectByWorktree(conn, Path.of(projectDir).toString());
        return id != null ? id : "global";
    }

    /**
     * Walks up from {@code projectDir} looking for a {@code .git} entry, mirroring how v2
     * resolves a directory to its enclosing repository. Returns {@code null} outside any repo.
     */
    @Nullable
    static Path findGitRoot(@NotNull String projectDir) {
        Path dir = Path.of(projectDir).toAbsolutePath().normalize();
        while (dir != null) {
            if (Files.exists(dir.resolve(".git"))) return dir;
            dir = dir.getParent();
        }
        return null;
    }

    @Nullable
    private static String findProjectByWorktree(@NotNull Connection conn, @NotNull String worktree) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM project WHERE worktree = ?")) {
            ps.setString(1, worktree.replace('\\', '/'));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    /**
     * Copies the version string from the most recent v2 session so exported rows are
     * indistinguishable from native ones; v2 treats the value as informational only.
     */
    @NotNull
    private static String latestSessionVersionV2(@NotNull Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT version FROM session_v2 ORDER BY time_created DESC LIMIT 1")) {
            String version = rs.next() ? rs.getString(1) : null;
            return version != null ? version : "2.0.0";
        }
    }

    /** A random two-word slug (adjective-noun) for the session. */
    @NotNull
    private static String generateSlug() {
        String[] adjectives = {"calm", "bold", "kind", "warm", "cool", "fair", "wise", "keen"};
        String[] nouns = {"river", "cliff", "grove", "meadow", "ridge", "trail", "haven", "crest"};
        java.util.concurrent.ThreadLocalRandom random = java.util.concurrent.ThreadLocalRandom.current();
        return adjectives[random.nextInt(adjectives.length)] + "-" + nouns[random.nextInt(nouns.length)];
    }

    /**
     * Inserts the {@code session_v2} row. {@code directory} is normalized to forward slashes
     * because v2 compares it against its own normalized cwd form on every lookup, and
     * {@code path} is the session directory relative to the git root (empty at the root
     * itself), matching how v2 populates the column.
     */
    private static void insertSessionV2(
        @NotNull Connection conn,
        @NotNull String sessionId,
        @NotNull String projectId,
        @NotNull String projectDir,
        @NotNull String version,
        long now) throws SQLException {
        Path gitRoot = findGitRoot(projectDir);
        String relativePath = "";
        if (gitRoot != null) {
            String relative = gitRoot.toAbsolutePath().normalize()
                .relativize(Path.of(projectDir).toAbsolutePath().normalize()).toString().replace('\\', '/');
            if (!relative.isEmpty()) relativePath = relative;
        }
        try (PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO session_v2 (id, project_id, slug, directory, path, title, version, "
                + "time_created, time_updated) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, sessionId);
            ps.setString(2, projectId);
            ps.setString(3, generateSlug());
            ps.setString(4, projectDir.replace('\\', '/'));
            ps.setString(5, relativePath);
            ps.setString(6, IMPORTED_TITLE);
            ps.setString(7, version);
            ps.setLong(8, now);
            ps.setLong(9, now);
            ps.executeUpdate();
        }
    }

    /**
     * Writes one {@code session_message} row per message: each prompt is a user message, and the
     * entries between two prompts share one assistant message, the strict user/assistant chain
     * OpenCode expects. Parts are embedded in a {@code content} array; {@code seq} starts at 0.
     */
    private static int processEntriesV2(
        @NotNull Connection conn,
        @NotNull String sessionId,
        @NotNull List<EntryData> entries,
        long startTime) throws SQLException {

        long prevTime = startTime;
        int seq = 0;
        int messageCount = 0;
        PendingAssistant pending = new PendingAssistant();

        for (EntryData entry : entries) {
            switch (entry) {
                case EntryData.Prompt prompt -> {
                    if (!pending.isEmpty()) {
                        prevTime++;
                        insertSessionMessage(conn, sessionId, ROLE_ASSISTANT, seq++, pending.takeV2(prevTime), prevTime);
                        messageCount++;
                    }
                    prevTime++;
                    insertSessionMessage(conn, sessionId, "user", seq++,
                        buildV2UserData(prompt.getText(), prevTime), prevTime);
                    messageCount++;
                }
                case EntryData.Text text -> pending.add(textPart(text.getRaw()), text.getAgent(), text.getModel());
                case EntryData.Thinking thinking -> pending.add(
                    buildV2ReasoningContent(thinking.getRaw(), prevTime), thinking.getAgent(), thinking.getModel());
                case EntryData.ToolCall toolCall -> pending.add(
                    buildV2ToolContent(toolCall, prevTime), toolCall.getAgent(), toolCall.getModel());
                case EntryData.SubAgent subAgent -> pending.add(
                    buildSubAgentPart(subAgent), subAgent.getAgent(), subAgent.getModel());
                default -> {
                    // Skip: Status, TurnStats, ContextFiles, SessionSeparator
                }
            }
        }

        if (!pending.isEmpty()) {
            prevTime++;
            insertSessionMessage(conn, sessionId, ROLE_ASSISTANT, seq, pending.takeV2(prevTime), prevTime);
            messageCount++;
        }

        return messageCount;
    }

    private static void insertSessionMessage(
        @NotNull Connection conn,
        @NotNull String sessionId,
        @NotNull String type,
        int seq,
        @NotNull JsonObject data,
        long time) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO session_message (id, session_id, type, seq, time_created, time_updated, data) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, generateId("msg"));
            ps.setString(2, sessionId);
            ps.setString(3, type);
            ps.setInt(4, seq);
            ps.setLong(5, time);
            ps.setLong(6, time);
            ps.setString(7, GSON.toJson(data));
            ps.executeUpdate();
        }
    }

    /**
     * Records the last used {@code seq} for the session. v2 reads this watermark to know
     * which events a session has already consumed, so it must not lag behind the rows we
     * just wrote.
     */
    private static void upsertEventSequence(@NotNull Connection conn, @NotNull String sessionId, int lastSeq) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO event_sequence (aggregate_id, seq, owner_id) VALUES (?, ?, NULL) "
                + "ON CONFLICT(aggregate_id) DO UPDATE SET seq = excluded.seq, owner_id = NULL")) {
            ps.setString(1, sessionId);
            ps.setInt(2, lastSeq);
            ps.executeUpdate();
        }
    }

    /** v2 user payload: plain text plus empty attachment arrays, mirroring native rows. */
    @NotNull
    static JsonObject buildV2UserData(@NotNull String text, long time) {
        JsonObject data = new JsonObject();
        data.addProperty("text", text);
        data.add("files", new JsonArray());
        data.add("agents", new JsonArray());
        JsonObject timeObj = new JsonObject();
        timeObj.addProperty(FIELD_CREATED, time);
        data.add("time", timeObj);
        return data;
    }

    /** v2 assistant payload: model info and token counters at message level, parts inside {@code content}. */
    @NotNull
    static JsonObject buildV2AssistantData(@Nullable String agent, @Nullable String model, @NotNull List<JsonObject> content, long time) {
        String modelId = (model != null && !model.isEmpty()) ? model : IMPORTED;
        String agentName = (agent != null && !agent.isEmpty()) ? agent : DEFAULT_AGENT;

        JsonObject data = new JsonObject();
        data.addProperty(FIELD_AGENT, agentName);
        JsonObject modelObj = new JsonObject();
        modelObj.addProperty(FIELD_PROVIDER_ID, IMPORTED);
        modelObj.addProperty("id", modelId);
        modelObj.addProperty("variant", "default");
        data.add("model", modelObj);
        JsonArray contentArray = new JsonArray();
        content.forEach(contentArray::add);
        data.add("content", contentArray);
        data.addProperty("cost", 0);
        JsonObject cache = new JsonObject();
        cache.addProperty("read", 0);
        cache.addProperty("write", 0);
        JsonObject tokens = new JsonObject();
        tokens.addProperty(FIELD_INPUT, 0);
        tokens.addProperty(FIELD_OUTPUT, 0);
        tokens.addProperty(REASONING, 0);
        tokens.add("cache", cache);
        data.add("tokens", tokens);
        JsonObject timeObj = new JsonObject();
        timeObj.addProperty(FIELD_CREATED, time);
        timeObj.addProperty(COMPLETED, time);
        data.add("time", timeObj);
        return data;
    }

    /** v2 reasoning entry; timestamps use the {@code created}/{@code completed} pair. */
    @NotNull
    static JsonObject buildV2ReasoningContent(@NotNull String text, long time) {
        JsonObject content = new JsonObject();
        content.addProperty("type", REASONING);
        content.addProperty("text", text);
        JsonObject timeObj = new JsonObject();
        timeObj.addProperty(FIELD_CREATED, time);
        timeObj.addProperty(COMPLETED, time);
        content.add("time", timeObj);
        return content;
    }

    /**
     * v2 tool entry. A completed call carries its output as a text entry inside
     * {@code state.content}; an unfinished one is recorded as interrupted, the same shape
     * v2's own migration produces for calls it cannot replay.
     */
    @NotNull
    static JsonObject buildV2ToolContent(@NotNull EntryData.ToolCall toolCall, long time) {
        JsonObject result = new JsonObject();
        result.addProperty("type", "tool");
        result.addProperty("id", toolCall.getEntryId());
        result.addProperty("name", ExportUtils.exportMcpToolName(toolCall, ExportUtils.OPENCODE_MCP_PREFIX));

        JsonObject state = new JsonObject();
        state.add(FIELD_INPUT, parseToolInput(toolCall.getArguments()));
        if (toolCall.getResult() != null) {
            state.addProperty(FIELD_STATUS, COMPLETED);
            JsonArray outputContent = new JsonArray();
            outputContent.add(textPart(toolCall.getResult()));
            state.add("content", outputContent);
        } else {
            state.addProperty(FIELD_STATUS, "error");
            JsonObject error = new JsonObject();
            error.addProperty("type", "tool.interrupted");
            error.addProperty("message", "Tool execution was interrupted before export");
            state.add("error", error);
        }
        result.add("state", state);

        JsonObject timeObj = new JsonObject();
        timeObj.addProperty(FIELD_CREATED, time);
        if (toolCall.getResult() != null) timeObj.addProperty(COMPLETED, time);
        result.add("time", timeObj);
        return result;
    }

    /**
     * Parses tool call arguments into the JSON object v2 expects. Non-object or unparsable
     * payloads are wrapped in a {@code raw} key so the value still decodes as an object.
     */
    @NotNull
    static JsonObject parseToolInput(@Nullable String argsStr) {
        if (argsStr != null && !argsStr.isBlank()) {
            try {
                JsonElement parsed = JsonParser.parseString(argsStr);
                if (parsed.isJsonObject()) return parsed.getAsJsonObject();
            } catch (Exception ignored) {
                // fall through to the raw wrapper below
            }
        }
        JsonObject wrapper = new JsonObject();
        if (argsStr != null && !argsStr.isBlank()) wrapper.addProperty("raw", argsStr);
        return wrapper;
    }
}
