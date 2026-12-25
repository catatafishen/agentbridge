package com.github.catatafishen.agentbridge.services.web;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * The project's files, for the web UI's explorer from which files are referenced in a prompt.
 *
 * <ul>
 *   <li>{@code GET /api/v1/files?dir=<project-relative path>}: the folders and files directly in
 *       that folder, folders first; the project's own folder when {@code dir} is empty or missing.
 *       404 when it is not a folder the project shows.</li>
 *   <li>{@code GET /api/v1/files/search?q=<text>}: up to {@value #MAX_RESULTS} files whose name
 *       matches, best first, as the IDE's Go to File ranks them. 503 while the IDE is indexing.</li>
 * </ul>
 *
 * <p>Only files the IDE shows as part of the project are listed: nothing outside the project's
 * folder, and no excluded or ignored files. Paths are project-relative with {@code /}; only names
 * and paths are sent, never a file's content.</p>
 */
public final class WebFileRoutes {

    // S1075 is about locations that differ between deployments; these are routes of this server.
    @SuppressWarnings("java:S1075")
    static final String LIST_PATH = "/api/v1/files";
    @SuppressWarnings("java:S1075")
    static final String SEARCH_PATH = "/api/v1/files/search";
    static final int MAX_RESULTS = 50;
    /**
     * A folder with more entries than this is cut short; a phone cannot use a longer list.
     */
    static final int MAX_ENTRIES = 2000;

    /**
     * A file or folder of the project, by its name and project-relative path.
     */
    public record Entry(@NotNull String name, @NotNull String path, boolean directory) {
    }

    /**
     * The project's files as the IDE shows them.
     */
    public interface Source {
        /**
         * The name the project's own folder is shown by.
         */
        @NotNull String rootName();

        /**
         * The entries directly in the folder at {@code dir} ({@code ""} for the project's folder),
         * in any order; {@code null} when it is not a folder the project shows.
         */
        @Nullable List<Entry> children(@NotNull String dir);

        /**
         * Files whose name matches {@code query}, best first; {@code null} while the IDE is indexing.
         */
        @Nullable List<Entry> search(@NotNull String query, int limit);
    }

    private static final Comparator<Entry> FOLDERS_FIRST = Comparator
        .comparing((Entry entry) -> !entry.directory())
        .thenComparing(entry -> entry.name().toLowerCase(Locale.ROOT))
        .thenComparing(Entry::name);

    private final Source source;

    public WebFileRoutes(@NotNull Source source) {
        this.source = source;
    }

    public void register(@NotNull WebAppRoutes.Registrar registrar) {
        registrar.route(LIST_PATH, this::handle);
    }

    /**
     * Both routes arrive here: the JDK server matches contexts by prefix.
     */
    void handle(@NotNull HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        if (LIST_PATH.equals(path)) {
            if (WebHttp.rejectUnlessGet(exchange)) return;
            handleList(exchange);
        } else if (SEARCH_PATH.equals(path)) {
            if (WebHttp.rejectUnlessGet(exchange)) return;
            handleSearch(exchange);
        } else {
            WebHttp.sendStatus(exchange, 404);
        }
    }

    private void handleList(HttpExchange exchange) throws IOException {
        String raw = WebHttp.queryParameter(exchange, "dir");
        String dir = raw == null ? "" : normalize(raw);
        List<Entry> children = dir == null ? null : source.children(dir);
        if (children == null) {
            WebHttp.sendError(exchange, 404, "Not a folder of the project");
            return;
        }
        List<Entry> sorted = new ArrayList<>(children);
        sorted.sort(FOLDERS_FIRST);
        JsonObject body = new JsonObject();
        body.addProperty("root", source.rootName());
        body.addProperty("dir", dir);
        body.add("entries", toJson(sorted.subList(0, Math.min(sorted.size(), MAX_ENTRIES))));
        body.addProperty("truncated", sorted.size() > MAX_ENTRIES);
        WebHttp.sendJson(exchange, 200, body);
    }

    private void handleSearch(HttpExchange exchange) throws IOException {
        String query = WebHttp.queryParameter(exchange, "q");
        if (query == null || query.isBlank()) {
            WebHttp.sendError(exchange, 400, "q is required");
            return;
        }
        List<Entry> results = source.search(query.strip(), MAX_RESULTS);
        if (results == null) {
            WebHttp.sendError(exchange, 503, "The IDE is indexing the project. Search again in a moment, "
                + "or browse the folders.");
            return;
        }
        JsonObject body = new JsonObject();
        body.addProperty("query", query.strip());
        body.add("results", toJson(results.subList(0, Math.min(results.size(), MAX_RESULTS))));
        WebHttp.sendJson(exchange, 200, body);
    }

    private static JsonArray toJson(List<Entry> entries) {
        JsonArray array = new JsonArray();
        for (Entry entry : entries) {
            JsonObject item = new JsonObject();
            item.addProperty("name", entry.name());
            item.addProperty("path", entry.path());
            item.addProperty("directory", entry.directory());
            array.add(item);
        }
        return array;
    }

    /**
     * A project-relative path as the web UI sends it, without a trailing {@code /}; {@code null}
     * when it could reach outside the project: absolute, with {@code \}, or with an empty,
     * {@code .} or {@code ..} segment.
     */
    static @Nullable String normalize(@NotNull String path) {
        String trimmed = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        if (trimmed.isEmpty()) return "";
        if (trimmed.indexOf('\\') >= 0 || trimmed.indexOf('\0') >= 0) return null;
        for (String segment : trimmed.split("/", -1)) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) return null;
        }
        return trimmed;
    }
}
