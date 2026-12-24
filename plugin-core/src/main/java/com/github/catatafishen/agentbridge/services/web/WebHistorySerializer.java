package com.github.catatafishen.agentbridge.services.web;

import com.github.catatafishen.agentbridge.bridge.EntryData;
import com.github.catatafishen.agentbridge.session.db.ConversationService;
import com.github.catatafishen.agentbridge.session.db.SessionSearch;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * The JSON of the History view: sessions as the IDE's session picker finds them, the turns of one
 * session, and the transcript of one turn.
 */
public final class WebHistorySerializer {

    /**
     * A session that produced more commits lists only the newest; the count says how many.
     */
    static final int MAX_COMMITS = 5;
    /**
     * A turn's transcript is cut after this many entries; long agent runs can have thousands.
     */
    static final int MAX_TURN_ENTRIES = 300;

    private static final String ID = "id";
    private static final String COMMITS = "commits";
    private static final String STARTED = "started";
    private static final String LINES_ADDED = "linesAdded";
    private static final String LINES_REMOVED = "linesRemoved";

    private WebHistorySerializer() {
    }

    /**
     * One row of the session list.
     */
    public static @NotNull JsonObject session(@NotNull SessionSearch.SessionSummary session,
                                              @Nullable String currentSessionId) {
        JsonObject json = new JsonObject();
        json.addProperty(ID, session.id());
        json.addProperty("label", session.label());
        json.addProperty("agent", session.agentName());
        if (session.matchedPrompt() != null) json.addProperty("matchedPrompt", session.matchedPrompt());
        json.addProperty(STARTED, session.startedAtMs());
        json.addProperty("lastActivity", session.lastActivityMs());
        json.addProperty("turns", session.turnCount());
        json.addProperty(LINES_ADDED, session.linesAdded());
        json.addProperty(LINES_REMOVED, session.linesRemoved());
        JsonArray branches = new JsonArray();
        session.branches().forEach(branches::add);
        json.add("branches", branches);
        json.add(COMMITS, commits(session.commits()));
        json.addProperty("commitCount", session.commits().size());
        json.addProperty("current", session.id().equals(currentSessionId));
        return json;
    }

    /**
     * The head of a session's page. {@code label} is the session's name, else its first prompt,
     * else its agent, as in the session list.
     */
    public static @NotNull JsonObject sessionHead(@NotNull ConversationService.SessionRecord session,
                                                  @NotNull List<SessionSearch.TurnPreview> turns,
                                                  @Nullable String currentSessionId) {
        JsonObject json = new JsonObject();
        json.addProperty(ID, session.id());
        String label = session.name();
        if (label.isBlank() && !turns.isEmpty()) label = turns.getFirst().prompt();
        if (label.isBlank()) label = session.agent();
        json.addProperty("label", label);
        json.addProperty("agent", session.agent());
        json.addProperty(STARTED, session.createdAt());
        json.addProperty("lastActivity", session.updatedAt());
        json.addProperty("current", session.id().equals(currentSessionId));
        JsonArray list = new JsonArray();
        for (SessionSearch.TurnPreview turn : turns) list.add(turn(turn));
        json.add("turns", list);
        return json;
    }

    static @NotNull JsonObject turn(@NotNull SessionSearch.TurnPreview turn) {
        JsonObject json = new JsonObject();
        json.addProperty(ID, turn.turnId());
        json.addProperty("prompt", turn.prompt());
        json.addProperty(STARTED, turn.startedAtMs());
        if (turn.branch() != null && !turn.branch().isBlank()) json.addProperty("branch", turn.branch());
        json.add(COMMITS, commits(turn.commits()));
        json.addProperty(LINES_ADDED, turn.linesAdded());
        json.addProperty(LINES_REMOVED, turn.linesRemoved());
        return json;
    }

    /**
     * One turn's entries, drawn like the live transcript.
     */
    public static @NotNull JsonObject turnEntries(@NotNull List<EntryData> entries) {
        JsonArray list = new JsonArray();
        for (EntryData entry : entries.subList(0, Math.min(entries.size(), MAX_TURN_ENTRIES))) {
            list.add(WebChatSerializer.entry(entry));
        }
        JsonObject json = new JsonObject();
        json.add("entries", list);
        json.addProperty("truncated", entries.size() > MAX_TURN_ENTRIES);
        return json;
    }

    private static JsonArray commits(List<SessionSearch.CommitRef> commits) {
        JsonArray list = new JsonArray();
        for (SessionSearch.CommitRef commit : commits.subList(0, Math.min(commits.size(), MAX_COMMITS))) {
            JsonObject json = new JsonObject();
            json.addProperty("hash", commit.hash());
            if (commit.message() != null) json.addProperty("message", commit.message());
            list.add(json);
        }
        return list;
    }
}
