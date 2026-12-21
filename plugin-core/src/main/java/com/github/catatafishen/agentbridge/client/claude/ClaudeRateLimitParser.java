package com.github.catatafishen.agentbridge.client.claude;

import com.github.catatafishen.agentbridge.model.PlanUsage;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Reads the plan usage from the Claude CLI's stream-json {@code rate_limit_event}.
 *
 * <p>The CLI sends one after each API request of a subscription account:</p>
 * <pre>{@code
 * {"type":"rate_limit_event","rate_limit_info":{"status":"allowed","rateLimitType":"five_hour",
 *   "resetsAt":1797858000,"overageStatus":"rejected","isUsingOverage":false,
 *   "unifiedWindows":{"five_hour":{"utilization":0.37,"resetsAt":1797858000,"status":"allowed"},
 *                     "seven_day":{"utilization":0.36,"resetsAt":1798002000,"status":"allowed"}}}}
 * }</pre>
 * <p>{@code resetsAt} is in Unix seconds and {@code utilization} a share from 0 to 1. {@code unifiedWindows} lists
 * every window; without it (older CLIs), or when it lists none, the top-level fields describe the one window the
 * CLI named in {@code rateLimitType}.</p>
 */
final class ClaudeRateLimitParser {

    static final String EVENT_TYPE = "rate_limit_event";

    private static final String FIELD_INFO = "rate_limit_info";
    private static final String FIELD_WINDOWS = "unifiedWindows";
    private static final String FIELD_STATUS = "status";
    private static final String FIELD_RESETS_AT = "resetsAt";
    private static final String FIELD_UTILIZATION = "utilization";
    private static final String FIELD_LIMIT_TYPE = "rateLimitType";
    private static final String FIELD_USING_OVERAGE = "isUsingOverage";
    private static final String FIELD_OVERAGE_STATUS = "overageStatus";

    private ClaudeRateLimitParser() {
    }

    /** The plan usage the event reports, or null when it carries no limit window. */
    static @Nullable PlanUsage parse(@NotNull JsonObject event, @NotNull Instant now) {
        JsonObject info = object(event, FIELD_INFO);
        if (info == null) return null;
        List<PlanUsage.Window> windows = new ArrayList<>();
        JsonObject unified = object(info, FIELD_WINDOWS);
        if (unified != null) {
            for (Map.Entry<String, JsonElement> entry : unified.entrySet()) {
                if (entry.getValue().isJsonObject()) windows.add(window(entry.getKey(), entry.getValue().getAsJsonObject()));
            }
        }
        if (windows.isEmpty()) {
            String type = string(info, FIELD_LIMIT_TYPE);
            if (type != null) windows.add(window(type, info));
        }
        if (windows.isEmpty()) return null;
        return new PlanUsage(windows, string(info, FIELD_STATUS), bool(info, FIELD_USING_OVERAGE),
            string(info, FIELD_OVERAGE_STATUS), now);
    }

    private static @NotNull PlanUsage.Window window(@NotNull String id, @NotNull JsonObject window) {
        Number resetsAt = number(window, FIELD_RESETS_AT);
        Number utilization = number(window, FIELD_UTILIZATION);
        return new PlanUsage.Window(id,
            utilization == null ? null : utilization.doubleValue(),
            resetsAt == null ? null : Instant.ofEpochSecond(resetsAt.longValue()),
            string(window, FIELD_STATUS));
    }

    private static @Nullable JsonObject object(@NotNull JsonObject parent, @NotNull String field) {
        JsonElement value = parent.get(field);
        return value != null && value.isJsonObject() ? value.getAsJsonObject() : null;
    }

    private static @Nullable String string(@NotNull JsonObject parent, @NotNull String field) {
        JsonElement value = parent.get(field);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : null;
    }

    private static @Nullable Number number(@NotNull JsonObject parent, @NotNull String field) {
        JsonElement value = parent.get(field);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()
            ? value.getAsNumber() : null;
    }

    private static boolean bool(@NotNull JsonObject parent, @NotNull String field) {
        JsonElement value = parent.get(field);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean()
            && value.getAsBoolean();
    }
}
