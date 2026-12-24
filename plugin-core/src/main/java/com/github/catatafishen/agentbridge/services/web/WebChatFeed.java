package com.github.catatafishen.agentbridge.services.web;

import com.github.catatafishen.agentbridge.bridge.EntryData;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The conversation as the web UI sees it: a snapshot of the transcript plus the events that
 * change it.
 *
 * <p>The chat panel reports every change here after it has updated its own entry store. Entries
 * are sent whole ({@value #ENTRY_EVENT}) except streamed text, which is sent as the appended part
 * ({@value #DELTA_EVENT}). Whatever waits for the user (permission requests, a question, nudges
 * not yet delivered) is tracked here and sent as one object ({@value #PENDING_EVENT}) each time it
 * changes, so a browser never has to reconstruct it from individual events.</p>
 *
 * <p>Nothing is serialised or published while the web server is not running.</p>
 */
public final class WebChatFeed {

    public static final String ENTRY_EVENT = "chat.entry";
    public static final String DELTA_EVENT = "chat.delta";
    public static final String REMOVE_EVENT = "chat.remove";
    public static final String RESET_EVENT = "chat.reset";
    public static final String PENDING_EVENT = "chat.pending";
    public static final String NOTICE_EVENT = "chat.notice";

    /**
     * How many of the newest entries a snapshot holds. Older ones are reached through History.
     */
    public static final int SNAPSHOT_ENTRIES = 300;

    /**
     * Streamed text arrives hundreds of times a second; it is sent on at this interval.
     */
    static final long DELTA_INTERVAL_MILLIS = 80;

    /**
     * Runs a task once after a delay.
     */
    public interface Scheduler {
        void schedule(@NotNull Runnable task, long delayMillis);
    }

    /**
     * One answer the user can pick for a question.
     */
    public record Option(@NotNull String label, @NotNull String text) {
    }

    private record Permission(String tool, String description) {
    }

    private record Question(String reqId, String text, List<Option> options, long deadline) {
    }

    private final WebEventBus events;
    private final BooleanSupplier active;
    private final Scheduler scheduler;
    private final LongSupplier clock;
    private final Consumer<WebNotifier.Kind> attention;

    private final Map<String, Permission> permissions = new LinkedHashMap<>();
    private final Map<String, String> nudges = new LinkedHashMap<>();
    private @Nullable Question question;
    private @Nullable Supplier<List<EntryData>> entries;

    private @Nullable String deltaId;
    private @Nullable String deltaType;
    private int deltaOffset;
    private final StringBuilder deltaText = new StringBuilder();
    private boolean flushScheduled;

    /**
     * @param active    whether anything can be listening, i.e. the web server is running
     * @param clock     current time in epoch milliseconds
     * @param attention told when a new permission request or question starts waiting for the user
     */
    public WebChatFeed(@NotNull WebEventBus events, @NotNull BooleanSupplier active,
                       @NotNull Scheduler scheduler, @NotNull LongSupplier clock,
                       @NotNull Consumer<WebNotifier.Kind> attention) {
        this.events = events;
        this.active = active;
        this.scheduler = scheduler;
        this.clock = clock;
        this.attention = attention;
    }

    /**
     * Sets where snapshots read the transcript from; {@code null} when the chat panel is gone.
     */
    public synchronized void attach(@Nullable Supplier<List<EntryData>> entries) {
        this.entries = entries;
        if (entries == null) {
            permissions.clear();
            nudges.clear();
            question = null;
        }
        reset();
    }

    /**
     * An entry was added or changed.
     */
    public synchronized void entryChanged(@Nullable EntryData entry) {
        if (entry == null || !active.getAsBoolean()) return;
        flushDelta();
        events.publish(ENTRY_EVENT, WebChatSerializer.entry(entry));
    }

    /**
     * {@code text} was appended to a streaming text or thinking entry.
     *
     * @param lengthAfter the length of the entry's text including {@code text}. Sent on as the
     *                    offset at which the appended part starts, so a browser whose snapshot
     *                    already holds part of it does not show that part twice.
     */
    public synchronized void textAppended(@NotNull EntryData entry, @NotNull String text, int lengthAfter) {
        if (!active.getAsBoolean()) return;
        String id = entry.getEntryId();
        if (!id.equals(deltaId)) {
            flushDelta();
            deltaId = id;
            deltaType = entry instanceof EntryData.Thinking ? "thinking" : "text";
            deltaOffset = lengthAfter - text.length();
        }
        deltaText.append(text);
        if (!flushScheduled) {
            flushScheduled = true;
            scheduler.schedule(this::flushScheduledDelta, DELTA_INTERVAL_MILLIS);
        }
    }

    public synchronized void entryRemoved(@NotNull String entryId) {
        if (!active.getAsBoolean()) return;
        flushDelta();
        JsonObject data = new JsonObject();
        data.addProperty("id", entryId);
        events.publish(REMOVE_EVENT, data);
    }

    /**
     * The transcript changed in a way that is not sent entry by entry (cleared, history loaded):
     * browsers fetch a new snapshot.
     */
    public synchronized void reset() {
        discardDelta();
        if (!active.getAsBoolean()) return;
        events.publish(RESET_EVENT, new JsonObject());
    }

    /**
     * A message that is shown in the chat but is not part of the saved conversation.
     *
     * @param level {@code error} or {@code info}
     */
    public synchronized void notice(@NotNull String level, @NotNull String message) {
        if (!active.getAsBoolean()) return;
        flushDelta();
        JsonObject data = new JsonObject();
        data.addProperty("level", level);
        data.addProperty("message", message);
        events.publish(NOTICE_EVENT, data);
    }

    public synchronized void permissionRequested(@NotNull String reqId, @NotNull String tool,
                                                 @NotNull String description) {
        boolean isNew = permissions.put(reqId, new Permission(tool, description)) == null;
        publishPending();
        if (isNew && active.getAsBoolean()) attention.accept(WebNotifier.Kind.PERMISSION);
    }

    public synchronized void permissionResolved(@NotNull String reqId) {
        if (permissions.remove(reqId) != null) publishPending();
    }

    /**
     * A question replaces the one before it: the panel only ever waits for one answer.
     */
    public synchronized void questionAsked(@NotNull String reqId, @NotNull String text,
                                           @NotNull List<Option> options, long deadlineEpochMillis) {
        boolean isNew = question == null || !question.reqId().equals(reqId);
        question = new Question(reqId, text, List.copyOf(options), deadlineEpochMillis);
        publishPending();
        if (isNew && active.getAsBoolean()) attention.accept(WebNotifier.Kind.QUESTION);
    }

    public synchronized void questionExtended(@NotNull String reqId, long deadlineEpochMillis) {
        Question current = question;
        if (current == null || !current.reqId().equals(reqId)) return;
        question = new Question(reqId, current.text(), current.options(), deadlineEpochMillis);
        publishPending();
    }

    public synchronized void questionResolved(@NotNull String reqId) {
        Question current = question;
        if (current == null || !current.reqId().equals(reqId)) return;
        question = null;
        publishPending();
    }

    public synchronized void nudgeQueued(@NotNull String id, @NotNull String text) {
        nudges.put(id, text);
        publishPending();
    }

    public synchronized void nudgeDone(@NotNull String id) {
        if (nudges.remove(id) != null) publishPending();
    }

    /**
     * The newest entries and everything that waits for the user.
     */
    public synchronized @NotNull JsonObject snapshot() {
        Supplier<List<EntryData>> source = entries;
        List<EntryData> all = source != null ? source.get() : List.of();
        int from = Math.max(0, all.size() - SNAPSHOT_ENTRIES);
        JsonArray array = new JsonArray();
        for (EntryData entry : all.subList(from, all.size())) array.add(WebChatSerializer.entry(entry));
        JsonObject snapshot = new JsonObject();
        snapshot.add("entries", array);
        snapshot.addProperty("truncated", from > 0);
        snapshot.add("pending", pending());
        return snapshot;
    }

    private void publishPending() {
        if (!active.getAsBoolean()) return;
        flushDelta();
        events.publish(PENDING_EVENT, pending());
    }

    private JsonObject pending() {
        JsonArray permissionArray = new JsonArray();
        permissions.forEach((reqId, permission) -> {
            JsonObject item = new JsonObject();
            item.addProperty("reqId", reqId);
            item.addProperty("tool", permission.tool());
            item.addProperty("description", permission.description());
            permissionArray.add(item);
        });
        JsonArray nudgeArray = new JsonArray();
        nudges.forEach((id, text) -> {
            JsonObject item = new JsonObject();
            item.addProperty("id", id);
            item.addProperty("text", text);
            nudgeArray.add(item);
        });
        JsonObject pending = new JsonObject();
        pending.add("permissions", permissionArray);
        pending.add("question", questionJson());
        pending.add("nudges", nudgeArray);
        return pending;
    }

    /**
     * The open question, or JSON null. One whose deadline has passed is dropped: the IDE retires
     * its card without telling anyone, and the tool that asked has stopped waiting.
     */
    private @Nullable JsonObject questionJson() {
        Question current = question;
        if (current == null) return null;
        if (current.deadline() <= clock.getAsLong()) {
            question = null;
            return null;
        }
        JsonArray options = new JsonArray();
        for (Option option : current.options()) {
            JsonObject item = new JsonObject();
            item.addProperty("label", option.label());
            item.addProperty("text", option.text());
            options.add(item);
        }
        JsonObject json = new JsonObject();
        json.addProperty("reqId", current.reqId());
        json.addProperty("question", current.text());
        json.add("options", options);
        json.addProperty("deadline", current.deadline());
        return json;
    }

    private synchronized void flushScheduledDelta() {
        flushScheduled = false;
        flushDelta();
    }

    /**
     * Sends the buffered streamed text. Called before any other event so the order of events is
     * the order in which things happened.
     */
    private void flushDelta() {
        if (deltaId == null || deltaText.isEmpty()) return;
        JsonObject data = new JsonObject();
        data.addProperty("id", deltaId);
        data.addProperty("type", deltaType);
        data.addProperty("offset", deltaOffset);
        data.addProperty("text", deltaText.toString());
        // The entry may keep streaming: the next part starts where this one ends.
        deltaOffset += deltaText.length();
        deltaText.setLength(0);
        events.publish(DELTA_EVENT, data);
    }

    private void discardDelta() {
        deltaId = null;
        deltaType = null;
        deltaOffset = 0;
        deltaText.setLength(0);
    }
}
