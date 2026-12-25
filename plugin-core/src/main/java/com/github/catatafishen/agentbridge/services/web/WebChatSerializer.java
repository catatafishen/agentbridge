package com.github.catatafishen.agentbridge.services.web;

import com.github.catatafishen.agentbridge.bridge.ContextFileRef;
import com.github.catatafishen.agentbridge.bridge.EntryData;
import com.github.catatafishen.agentbridge.bridge.FileRef;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Turns conversation entries into the JSON the web UI renders its transcript from.
 *
 * <p>Every object has {@code id}, {@code type} and {@code ts}; the remaining fields depend on the
 * type. Tool input and output are cut to {@link #MAX_DETAIL_CHARS}: a transcript on a phone shows
 * what a tool did, and megabytes of output would be sent on every update of the call.</p>
 */
public final class WebChatSerializer {

    public static final int MAX_DETAIL_CHARS = 4000;
    /**
     * How many entries of a sub-agent's own conversation are sent: the newest, which end in its result.
     */
    public static final int MAX_SUBAGENT_CHILDREN = 200;

    private static final String TEXT = "text";
    private static final String STATUS = "status";
    private static final String DESCRIPTION = "description";
    private static final String FILES = "files";

    private WebChatSerializer() {
    }

    public static @NotNull JsonObject entry(@NotNull EntryData entry) {
        JsonObject json = new JsonObject();
        json.addProperty("id", entry.getEntryId());
        json.addProperty("ts", entry.getTimestamp());
        switch (entry) {
            case EntryData.Prompt prompt -> prompt(json, prompt);
            case EntryData.Text text -> {
                json.addProperty("type", TEXT);
                json.addProperty(TEXT, text.getRaw());
            }
            case EntryData.Thinking thinking -> {
                json.addProperty("type", "thinking");
                json.addProperty(TEXT, thinking.getRaw());
            }
            case EntryData.ToolCall tool -> toolCall(json, tool);
            case EntryData.SubAgent subAgent -> subAgent(json, subAgent);
            case EntryData.TurnStats stats -> turnStats(json, stats);
            case EntryData.ContextFiles files -> contextFiles(json, files);
            case EntryData.Status status -> {
                json.addProperty("type", STATUS);
                json.addProperty("icon", status.getIcon());
                json.addProperty("message", status.getMessage());
            }
            case EntryData.SessionSeparator separator -> {
                json.addProperty("type", "separator");
                json.addProperty("agent", separator.getAgent());
            }
            case EntryData.Nudge nudge -> {
                json.addProperty("type", "nudge");
                json.addProperty(TEXT, nudge.getText());
                json.addProperty("source", nudge.getSource().getSerialized());
            }
            // A kind added later must be visible as missing rather than drawn as something else.
            default -> {
                json.addProperty("type", "unknown");
                json.addProperty("kind", entry.getClass().getSimpleName());
            }
        }
        return json;
    }

    private static void prompt(JsonObject json, EntryData.Prompt prompt) {
        json.addProperty("type", "prompt");
        json.addProperty(TEXT, prompt.getText());
        JsonArray files = new JsonArray();
        if (prompt.getContextFiles() != null) {
            for (ContextFileRef ref : prompt.getContextFiles()) {
                JsonObject file = new JsonObject();
                file.addProperty("name", ref.getName());
                file.addProperty("path", ref.getPath());
                file.addProperty("line", ref.getLine());
                files.add(file);
            }
        }
        json.add(FILES, files);
    }

    private static void toolCall(JsonObject json, EntryData.ToolCall tool) {
        json.addProperty("type", "tool");
        json.addProperty("title", tool.getTitle());
        json.addProperty("kind", tool.getKind());
        json.addProperty(STATUS, tool.getStatus());
        json.addProperty(DESCRIPTION, tool.getDescription());
        json.addProperty("tool", tool.getPluginTool());
        json.addProperty("denied", tool.getAutoDenied());
        json.addProperty("denialReason", tool.getDenialReason());
        addDetail(json, "arguments", tool.getArguments());
        addDetail(json, "result", tool.getResult());
    }

    /**
     * A sub-agent with its own conversation ({@code children}: its text, thinking and tool calls,
     * in the same format as top-level entries). The conversation is attached when the sub-agent
     * finishes, so a running one has none yet. Only the newest {@link #MAX_SUBAGENT_CHILDREN} are
     * sent, marked with {@code childrenTruncated}.
     */
    private static void subAgent(JsonObject json, EntryData.SubAgent subAgent) {
        json.addProperty("type", "subagent");
        json.addProperty("agentType", subAgent.getAgentType());
        json.addProperty(DESCRIPTION, subAgent.getDescription());
        json.addProperty(STATUS, subAgent.getStatus());
        addDetail(json, "prompt", subAgent.getPrompt());
        addDetail(json, "result", subAgent.getResult());
        List<EntryData> children = subAgent.getChildren();
        int from = Math.max(0, children.size() - MAX_SUBAGENT_CHILDREN);
        JsonArray array = new JsonArray();
        for (EntryData child : children.subList(from, children.size())) array.add(entry(child));
        json.add("children", array);
        if (from > 0) json.addProperty("childrenTruncated", true);
    }

    private static void turnStats(JsonObject json, EntryData.TurnStats stats) {
        json.addProperty("type", "stats");
        json.addProperty("durationMs", stats.getDurationMs());
        json.addProperty("inputTokens", stats.getInputTokens());
        json.addProperty("outputTokens", stats.getOutputTokens());
        json.addProperty("costUsd", stats.getCostUsd());
        json.addProperty("toolCalls", stats.getToolCallCount());
        json.addProperty("linesAdded", stats.getLinesAdded());
        json.addProperty("linesRemoved", stats.getLinesRemoved());
        json.addProperty("model", stats.getModel());
    }

    private static void contextFiles(JsonObject json, EntryData.ContextFiles contextFiles) {
        json.addProperty("type", FILES);
        JsonArray files = new JsonArray();
        for (FileRef ref : contextFiles.getFiles()) {
            JsonObject file = new JsonObject();
            file.addProperty("name", ref.getName());
            file.addProperty("path", ref.getPath());
            files.add(file);
        }
        json.add(FILES, files);
    }

    /**
     * Adds {@code value} under {@code name}, cut to {@link #MAX_DETAIL_CHARS}; a cut value is
     * marked with {@code <name>Truncated} so the UI can say that it is not the whole text.
     */
    private static void addDetail(JsonObject json, String name, @Nullable String value) {
        if (value == null) {
            json.addProperty(name, (String) null);
            return;
        }
        boolean cut = value.length() > MAX_DETAIL_CHARS;
        json.addProperty(name, cut ? value.substring(0, MAX_DETAIL_CHARS) : value);
        if (cut) json.addProperty(name + "Truncated", true);
    }
}
