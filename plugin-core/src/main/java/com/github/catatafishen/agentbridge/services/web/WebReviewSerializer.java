package com.github.catatafishen.agentbridge.services.web;

import com.github.catatafishen.agentbridge.psi.review.ReviewItem;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNull;

import java.util.List;
import java.util.Locale;

/**
 * The JSON the web UI's Changes view reads: the files the agent changed, and the diff of one.
 *
 * <p>A file is named by its project-relative path, which is also how the browser asks for its
 * diff or acts on it. Absolute paths stay on the server.</p>
 */
public final class WebReviewSerializer {

    private WebReviewSerializer() {
    }

    /**
     * @param gateActive the agent is blocked until pending changes are reviewed
     */
    public static @NotNull JsonObject review(@NotNull List<ReviewItem> items, boolean gateActive) {
        JsonArray array = new JsonArray();
        for (ReviewItem item : items) array.add(item(item));
        JsonObject json = new JsonObject();
        json.add("items", array);
        json.addProperty("gateActive", gateActive);
        return json;
    }

    static @NotNull JsonObject item(@NotNull ReviewItem item) {
        JsonObject json = new JsonObject();
        json.addProperty("path", item.relativePath());
        json.addProperty("status", item.status().name().toLowerCase(Locale.ROOT));
        json.addProperty("approved", item.approved());
        json.addProperty("linesAdded", item.linesAdded());
        json.addProperty("linesRemoved", item.linesRemoved());
        json.addProperty("lastEdited", item.lastEditedMillis());
        return json;
    }

    /**
     * Each line is sent as one string whose first character says what it is ({@code ' '},
     * {@code '-'} or {@code '+'}), as in a unified diff, which keeps a long diff small.
     */
    public static @NotNull JsonObject diff(@NotNull ReviewItem item, @NotNull WebDiffBuilder.Result diff) {
        JsonArray hunks = new JsonArray();
        for (WebDiffBuilder.Hunk hunk : diff.hunks()) {
            JsonArray lines = new JsonArray();
            for (WebDiffBuilder.Line line : hunk.lines()) lines.add(line.kind() + line.text());
            JsonObject json = new JsonObject();
            json.addProperty("oldStart", hunk.oldStart());
            json.addProperty("newStart", hunk.newStart());
            json.add("lines", lines);
            hunks.add(json);
        }
        JsonObject json = item(item);
        json.add("hunks", hunks);
        json.addProperty("truncated", diff.truncated());
        json.addProperty("tooLarge", diff.tooLarge());
        json.addProperty("oldLineCount", diff.oldLineCount());
        json.addProperty("newLineCount", diff.newLineCount());
        return json;
    }
}
