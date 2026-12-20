package com.github.catatafishen.agentbridge.client.acp;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Locale;

/**
 * Describes an OpenCode {@code session/prompt} error for the user. OpenCode's error {@code data} is
 * {@code {service, errorName, status?, retryAfterMs?}}; it is OpenCode's own shape, not part of ACP.
 */
final class OpenCodePromptError {

    private static final String INTERNAL_ERROR_PREFIX = "Internal error: ";
    private static final String ERROR_NAME = "errorName";
    private static final String STATUS = "status";
    private static final long HTTP_TOO_MANY_REQUESTS = 429;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH);
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("MMM d, HH:mm", Locale.ENGLISH);
    /** OpenCode's own UI ignores a longer wait as implausible. */
    private static final Duration MAX_WAIT = Duration.ofDays(45);

    private OpenCodePromptError() {
    }

    /**
     * @return the message, the HTTP status and when to try again, or {@code null} when {@code data} is not
     * OpenCode's error shape or says nothing
     */
    static @Nullable String describe(@NotNull String agentMessage, @Nullable JsonElement data,
                                     @NotNull Instant now, @NotNull ZoneId zone) {
        if (data == null || !data.isJsonObject() || !data.getAsJsonObject().has(ERROR_NAME)) return null;
        JsonObject fields = data.getAsJsonObject();
        String message = stripInternalErrorPrefix(agentMessage);
        boolean endsSentence = message.endsWith(".");
        // The status goes inside the message's sentence: "Limit reached (HTTP 429)." not "Limit reached. (HTTP 429)."
        StringBuilder text = new StringBuilder(endsSentence ? message.substring(0, message.length() - 1) : message);
        Long status = longField(fields, STATUS);
        if (status != null) {
            text.append(text.isEmpty() ? "HTTP " + status : " (HTTP " + status + ")");
        }
        Duration wait = retryAfter(data);
        if (endsSentence || (wait != null && !text.isEmpty())) text.append('.');
        if (wait != null) {
            if (!text.isEmpty()) text.append(' ');
            text.append("Try again ").append(retryHint(wait, now, zone)).append('.');
        }
        return text.isEmpty() ? null : text.toString();
    }

    /**
     * @return how long OpenCode asks to wait before the next prompt, or {@code null} when {@code data} gives no
     * plausible wait
     */
    static @Nullable Duration retryAfter(@Nullable JsonElement data) {
        if (data == null || !data.isJsonObject()) return null;
        Long retryMs = longField(data.getAsJsonObject(), "retryAfterMs");
        if (retryMs == null || retryMs <= 0 || retryMs > MAX_WAIT.toMillis()) return null;
        return Duration.ofMillis(retryMs);
    }

    /**
     * @return how long until a prompt refused for a rate or usage limit (HTTP 429) is accepted, or {@code null} for
     * any other error: OpenCode also sends a wait with transient provider errors, which are no limit
     */
    static @Nullable Duration limitResetAfter(@Nullable JsonElement data) {
        if (data == null || !data.isJsonObject() || !data.getAsJsonObject().has(ERROR_NAME)) return null;
        Long status = longField(data.getAsJsonObject(), STATUS);
        return status != null && status == HTTP_TOO_MANY_REQUESTS ? retryAfter(data) : null;
    }

    private static String stripInternalErrorPrefix(String message) {
        if (!message.startsWith(INTERNAL_ERROR_PREFIX)) return message;
        String rest = message.substring(INTERNAL_ERROR_PREFIX.length()).strip();
        return rest.isEmpty() ? message : rest;
    }

    private static @Nullable Long longField(JsonObject fields, String name) {
        JsonElement value = fields.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) return null;
        return value.getAsLong();
    }

    /**
     * Rounds the wait and the clock time up, so the hint never names a time before the agent accepts the prompt
     * again.
     */
    static @NotNull String retryHint(@NotNull Duration wait, @NotNull Instant now, @NotNull ZoneId zone) {
        long seconds = (wait.toMillis() + 999) / 1000;
        if (seconds < 60) return "in about " + seconds + " s";
        ZonedDateTime from = now.atZone(zone);
        ZonedDateTime exact = from.plus(wait);
        ZonedDateTime at = exact.truncatedTo(ChronoUnit.MINUTES);
        if (at.isBefore(exact)) at = at.plusMinutes(1);
        DateTimeFormatter format = at.toLocalDate().equals(from.toLocalDate()) ? TIME : DATE_TIME;
        return "in about " + hoursAndMinutes((seconds + 59) / 60) + " (" + format.format(at) + ")";
    }

    private static String hoursAndMinutes(long minutes) {
        if (minutes < 60) return minutes + " min";
        long rest = minutes % 60;
        return (minutes / 60) + " h" + (rest == 0 ? "" : " " + rest + " min");
    }
}
