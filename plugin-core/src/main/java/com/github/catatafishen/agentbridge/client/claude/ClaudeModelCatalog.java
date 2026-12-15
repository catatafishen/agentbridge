package com.github.catatafishen.agentbridge.client.claude;

import com.github.catatafishen.agentbridge.model.Model;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.intellij.openapi.diagnostic.Logger;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The models the Claude CLI offers to this account, from the {@code models} of its {@code initialize} control
 * response. Each {@link Model} keeps the CLI's entry as {@code _meta}: {@code overflow} marks the older models the
 * CLI lists apart, and {@code supportedEffortLevels} the levels {@code --effort} accepts for the model.
 */
final class ClaudeModelCatalog {

    private static final Logger LOG = Logger.getInstance(ClaudeModelCatalog.class);

    static final String REQUEST_ID = "agentbridge-models";
    private static final long TIMEOUT_SECONDS = 30;
    private static final String FIELD_RESPONSE = "response";
    private static final String FIELD_EFFORT_LEVELS = "supportedEffortLevels";
    private static final String FIELD_RESOLVED_MODEL = "resolvedModel";

    @FunctionalInterface
    interface Launcher {
        @NotNull
        Process start() throws IOException;
    }

    /** The CLI's models; empty after a failed load, {@code null} before the first. */
    private final AtomicReference<List<Model>> models = new AtomicReference<>();
    /** Bumped by {@link #clear()}, so a load still running when the client stops does not keep its answer. */
    private final AtomicInteger generation = new AtomicInteger();

    /**
     * Asks the CLI once per client start and keeps the answer, a failed one included.
     *
     * @return the CLI's models, or {@code null} when it gave none
     */
    @Nullable
    synchronized List<Model> load(@NotNull Launcher launcher) {
        List<Model> known = models.get();
        if (known == null) {
            int asked = generation.get();
            known = ask(launcher);
            if (generation.get() == asked) models.set(known);
        }
        return known.isEmpty() ? null : known;
    }

    @NotNull
    private static List<Model> ask(@NotNull Launcher launcher) {
        Process proc = null;
        StringBuilder stderr = new StringBuilder();
        Thread drainer = null;
        try {
            proc = launcher.start();
            Process running = proc;
            CompletableFuture<Void> watchdog = CompletableFuture.runAsync(
                running::destroyForcibly, CompletableFuture.delayedExecutor(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            drainer = ClaudeClient.startStderrDrainer(proc, stderr);
            JsonObject response;
            try (OutputStream stdin = proc.getOutputStream();
                 BufferedReader stdout = new BufferedReader(
                     new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                stdin.write((initializeRequest() + "\n").getBytes(StandardCharsets.UTF_8));
                stdin.flush();
                response = readResponse(stdout);
            } finally {
                watchdog.cancel(false);
            }
            if (response == null) {
                LOG.warn("Claude CLI exited or timed out (" + TIMEOUT_SECONDS + " s) without listing its models;"
                    + " stderr: " + drained(drainer, stderr));
                return List.of();
            }
            List<Model> parsed = parse(response);
            if (parsed.isEmpty()) LOG.warn("Claude CLI answered initialize without models");
            else LOG.info("Claude CLI lists " + parsed.size() + " models");
            return parsed;
        } catch (IOException e) {
            LOG.warn("Could not ask the Claude CLI for its models: " + e.getMessage() + "; stderr: "
                + drained(drainer, stderr));
            return List.of();
        } finally {
            if (proc != null) proc.destroy();
        }
    }

    /** What {@code drainer} has read once it has finished, so the buffer is not read while it still writes. */
    @NotNull
    private static String drained(@Nullable Thread drainer, @NotNull StringBuilder stderr) {
        if (drainer == null) return "";
        try {
            drainer.join(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        }
        return drainer.isAlive() ? "(still being read)" : stderr.toString();
    }

    void clear() {
        generation.incrementAndGet();
        models.set(null);
    }

    /**
     * The CLI's entry for {@code modelId}: by its alias, by the alias without a variant suffix such as
     * {@code [1m]}, or by the full model ID the alias resolves to.
     */
    @Nullable
    Model find(@Nullable String modelId) {
        List<Model> list = models.get();
        if (list == null || modelId == null || modelId.isEmpty()) return null;
        int bracket = modelId.indexOf('[');
        String base = bracket > 0 ? modelId.substring(0, bracket) : modelId;
        Model byBase = null;
        Model byResolved = null;
        for (Model model : list) {
            if (model.id().equals(modelId)) return model;
            if (byBase == null && model.id().equals(base)) byBase = model;
            if (byResolved == null && model._meta() != null
                && modelId.equals(string(model._meta(), FIELD_RESOLVED_MODEL))) {
                byResolved = model;
            }
        }
        return byBase != null ? byBase : byResolved;
    }

    /**
     * The {@code --effort} levels of a model from the CLI's list: empty when it takes none, {@code null} for a
     * model the CLI did not describe.
     */
    @Nullable
    static List<String> effortLevels(@NotNull Model model) {
        JsonObject meta = model._meta();
        if (meta == null) return null;
        JsonElement levels = meta.get(FIELD_EFFORT_LEVELS);
        if (levels == null || !levels.isJsonArray()) return List.of();
        List<String> result = new ArrayList<>();
        for (JsonElement level : levels.getAsJsonArray()) {
            if (level.isJsonPrimitive() && !level.getAsString().isBlank()) result.add(level.getAsString());
        }
        return List.copyOf(result);
    }

    @NotNull
    static String initializeRequest() {
        JsonObject request = new JsonObject();
        request.addProperty("subtype", "initialize");
        JsonObject envelope = new JsonObject();
        envelope.addProperty("type", "control_request");
        envelope.addProperty("request_id", REQUEST_ID);
        envelope.add("request", request);
        return envelope.toString();
    }

    /**
     * Reads stdout up to the answer to {@link #initializeRequest()}.
     *
     * @return the answer's payload, empty when it has none, or {@code null} when the CLI exited without an answer
     * @throws IOException when the CLI refused the request
     */
    @Nullable
    static JsonObject readResponse(@NotNull BufferedReader stdout) throws IOException {
        String line;
        while ((line = stdout.readLine()) != null) {
            JsonObject response = object(parseLine(line), FIELD_RESPONSE);
            if (response == null || !REQUEST_ID.equals(string(response, "request_id"))) continue;
            if ("error".equals(string(response, "subtype"))) {
                throw new IOException("initialize refused: " + string(response, "error"));
            }
            JsonObject payload = object(response, FIELD_RESPONSE);
            return payload != null ? payload : new JsonObject();
        }
        return null;
    }

    @NotNull
    static List<Model> parse(@NotNull JsonObject initializeResponse) {
        JsonElement entries = initializeResponse.get("models");
        if (entries == null || !entries.isJsonArray()) return List.of();
        List<Model> result = new ArrayList<>();
        for (JsonElement element : entries.getAsJsonArray()) {
            Model model = toModel(element);
            if (model != null) result.add(model);
        }
        return List.copyOf(result);
    }

    /** The model of one {@code models} entry, or null for an entry without a {@code value}. */
    @Nullable
    private static Model toModel(@NotNull JsonElement element) {
        if (!element.isJsonObject()) return null;
        JsonObject entry = element.getAsJsonObject();
        String value = string(entry, "value");
        if (value == null || value.isBlank()) return null;
        String name = string(entry, "displayName");
        return new Model(value, name == null || name.isBlank() ? value : name,
            string(entry, "description"), entry.deepCopy());
    }

    @Nullable
    private static JsonObject parseLine(@NotNull String line) {
        if (!line.startsWith("{")) return null;
        try {
            JsonObject event = JsonParser.parseString(line).getAsJsonObject();
            return "control_response".equals(string(event, "type")) ? event : null;
        } catch (JsonParseException | IllegalStateException e) {
            return null;
        }
    }

    @Nullable
    private static JsonObject object(@Nullable JsonObject parent, @NotNull String key) {
        if (parent == null) return null;
        JsonElement value = parent.get(key);
        return value != null && value.isJsonObject() ? value.getAsJsonObject() : null;
    }

    @Nullable
    private static String string(@NotNull JsonObject parent, @NotNull String key) {
        JsonElement value = parent.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : null;
    }
}
