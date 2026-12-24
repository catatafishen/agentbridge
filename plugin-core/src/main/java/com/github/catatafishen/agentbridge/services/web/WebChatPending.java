package com.github.catatafishen.agentbridge.services.web;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Everything in the chat that waits for the user or for the turn to end: permission requests,
 * the open question, nudges not yet delivered and messages queued for after the turn.
 *
 * <p>Each change reports whether it changed anything, so {@link WebChatFeed} publishes only real
 * changes. Not thread-safe: the feed guards it.</p>
 */
final class WebChatPending {

    record Question(@NotNull String reqId, @NotNull String text, @NotNull List<WebChatFeed.Option> options,
                    @NotNull List<WebChatFeed.Action> actions, long deadline) {
    }

    private record Permission(String tool, String description) {
    }

    private record Queued(String text, @Nullable String caption) {
    }

    private final Map<String, Permission> permissions = new LinkedHashMap<>();
    private final Map<String, String> nudges = new LinkedHashMap<>();
    private final Map<String, Queued> queued = new LinkedHashMap<>();
    private @Nullable Question question;

    void clear() {
        permissions.clear();
        nudges.clear();
        queued.clear();
        question = null;
    }

    /**
     * @return whether the request is new
     */
    boolean addPermission(@NotNull String reqId, @NotNull String tool, @NotNull String description) {
        return permissions.put(reqId, new Permission(tool, description)) == null;
    }

    boolean removePermission(@NotNull String reqId) {
        return permissions.remove(reqId) != null;
    }

    /**
     * A question replaces the one before it: the panel only ever waits for one answer.
     *
     * @return whether it is a different question from the one open before
     */
    boolean ask(@NotNull Question asked) {
        boolean isNew = question == null || !question.reqId().equals(asked.reqId());
        question = asked;
        return isNew;
    }

    boolean extendQuestion(@NotNull String reqId, long deadline) {
        Question current = question;
        if (current == null || !current.reqId().equals(reqId)) return false;
        question = new Question(reqId, current.text(), current.options(), current.actions(), deadline);
        return true;
    }

    boolean resolveQuestion(@NotNull String reqId) {
        Question current = question;
        if (current == null || !current.reqId().equals(reqId)) return false;
        question = null;
        return true;
    }

    void addNudge(@NotNull String id, @NotNull String text) {
        nudges.put(id, text);
    }

    boolean removeNudge(@NotNull String id) {
        return nudges.remove(id) != null;
    }

    void queue(@NotNull String id, @NotNull String text, @Nullable String caption) {
        queued.put(id, new Queued(text, caption));
    }

    boolean captionQueued(@NotNull String id, @NotNull String caption) {
        Queued current = queued.get(id);
        if (current == null || caption.equals(current.caption())) return false;
        queued.put(id, new Queued(current.text(), caption));
        return true;
    }

    boolean unqueue(@NotNull String id) {
        return queued.remove(id) != null;
    }

    /**
     * Removes the first queued message with this text, as the IDE's panel does.
     */
    boolean unqueueText(@NotNull String text) {
        String trimmed = text.trim();
        for (Map.Entry<String, Queued> entry : queued.entrySet()) {
            if (entry.getValue().text().trim().equals(trimmed)) {
                queued.remove(entry.getKey());
                return true;
            }
        }
        return false;
    }

    /**
     * @param now current time in epoch milliseconds. A question whose deadline has passed is
     *            dropped: the IDE retires its card without telling anyone, and the tool that
     *            asked has stopped waiting.
     */
    @NotNull JsonObject toJson(long now) {
        JsonArray permissionArray = new JsonArray();
        permissions.forEach((reqId, permission) -> {
            JsonObject item = new JsonObject();
            item.addProperty("reqId", reqId);
            item.addProperty("tool", permission.tool());
            item.addProperty("description", permission.description());
            permissionArray.add(item);
        });
        JsonArray nudgeArray = new JsonArray();
        nudges.forEach((id, text) -> nudgeArray.add(idAndText(id, text)));
        JsonArray queuedArray = new JsonArray();
        queued.forEach((id, message) -> {
            JsonObject item = idAndText(id, message.text());
            if (message.caption() != null) item.addProperty("caption", message.caption());
            queuedArray.add(item);
        });
        JsonObject pending = new JsonObject();
        pending.add("permissions", permissionArray);
        pending.add("question", questionJson(now));
        pending.add("nudges", nudgeArray);
        pending.add("queued", queuedArray);
        return pending;
    }

    private @Nullable JsonObject questionJson(long now) {
        Question current = question;
        if (current == null) return null;
        if (current.deadline() <= now) {
            question = null;
            return null;
        }
        JsonArray options = new JsonArray();
        for (WebChatFeed.Option option : current.options()) {
            JsonObject item = new JsonObject();
            item.addProperty("label", option.label());
            item.addProperty("text", option.text());
            options.add(item);
        }
        JsonArray actions = new JsonArray();
        for (WebChatFeed.Action action : current.actions()) {
            JsonObject item = new JsonObject();
            item.addProperty("label", action.label());
            item.addProperty("tool", action.tool());
            item.addProperty("style", action.style());
            actions.add(item);
        }
        JsonObject json = new JsonObject();
        json.addProperty("reqId", current.reqId());
        json.addProperty("question", current.text());
        json.add("options", options);
        json.add("actions", actions);
        json.addProperty("deadline", current.deadline());
        return json;
    }

    private static JsonObject idAndText(String id, String text) {
        JsonObject item = new JsonObject();
        item.addProperty("id", id);
        item.addProperty("text", text);
        return item;
    }
}
