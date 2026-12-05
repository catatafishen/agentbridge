package com.github.catatafishen.agentbridge.client.claude;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Turns Claude CLI's {@code total_cost_usd} into a turn's cost. The CLI reports the running total of its session, and
 * {@code --resume} carries that total on, so a turn costs the difference from the session's previous total.
 */
final class ClaudeSessionCost {

    private static final char SEPARATOR = ' ';

    private final Map<String, Double> totals = new ConcurrentHashMap<>();

    /**
     * Records a session's new total and returns what the turn that produced it cost. The CLI usually keeps the id on
     * {@code --resume}; a session the run resumed under another id takes that session's total as its previous one. With no previous total, or a total that went down,
     * the whole total is the turn's cost.
     */
    double turnCost(@NotNull String cliSessionId, @Nullable String resumedFrom, double sessionTotal) {
        Double previous = totals.put(cliSessionId, sessionTotal);
        if (previous == null && resumedFrom != null && !resumedFrom.equals(cliSessionId)) {
            previous = totals.get(resumedFrom);
        }
        if (previous == null || sessionTotal < previous) return sessionTotal;
        return sessionTotal - previous;
    }

    void clear() {
        totals.clear();
    }

    /** The session's last total as {@code "<cliSessionId> <total>"}, for {@link #restore}; null if unknown. */
    @Nullable
    String save(@NotNull String cliSessionId) {
        Double total = totals.get(cliSessionId);
        return total == null ? null : cliSessionId + SEPARATOR + total;
    }

    /** Takes back a total from {@link #save}, unless this session already has a newer one. Ignores malformed text. */
    void restore(@Nullable String saved) {
        if (saved == null) return;
        int split = saved.lastIndexOf(SEPARATOR);
        if (split <= 0) return;
        try {
            double total = Double.parseDouble(saved.substring(split + 1));
            totals.putIfAbsent(saved.substring(0, split), total);
        } catch (NumberFormatException e) {
            // A malformed value leaves the session unknown, so its next turn counts the whole total.
        }
    }
}
