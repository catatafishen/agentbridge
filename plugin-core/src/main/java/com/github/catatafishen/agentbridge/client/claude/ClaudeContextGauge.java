package com.github.catatafishen.agentbridge.client.claude;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.intellij.openapi.diagnostic.Logger;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * How full the main agent's context window is, from the Claude CLI's stream-json events.
 *
 * <p>The CLI reports no context figure of its own. Each {@code assistant} event carries the {@code usage} of the
 * request that produced it, and its prompt plus its answer is what the next request has to carry: that is the context
 * in use. The CLI sends that event while the answer still streams, so its {@code output_tokens} is only the start of
 * the answer; the {@code result} event's {@code usage.iterations} holds the turn's last request with its full answer,
 * and replaces it at the end of the turn. The rest of the {@code result}'s {@code usage} does not do: it sums every
 * request of the turn. The window comes
 * only with the {@code result}, per model in {@code modelUsage.<model>.contextWindow}; the CLI lists other models
 * there too (its own background calls), so the window is the one of the model that wrote the main agent's messages.
 * Windows are kept per model, so from the second turn on the gauge also moves during a turn.</p>
 *
 * <p>The CLI also writes messages no request produced (model {@code <synthetic>}, all-zero usage), for an API error
 * or an interrupted turn; they say nothing about the context and are skipped. A {@code /compact} turn sends no
 * assistant message, so the gauge keeps its last reading until the next request.</p>
 */
final class ClaudeContextGauge {

    private static final Logger LOG = Logger.getInstance(ClaudeContextGauge.class);

    private static final String FIELD_MODEL = "model";
    private static final String FIELD_USAGE = "usage";
    private static final String FIELD_ITERATIONS = "iterations";
    private static final String FIELD_TYPE = "type";
    private static final String ITERATION_MESSAGE = "message";
    private static final String FIELD_MODEL_USAGE = "modelUsage";
    private static final String FIELD_CONTEXT_WINDOW = "contextWindow";
    private static final String FIELD_CANONICAL_MODEL = "canonicalModel";
    private static final String SYNTHETIC_MODEL = "<synthetic>";
    private static final String[] CONTEXT_TOKEN_FIELDS = {
        "input_tokens", "cache_creation_input_tokens", "cache_read_input_tokens", "output_tokens"};

    private final Map<String, Long> windowByModel = new ConcurrentHashMap<>();

    /** Tokens in the context window, and the window's size. */
    record Reading(long used, long size) {
    }

    /** A tracker for one CLI run. */
    @NotNull Run startRun() {
        return new Run();
    }

    /** The context figures of one CLI run. Used from the thread that reads the run's output. */
    final class Run {
        private @Nullable Long used;
        private @Nullable String model;
        private @Nullable Long lastReportedUsed;

        private Run() {
        }

        /**
         * Takes a main agent's {@code assistant} message (never a sub-agent's: its context is its own). Returns the
         * live reading when the model's window is already known and the reading changed, else null. The CLI sends one
         * event per content block, so a reading is reported again only when the usage changed.
         */
        @Nullable Reading onAssistantMessage(@NotNull JsonObject message) {
            String messageModel = stringField(message, FIELD_MODEL);
            if (SYNTHETIC_MODEL.equals(messageModel)) return null;
            Long messageUsed = contextTokens(message);
            if (messageUsed == null || messageUsed == 0) return null;
            used = messageUsed;
            if (messageModel != null) model = messageModel;
            Long window = model != null ? windowByModel.get(model) : null;
            if (window == null || messageUsed.equals(lastReportedUsed)) return null;
            lastReportedUsed = messageUsed;
            return new Reading(messageUsed, window);
        }

        /** Reads the windows of a {@code result} event and returns the context after the turn, or null if unknown. */
        @Nullable Reading onResult(@NotNull JsonObject result) {
            rememberWindows(result);
            if (used == null) return null;
            Long lastRequest = lastRequestTokens(result);
            if (lastRequest != null && lastRequest > 0) used = lastRequest;
            Long window = model != null ? windowByModel.get(model) : null;
            if (window == null) {
                LOG.warn("Claude CLI result names no context window for model " + model + " (windows known for "
                    + windowByModel.keySet() + "): context gauge not updated");
                return null;
            }
            return new Reading(used, window);
        }

        /**
         * Keeps each model's window under every name a message may give the model: the {@code modelUsage} key, the
         * key without a variant suffix such as {@code [1m]}, and the entry's {@code canonicalModel}.
         */
        private void rememberWindows(@NotNull JsonObject result) {
            JsonElement models = result.get(FIELD_MODEL_USAGE);
            if (models == null || !models.isJsonObject()) return;
            for (Map.Entry<String, JsonElement> entry : models.getAsJsonObject().entrySet()) {
                if (entry.getValue().isJsonObject()) rememberWindow(entry.getKey(), entry.getValue().getAsJsonObject());
            }
        }

        private void rememberWindow(@NotNull String key, @NotNull JsonObject modelUsage) {
            JsonElement window = modelUsage.get(FIELD_CONTEXT_WINDOW);
            if (window == null || !window.isJsonPrimitive() || !window.getAsJsonPrimitive().isNumber()
                || window.getAsLong() <= 0) {
                return;
            }
            long size = window.getAsLong();
            windowByModel.put(key, size);
            int variant = key.indexOf('[');
            if (variant > 0) windowByModel.putIfAbsent(key.substring(0, variant), size);
            String canonical = stringField(modelUsage, FIELD_CANONICAL_MODEL);
            if (canonical != null && !canonical.isEmpty()) windowByModel.putIfAbsent(canonical, size);
        }
    }

    /** The prompt plus the answer of the request that wrote {@code message}, or null without a usage. */
    private static @Nullable Long contextTokens(@NotNull JsonObject message) {
        JsonElement usage = message.get(FIELD_USAGE);
        return usage != null && usage.isJsonObject() ? sumContextTokens(usage.getAsJsonObject()) : null;
    }

    /** The prompt plus the full answer of the turn's last request, from {@code result.usage.iterations}. */
    private static @Nullable Long lastRequestTokens(@NotNull JsonObject result) {
        JsonElement usage = result.get(FIELD_USAGE);
        if (usage == null || !usage.isJsonObject()) return null;
        JsonElement iterations = usage.getAsJsonObject().get(FIELD_ITERATIONS);
        if (iterations == null || !iterations.isJsonArray()) return null;
        for (int i = iterations.getAsJsonArray().size() - 1; i >= 0; i--) {
            JsonElement iteration = iterations.getAsJsonArray().get(i);
            if (iteration.isJsonObject()
                && ITERATION_MESSAGE.equals(stringField(iteration.getAsJsonObject(), FIELD_TYPE))) {
                return sumContextTokens(iteration.getAsJsonObject());
            }
        }
        return null;
    }

    private static @Nullable Long sumContextTokens(@NotNull JsonObject counts) {
        long total = 0;
        boolean any = false;
        for (String field : CONTEXT_TOKEN_FIELDS) {
            JsonElement value = counts.get(field);
            if (value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
                total += value.getAsLong();
                any = true;
            }
        }
        return any ? total : null;
    }

    private static @Nullable String stringField(@NotNull JsonObject obj, @NotNull String field) {
        JsonElement value = obj.get(field);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : null;
    }
}
