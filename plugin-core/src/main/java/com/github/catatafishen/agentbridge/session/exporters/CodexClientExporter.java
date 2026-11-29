package com.github.catatafishen.agentbridge.session.exporters;

import com.github.catatafishen.agentbridge.bridge.EntryData;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.util.SystemProperties;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class CodexClientExporter {

    private static final Logger LOG = Logger.getInstance(CodexClientExporter.class);
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private static final String F_TYPE = "type";
    private static final String F_CONTENT = "content";
    private static final String F_TIMESTAMP = "timestamp";

    private static final java.security.SecureRandom RANDOM = new java.security.SecureRandom();

    private CodexClientExporter() {
    }

    @NotNull
    public static Path defaultSessionsDir() {
        return Path.of(SystemProperties.getUserHome(), ".codex", "sessions");
    }

    @NotNull
    public static Path defaultDbPath() {
        return Path.of(SystemProperties.getUserHome(), ".codex", "codex.db");
    }

    @Nullable
    public static String exportSession(
        @NotNull List<EntryData> entries,
        @NotNull Path sessionsDir,
        @NotNull Path dbPath) {
        return exportSession(entries, sessionsDir, dbPath, null);
    }

    @Nullable
    public static String exportSession(
        @NotNull List<EntryData> entries,
        @NotNull Path sessionsDir,
        @NotNull Path dbPath,
        @Nullable String cwd) {
        if (entries.isEmpty() || entries.stream().noneMatch(e -> e instanceof EntryData.Prompt)) return null;

        try {
            String threadId = newUuidV7().toString();
            // Codex looks up rollouts at sessions/YYYY/MM/DD/rollout-<timestamp>-<thread-id>.jsonl
            java.time.ZonedDateTime now = java.time.ZonedDateTime.now(java.time.ZoneId.systemDefault());
            Path sessionDir = sessionsDir
                .resolve(String.format("%04d", now.getYear()))
                .resolve(String.format("%02d", now.getMonthValue()))
                .resolve(String.format("%02d", now.getDayOfMonth()));
            Files.createDirectories(sessionDir);

            String stamp = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH-mm-ss").format(now);
            Path rolloutFile = sessionDir.resolve("rollout-" + stamp + "-" + threadId + ".jsonl");
            writeRolloutFile(entries, rolloutFile, threadId, cwd);

            long createdAt = findCreatedAt(entries);

            if (Files.exists(dbPath)) {
                insertThread(dbPath, threadId, rolloutFile.toString(), createdAt);
            }

            LOG.info("Exported v2 session to Codex: " + threadId);
            return threadId;
        } catch (IOException e) {
            LOG.warn("Failed to export v2 session to Codex", e);
            return null;
        }
    }

    /**
     * Generates a time-ordered UUIDv7 (48-bit unix-ms timestamp, version 7, RFC 4122 variant),
     * matching the thread-id format used by native Codex threads.
     */
    public static UUID newUuidV7() {
        long millis = System.currentTimeMillis();
        long msb = (millis << 16) | 0x7000L | (RANDOM.nextLong() & 0x0FFFL);
        long lsb = (RANDOM.nextLong() & 0x3FFFFFFFFFFFFFFFL) | 0x8000000000000000L;
        return new UUID(msb, lsb);
    }

    private static long findCreatedAt(@NotNull List<EntryData> entries) {
        long createdAt = System.currentTimeMillis() / 1000;
        for (EntryData entry : entries) {
            String ts = entry.getTimestamp();
            if (!ts.isEmpty()) {
                return parseCreatedAt(ts, createdAt);
            }
        }
        return createdAt;
    }

    private static long parseCreatedAt(@NotNull String timestamp, long fallback) {
        try {
            return Instant.parse(timestamp).toEpochMilli() / 1000;
        } catch (Exception e) {
            LOG.debug("Could not parse timestamp for Codex export: " + timestamp, e);
            return fallback;
        }
    }

    /**
     * Writes a rollout JSONL file for testing. A random thread ID is generated and cwd is null.
     * Use {@link #writeRolloutFile(List, Path, String, String)} when the thread ID and cwd are known.
     */
    static void writeRolloutFile(@NotNull List<EntryData> entries, @NotNull Path rolloutFile) throws IOException {
        writeRolloutFile(entries, rolloutFile, UUID.randomUUID().toString(), null);
    }

    /**
     * Writes a native Codex rollout JSONL file.
     *
     * <p>Format: a {@code session_meta} header line, followed by each content item as a
     * {@code response_item}. Every line, the header included, is an envelope with its fields under
     * {@code payload}; {@code codex thread/resume} refuses a rollout whose header is flat or
     * has no {@code cwd}.</p>
     */
    static void writeRolloutFile(
        @NotNull List<EntryData> entries,
        @NotNull Path rolloutFile,
        @NotNull String threadId,
        @Nullable String cwd) throws IOException {
        StringBuilder sb = new StringBuilder();
        String timestamp = Instant.now().toString();

        writeSessionMeta(sb, threadId, timestamp, cwd);

        for (EntryData entry : entries) {
            writeEntryItem(entry, sb, timestamp);
        }
        Files.writeString(rolloutFile, sb.toString(), StandardCharsets.UTF_8,
            StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
    }

    private static void writeEntryItem(
        @NotNull EntryData entry,
        @NotNull StringBuilder sb,
        @NotNull String timestamp) {
        switch (entry) {
            case EntryData.Prompt prompt -> {
                JsonObject item = new JsonObject();
                item.addProperty(F_TYPE, "message");
                item.addProperty("role", "user");
                JsonArray content = new JsonArray();
                JsonObject inputText = new JsonObject();
                inputText.addProperty(F_TYPE, "input_text");
                inputText.addProperty("text", prompt.getText());
                content.add(inputText);
                item.add(F_CONTENT, content);
                writeResponseItem(sb, item, timestamp);
            }
            case EntryData.Text text -> {
                String raw = text.getRaw();
                if (!raw.isEmpty()) {
                    JsonObject item = new JsonObject();
                    item.addProperty(F_TYPE, "message");
                    item.addProperty("role", "assistant");
                    JsonArray content = new JsonArray();
                    JsonObject outputText = new JsonObject();
                    outputText.addProperty(F_TYPE, "output_text");
                    outputText.addProperty("text", raw);
                    content.add(outputText);
                    item.add(F_CONTENT, content);
                    writeResponseItem(sb, item, timestamp);
                }
            }
            case EntryData.Thinking thinking -> {
                String raw = thinking.getRaw();
                if (!raw.isEmpty()) {
                    JsonObject item = new JsonObject();
                    item.addProperty(F_TYPE, "reasoning");
                    JsonArray content = new JsonArray();
                    JsonObject reasoningText = new JsonObject();
                    reasoningText.addProperty(F_TYPE, "reasoning_text");
                    reasoningText.addProperty("text", raw);
                    content.add(reasoningText);
                    item.add(F_CONTENT, content);
                    writeResponseItem(sb, item, timestamp);
                }
            }
            case EntryData.ToolCall toolCall -> {
                String callId = UUID.randomUUID().toString();
                // Use the canonical tool name (not the display title) so the restored rollout
                // exposes the same agentbridge_<tool> names the model recognizes; titles are
                // sometimes custom chip/run-config labels that are not valid tool names.
                String toolName = ExportUtils.normalizeToolNameForCodex(ExportUtils.canonicalToolName(toolCall));

                JsonObject callItem = new JsonObject();
                callItem.addProperty(F_TYPE, "function_call");
                callItem.addProperty("call_id", callId);
                callItem.addProperty("name", toolName);
                callItem.addProperty("arguments", toolCall.getArguments() != null ? toolCall.getArguments() : "{}");
                writeResponseItem(sb, callItem, timestamp);

                JsonObject outputItem = new JsonObject();
                outputItem.addProperty(F_TYPE, "function_call_output");
                outputItem.addProperty("call_id", callId);
                outputItem.addProperty("output", toolCall.getResult() != null ? toolCall.getResult() : "");
                writeResponseItem(sb, outputItem, timestamp);
            }
            case EntryData.SubAgent subAgent -> writeEntryItem(SubAgentReport.asText(subAgent), sb, timestamp);
            default -> {
                // Skip Status, TurnStats, ContextFiles, SessionSeparator
            }
        }
    }

    private static void writeSessionMeta(
        @NotNull StringBuilder sb,
        @NotNull String threadId,
        @NotNull String timestamp,
        @Nullable String cwd) {
        JsonObject meta = new JsonObject();
        meta.addProperty("id", threadId);
        meta.addProperty(F_TIMESTAMP, timestamp);
        if (cwd != null) {
            meta.addProperty("cwd", cwd);
        }
        meta.addProperty("originator", "intellij-copilot-plugin");
        meta.addProperty("cli_version", "0.0.0");
        meta.addProperty("source", "vscode");
        meta.addProperty("model_provider", "openai");
        writeEnvelope(sb, "session_meta", meta, timestamp);
    }

    private static void writeResponseItem(
        @NotNull StringBuilder sb,
        @NotNull JsonObject payload,
        @NotNull String timestamp) {
        writeEnvelope(sb, "response_item", payload, timestamp);
    }

    private static void writeEnvelope(
        @NotNull StringBuilder sb,
        @NotNull String type,
        @NotNull JsonObject payload,
        @NotNull String timestamp) {
        JsonObject envelope = new JsonObject();
        envelope.addProperty(F_TYPE, type);
        envelope.addProperty(F_TIMESTAMP, timestamp);
        envelope.add("payload", payload);
        sb.append(GSON.toJson(envelope)).append('\n');
    }

    private static void insertThread(@NotNull Path dbPath, @NotNull String threadId,
                                     @NotNull String rolloutPath, long createdAt) {
        String url = "jdbc:sqlite:" + dbPath;
        try {
            Class.forName("org.sqlite.JDBC");
        } catch (ClassNotFoundException e) {
            LOG.warn("SQLite JDBC driver not found on classpath", e);
            return;
        }
        try (Connection conn = DriverManager.getConnection(url);
             Statement pragmaStmt = conn.createStatement()) {
            pragmaStmt.execute("PRAGMA journal_mode=WAL");

            pragmaStmt.execute("""
                CREATE TABLE IF NOT EXISTS threads (
                    id TEXT PRIMARY KEY,
                    rollout_path TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    archived INTEGER DEFAULT 0,
                    memory_mode TEXT
                )""");

            long now = System.currentTimeMillis() / 1000;
            try (PreparedStatement ps = conn.prepareStatement(
                "INSERT OR REPLACE INTO threads (id, rollout_path, created_at, updated_at, archived) VALUES (?, ?, ?, ?, 0)")) {
                ps.setString(1, threadId);
                ps.setString(2, rolloutPath);
                ps.setLong(3, createdAt);
                ps.setLong(4, now);
                ps.executeUpdate();
            }
            LOG.info("Inserted Codex thread record: " + threadId);
        } catch (SQLException e) {
            LOG.warn("Failed to insert Codex thread record into " + dbPath, e);
        }
    }
}
