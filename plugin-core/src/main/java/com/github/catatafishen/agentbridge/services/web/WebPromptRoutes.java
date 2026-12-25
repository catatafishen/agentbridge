package com.github.catatafishen.agentbridge.services.web;

import com.github.catatafishen.agentbridge.session.PastedFiles;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Sending a new prompt from the web UI, with files attached to it.
 *
 * <ul>
 *   <li>{@code POST /api/v1/chat/attachments?name=<file name>}, the file's bytes as the body:
 *       saves it where the IDE keeps pasted files and answers 201 with {@code {id, name, image}};
 *       413 when it is over {@value #MAX_MEGABYTES} MB.</li>
 *   <li>{@code POST /prompt {text, attachments?: [id], files?: [path]}}: sends the prompt with
 *       those uploads, referencing those project files as the IDE's "Attach file to chat" does.
 *       Sends nothing and answers 404 when a path is not a file of the project, and 410 when an
 *       upload is no longer waiting.</li>
 * </ul>
 *
 * <p>Ids stand in for paths so a device can only attach what it uploaded, and each upload goes
 * with one prompt. Only the newest {@value #MAX_PENDING} wait: one left behind by a message that
 * was never sent is forgotten, though its file stays with the IDE's other pasted files.</p>
 */
public final class WebPromptRoutes {

    // S1075 is about locations that differ between deployments; these are routes of this server.
    @SuppressWarnings("java:S1075")
    static final String ATTACHMENTS_PATH = "/api/v1/chat/attachments";
    @SuppressWarnings("java:S1075")
    static final String PROMPT_PATH = "/prompt";
    static final int MAX_MEGABYTES = 10;
    static final int MAX_BYTES = MAX_MEGABYTES * 1024 * 1024;
    static final int MAX_PENDING = 20;

    /**
     * An uploaded file. {@code image} tells whether the agent gets it as an image or as a file.
     */
    public record Attachment(@NotNull String id, @NotNull Path path, @NotNull String name, boolean image) {
    }

    /**
     * A prompt to send: its text, the files uploaded for it, and the project files it references
     * by project-relative path, each in the order the user added them.
     */
    public record Prompt(@NotNull String text, @NotNull List<Attachment> attachments, @NotNull List<String> files) {
    }

    /**
     * Where uploads are written and prompts go.
     */
    public interface Host {
        @NotNull Path attachmentDirectory() throws IOException;

        /**
         * Whether a project-relative path names a file the project shows, which a prompt may reference.
         */
        boolean isProjectFile(@NotNull String path);

        void send(@NotNull Prompt prompt);
    }

    private final Host host;
    private final Map<String, Attachment> pending = new LinkedHashMap<>();

    public WebPromptRoutes(@NotNull Host host) {
        this.host = host;
    }

    public void register(@NotNull WebAppRoutes.Registrar registrar) {
        registrar.route(ATTACHMENTS_PATH, this::handleUpload);
        registrar.route(PROMPT_PATH, this::handlePrompt);
    }

    void handleUpload(@NotNull HttpExchange exchange) throws IOException {
        // The JDK server matches contexts by prefix, so a longer path arrives here too.
        if (!ATTACHMENTS_PATH.equals(exchange.getRequestURI().getPath())) {
            WebHttp.sendStatus(exchange, 404);
            return;
        }
        if (WebHttp.rejectUnlessPost(exchange)) return;
        String name = WebHttp.queryParameter(exchange, "name");
        if (name == null || name.isBlank()) {
            WebHttp.sendError(exchange, 400, "name is required");
            return;
        }
        byte[] body = exchange.getRequestBody().readNBytes(MAX_BYTES + 1);
        if (body.length > MAX_BYTES) {
            WebHttp.sendError(exchange, 413, "Files over " + MAX_MEGABYTES + " MB cannot be attached");
            return;
        }
        Attachment saved = save(name, body);
        JsonObject response = new JsonObject();
        response.addProperty("id", saved.id());
        response.addProperty("name", saved.name());
        response.addProperty("image", saved.image());
        WebHttp.sendJson(exchange, 201, response);
    }

    void handlePrompt(@NotNull HttpExchange exchange) throws IOException {
        if (!PROMPT_PATH.equals(exchange.getRequestURI().getPath())) {
            WebHttp.sendStatus(exchange, 404);
            return;
        }
        if (WebHttp.rejectUnlessPost(exchange)) return;
        JsonObject body = WebHttp.readJsonObject(exchange);
        String text = body == null ? null : WebHttp.stringField(body, "text");
        List<String> ids = body == null ? null : strings(body, "attachments");
        List<String> files = body == null ? null : strings(body, "files");
        if (text == null || text.isBlank() || ids == null || files == null) {
            WebHttp.sendError(exchange, 400,
                "text is required, attachments must be a list of ids and files a list of paths");
            return;
        }
        // Checked before the uploads are taken, so a refused prompt can be sent again with them.
        String missing = files.stream().filter(file -> !host.isProjectFile(file)).findFirst().orElse(null);
        if (missing != null) {
            WebHttp.sendError(exchange, 404, missing
                + " is not a file of the project any more. Remove it from the message, or pick it again.");
            return;
        }
        List<Attachment> attachments = take(ids);
        if (attachments == null) {
            WebHttp.sendError(exchange, 410, "An attached file is no longer waiting in the IDE. Attach it again.");
            return;
        }
        host.send(new Prompt(text, attachments, List.copyOf(new LinkedHashSet<>(files))));
        WebHttp.sendStatus(exchange, 204);
    }

    /**
     * Writes the file under a name no other pasted file has and keeps it for a prompt.
     */
    synchronized @NotNull Attachment save(@NotNull String requestedName, byte @NotNull [] bytes) throws IOException {
        Path target = PastedFiles.uniqueTarget(host.attachmentDirectory(), requestedName);
        Files.write(target, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        String fileName = target.getFileName().toString();
        Attachment attachment = new Attachment(UUID.randomUUID().toString(), target, fileName,
            PastedFiles.isImage(fileName));
        pending.put(attachment.id(), attachment);
        Iterator<String> oldest = pending.keySet().iterator();
        while (pending.size() > MAX_PENDING) {
            oldest.next();
            oldest.remove();
        }
        return attachment;
    }

    /**
     * The uploads with these ids, which are then forgotten; {@code null}, taking none, when any of
     * them is unknown, so a prompt never goes with some of its files silently missing.
     */
    synchronized @Nullable List<Attachment> take(@NotNull List<String> ids) {
        if (!ids.stream().allMatch(pending::containsKey)) return null;
        List<Attachment> taken = new ArrayList<>(ids.size());
        for (String id : ids) {
            Attachment attachment = pending.remove(id);
            // A repeated id is attached once.
            if (attachment != null) taken.add(attachment);
        }
        return taken;
    }

    /**
     * A list field of a prompt, such as {@code attachments}: none when it is missing; {@code null}
     * when it is not an array of strings.
     */
    static @Nullable List<String> strings(@NotNull JsonObject body, @NotNull String name) {
        JsonElement field = body.get(name);
        if (field == null || field.isJsonNull()) return List.of();
        if (!field.isJsonArray()) return null;
        JsonArray array = field.getAsJsonArray();
        List<String> ids = new ArrayList<>(array.size());
        for (JsonElement item : array) {
            if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) return null;
            ids.add(item.getAsString());
        }
        return ids;
    }
}
