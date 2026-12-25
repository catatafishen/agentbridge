package com.github.catatafishen.agentbridge.services.web;

import com.github.catatafishen.agentbridge.services.LiveToolCallEntry;
import com.github.catatafishen.agentbridge.services.hooks.HookStageResult;
import com.github.catatafishen.agentbridge.ui.side.PlanProgress;
import com.github.catatafishen.agentbridge.ui.side.TodoDatabaseReader.TodoItem;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNull;

import java.util.List;

/**
 * The JSON of the web UI's Activity view: the agent's recent tool calls, one call in full, and
 * the contents of its session directory.
 *
 * <p>The list of calls carries no input or output, so it stays small enough to send on every
 * change; the browser asks for one call's details when it is opened.</p>
 */
public final class WebActivitySerializer {

    /**
     * The newest calls sent in a snapshot; the browser keeps as many.
     */
    static final int MAX_TOOL_CALLS = 100;

    private static final String KEY_STATUS = "status";

    private WebActivitySerializer() {
    }

    /**
     * The newest {@link #MAX_TOOL_CALLS} of {@code entries} (oldest first), as summaries.
     */
    public static @NotNull JsonArray toolCalls(@NotNull List<LiveToolCallEntry> entries) {
        JsonArray array = new JsonArray();
        for (LiveToolCallEntry entry : entries.subList(Math.max(0, entries.size() - MAX_TOOL_CALLS), entries.size())) {
            array.add(toolCall(entry));
        }
        return array;
    }

    public static @NotNull JsonObject toolCall(@NotNull LiveToolCallEntry entry) {
        JsonObject json = new JsonObject();
        json.addProperty("id", entry.callId());
        json.addProperty("title", entry.displayName());
        json.addProperty("tool", entry.toolName());
        if (entry.category() != null) json.addProperty("kind", entry.category());
        json.addProperty(KEY_STATUS, status(entry));
        json.addProperty("started", entry.timestamp().toEpochMilli());
        if (!entry.isRunning()) json.addProperty("durationMs", entry.durationMs());
        json.addProperty("hooks", entry.hookStages().size());
        return json;
    }

    /**
     * A call with its input and output, which the IDE keeps up to 8,000 characters of each.
     */
    public static @NotNull JsonObject toolCallDetail(@NotNull LiveToolCallEntry entry) {
        JsonObject json = toolCall(entry);
        json.addProperty("input", entry.input());
        if (entry.originalInput() != null) json.addProperty("originalInput", entry.originalInput());
        json.addProperty("output", entry.output());
        JsonArray stages = new JsonArray();
        for (HookStageResult stage : entry.hookStages()) {
            JsonObject s = new JsonObject();
            s.addProperty("trigger", stage.trigger());
            s.addProperty("script", stage.scriptName());
            s.addProperty("outcome", stage.outcome());
            s.addProperty("durationMs", stage.durationMs());
            if (stage.detail() != null) s.addProperty("detail", stage.detail());
            stages.add(s);
        }
        json.add("hookStages", stages);
        return json;
    }

    static @NotNull String status(@NotNull LiveToolCallEntry entry) {
        if (entry.isRunning()) return "running";
        return Boolean.TRUE.equals(entry.success()) ? "complete" : "failed";
    }

    public static @NotNull JsonObject session(@NotNull WebSessionContent content) {
        JsonObject json = new JsonObject();
        json.addProperty("available", content.available());
        if (content.plan() != null) {
            PlanProgress progress = PlanProgress.of(content.plan());
            JsonObject plan = new JsonObject();
            plan.addProperty("markdown", content.plan());
            plan.addProperty("truncated", content.planTruncated());
            plan.addProperty("done", progress.done());
            plan.addProperty("total", progress.total());
            json.add("plan", plan);
        }
        JsonArray todos = new JsonArray();
        for (TodoItem item : content.todos()) {
            JsonObject todo = new JsonObject();
            todo.addProperty("id", item.id());
            todo.addProperty("title", item.title());
            if (item.description() != null) todo.addProperty("description", item.description());
            todo.addProperty(KEY_STATUS, item.status());
            todos.add(todo);
        }
        json.add("todos", todos);
        JsonArray files = new JsonArray();
        for (WebSessionContent.SessionFile file : content.files()) {
            JsonObject f = new JsonObject();
            f.addProperty("path", file.path());
            f.addProperty("size", file.size());
            f.addProperty("modified", file.modified());
            files.add(f);
        }
        json.add("files", files);
        json.addProperty("filesTruncated", content.filesTruncated());
        return json;
    }
}
