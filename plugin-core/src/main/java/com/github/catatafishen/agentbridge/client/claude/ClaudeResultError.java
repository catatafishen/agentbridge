package com.github.catatafishen.agentbridge.client.claude;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Reads a failed turn from the Claude CLI's stream-json events. A refused API request (no usage credits, a rate
 * limit, an overloaded API) still ends in a {@code result} with {@code subtype: "success"}, marked only by
 * {@code is_error}, after an {@code assistant} message the CLI wrote itself to explain it.
 */
final class ClaudeResultError {

    private static final String FIELD_SUBTYPE = "subtype";
    private static final String FIELD_ERROR = "error";
    private static final String ERROR_SUBTYPE_PREFIX = "error";

    private ClaudeResultError() {
    }

    /** Whether a {@code result} event ends a failed turn: {@code is_error}, or an {@code error…} subtype. */
    static boolean isFailed(@NotNull JsonObject result) {
        String subtype = string(result, FIELD_SUBTYPE);
        return isTrue(result, "is_error") || (subtype != null && subtype.startsWith(ERROR_SUBTYPE_PREFIX));
    }

    /** What the CLI says about a failed turn, for the chat. */
    @NotNull
    static String describe(@NotNull JsonObject result) {
        JsonElement error = result.get(FIELD_ERROR);
        String text = firstNonBlank(
            string(result, "result"),
            error != null && !error.isJsonNull() ? ClaudeClient.extractErrorText(error) : null,
            string(result, "api_error"));
        if (text != null) return text;
        String reason = firstNonBlank(string(result, "terminal_reason"), string(result, FIELD_SUBTYPE));
        return reason != null
            ? "The Claude CLI ended the turn with an error (" + reason + ")."
            : "The Claude CLI ended the turn with an error.";
    }

    /**
     * Whether a failed {@code result} asks the user to sign in. The HTTP status decides when the CLI gives one, so a
     * refusal whose text happens to mention "401" or "unauthorized" is not taken for one.
     */
    static boolean isAuthFailure(@NotNull JsonObject result, @NotNull String text) {
        Integer status = apiStatus(result);
        if (status != null) {
            return status == 401 || "authentication_error".equals(string(result, "api_error_type"));
        }
        return ClaudeClient.isClaudeAuthError(text);
    }

    /** Whether the API refused the request, rather than the CLI failing on its own (e.g. a broken session file). */
    static boolean isApiError(@NotNull JsonObject result) {
        return apiStatus(result) != null;
    }

    /** Whether an {@code assistant} event is the CLI's notice of a failed API request rather than the model's answer. */
    static boolean isApiErrorNotice(@NotNull JsonObject assistant) {
        return isTrue(assistant, "is_api_error_message") || string(assistant, FIELD_ERROR) != null;
    }

    /** The text of a notice's message, or null when it has none. */
    @Nullable
    static String noticeText(@NotNull JsonObject assistant) {
        JsonElement message = assistant.get("message");
        if (message == null || !message.isJsonObject()) return null;
        JsonElement content = message.getAsJsonObject().get("content");
        if (content == null || !content.isJsonArray()) return null;
        StringBuilder text = new StringBuilder();
        for (JsonElement block : content.getAsJsonArray()) {
            String part = block.isJsonObject() ? string(block.getAsJsonObject(), "text") : null;
            if (part != null) text.append(part);
        }
        return firstNonBlank(text.toString());
    }

    /**
     * What one CLI run reported about failing. The notice is kept back: a failed result says the same, and only a run
     * that does not fail shows it. Used by the thread that reads the CLI's output.
     */
    static final class Run {
        private String notice;
        private String failure;

        void onNotice(@Nullable String text) {
            if (text != null) notice = text;
        }

        /** Records a result: what it says when it failed, or null when it succeeded. */
        void onResult(@Nullable String failureText) {
            failure = failureText;
        }

        @Nullable
        String failure() {
            return failure;
        }

        /** The notice of a run that did not fail, which nothing else reports. */
        @Nullable
        String unreportedNotice() {
            return failure == null ? notice : null;
        }
    }

    @Nullable
    private static String firstNonBlank(String... candidates) {
        for (String candidate : candidates) {
            if (candidate != null && !candidate.isBlank()) return candidate.trim();
        }
        return null;
    }

    private static boolean isTrue(@NotNull JsonObject object, @NotNull String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean() && value.getAsBoolean();
    }

    @Nullable
    private static Integer apiStatus(@NotNull JsonObject result) {
        JsonElement status = result.get("api_error_status");
        return status != null && status.isJsonPrimitive() && status.getAsJsonPrimitive().isNumber()
            ? status.getAsInt() : null;
    }

    @Nullable
    private static String string(@NotNull JsonObject object, @NotNull String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
            ? value.getAsString() : null;
    }
}
