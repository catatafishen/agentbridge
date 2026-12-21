package com.github.catatafishen.agentbridge.model;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.time.Instant;
import java.util.List;

/**
 * How much of a subscription plan's usage limits the account has used, as the agent last reported it.
 *
 * <p>A plan has several limit windows at once, such as a five-hour and a seven-day one. Each fills up and resets on
 * its own, so each is kept apart.</p>
 *
 * @param windows       the limit windows, in the order the agent listed them
 * @param status        the agent's overall verdict ({@code allowed}, {@code allowed_warning}, {@code rejected}),
 *                      or null when it gave none
 * @param usingOverage  whether requests are now paid as extra usage beyond the plan
 * @param overageStatus whether extra usage is available ({@code allowed}, {@code rejected}), or null when unknown
 * @param receivedAt    when the agent reported it
 */
public record PlanUsage(@NotNull List<Window> windows,
                        @Nullable String status,
                        boolean usingOverage,
                        @Nullable String overageStatus,
                        @NotNull Instant receivedAt) {

    /** The status a limit has when the account cannot send more requests until it resets. */
    public static final String STATUS_REJECTED = "rejected";

    public PlanUsage {
        windows = List.copyOf(windows);
    }

    /**
     * One limit window.
     *
     * @param id          the agent's name for it, such as {@code five_hour} or {@code seven_day}
     * @param utilization the used share, from 0 to 1, or null when the agent gave none
     * @param resetsAt    when the window starts again, or null when unknown
     * @param status      the window's own status ({@code allowed}, {@code allowed_warning}, {@code rejected}), or null
     */
    public record Window(@NotNull String id,
                         @Nullable Double utilization,
                         @Nullable Instant resetsAt,
                         @Nullable String status) {

        public boolean isRejected() {
            return STATUS_REJECTED.equals(status);
        }
    }
}
