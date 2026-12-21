package com.github.catatafishen.agentbridge.ui.side;

import com.github.catatafishen.agentbridge.model.PlanUsage;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.Map;

/**
 * The text of the Stats tab's plan usage rows: one row per limit window, such as {@code 5-hour  38% · resets 15:00}.
 */
final class PlanUsageFormatter {

    /** A window this full is shown in the error colour. */
    static final double ALERT_UTILIZATION = 0.9;

    private static final Map<String, String> WINDOW_LABELS = Map.of(
        "five_hour", "5-hour",
        "seven_day", "Weekly",
        "seven_day_opus", "Weekly (Opus)",
        "seven_day_sonnet", "Weekly (Sonnet)");

    private static final String IN_USE = "in use";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH);
    private static final DateTimeFormatter DAY_AND_TIME = DateTimeFormatter.ofPattern("EEE HH:mm", Locale.ENGLISH);
    private static final DateTimeFormatter DATE_AND_TIME = DateTimeFormatter.ofPattern("MMM d HH:mm", Locale.ENGLISH);
    /** Resets up to this many days ahead are named by weekday; later ones by date. */
    private static final long WEEKDAY_HORIZON_DAYS = 6;

    private PlanUsageFormatter() {
    }

    /** The row label of a window: a known id gets its name, any other its id in words ({@code overage} → Overage). */
    static @NotNull String label(@NotNull String windowId) {
        String known = WINDOW_LABELS.get(windowId);
        if (known != null) return known;
        String words = windowId.replace('_', ' ').trim();
        if (words.isEmpty()) return windowId;
        return Character.toUpperCase(words.charAt(0)) + words.substring(1);
    }

    /**
     * The row value of a window: the used share and when it resets. Once the reset time has passed, the share is
     * out of date (the agent reports again only with the next request), so only the reset is shown.
     */
    static @NotNull String value(@NotNull PlanUsage.Window window, @NotNull Instant now, @NotNull ZoneId zone) {
        Instant resetsAt = window.resetsAt();
        if (resetsAt != null && !resetsAt.isAfter(now)) {
            return "reset " + reset(resetsAt, now, zone);
        }
        StringBuilder text = new StringBuilder();
        Double utilization = window.utilization();
        if (utilization != null) {
            text.append(Math.round(utilization * 100)).append('%');
        } else if (window.isRejected()) {
            text.append("limit reached");
        }
        if (resetsAt != null) {
            if (!text.isEmpty()) text.append(" · ");
            text.append("resets ").append(reset(resetsAt, now, zone));
        }
        return text.isEmpty() ? "unknown" : text.toString();
    }

    /** Whether a window is shown as a problem: the limit is reached, or it is nearly full and has not reset yet. */
    static boolean isAlert(@NotNull PlanUsage.Window window, @NotNull Instant now) {
        Instant resetsAt = window.resetsAt();
        if (resetsAt != null && !resetsAt.isAfter(now)) return false;
        if (window.isRejected()) return true;
        Double utilization = window.utilization();
        return utilization != null && utilization >= ALERT_UTILIZATION;
    }

    /**
     * The extra usage row's value, or null when the row is hidden. It shows only while extra usage is being paid: not
     * after every window has reset, since the account is back within its plan until a request says otherwise.
     */
    static @Nullable String overage(@NotNull PlanUsage usage, @NotNull Instant now) {
        if (!usage.usingOverage()) return null;
        boolean everyWindowReset = usage.windows().stream()
            .allMatch(window -> window.resetsAt() != null && !window.resetsAt().isAfter(now));
        return everyWindowReset ? null : IN_USE;
    }

    /** A reset time: the time alone today, the weekday and time within a week, else the date and time. */
    static @NotNull String reset(@NotNull Instant resetsAt, @NotNull Instant now, @NotNull ZoneId zone) {
        ZonedDateTime at = resetsAt.atZone(zone);
        ZonedDateTime today = now.atZone(zone);
        long days = ChronoUnit.DAYS.between(today.toLocalDate(), at.toLocalDate());
        if (days == 0) return at.format(TIME);
        if (Math.abs(days) <= WEEKDAY_HORIZON_DAYS) return at.format(DAY_AND_TIME);
        return at.format(DATE_AND_TIME);
    }
}
