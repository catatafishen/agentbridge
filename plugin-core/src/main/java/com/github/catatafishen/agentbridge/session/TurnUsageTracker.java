package com.github.catatafishen.agentbridge.session;

import com.github.catatafishen.agentbridge.model.SessionUpdate;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * The tokens, cost and context of the running turn. They come from the turn's own usage
 * ({@link SessionUpdate.TurnUsage}) and from ACP's {@code usage_update} ({@link SessionUpdate.SessionUsage}),
 * whose cost is the session's running total, so the turn's cost is how much that total rose during the turn.
 *
 * <p>Updates come from the agent's threads and the figures are read and reset from others, so every method locks.</p>
 */
public final class TurnUsageTracker {

    private int inputTokens;
    private int outputTokens;
    private @Nullable Double costUsd;
    private boolean costFromSessionGauge;
    private @Nullable Long contextUsed;
    private @Nullable Long contextSize;
    private @Nullable Double sessionCostUsd;
    private @Nullable Double sessionCostAtTurnStartUsd;

    /** Clears the turn's figures and keeps the session's running cost as the turn's starting point. */
    public synchronized void startTurn() {
        inputTokens = 0;
        outputTokens = 0;
        costUsd = null;
        costFromSessionGauge = false;
        contextUsed = null;
        contextSize = null;
        sessionCostAtTurnStartUsd = sessionCostUsd;
    }

    /** Forgets the session's running cost, for an agent session whose total starts again from zero. */
    public synchronized void resetSession() {
        sessionCostUsd = null;
        sessionCostAtTurnStartUsd = null;
    }

    /**
     * Takes the turn's tokens, and its cost and context where {@code usage} has them; a figure it leaves out keeps
     * what a {@code usage_update} reported, and so does a context without both its figures. Returns whether the
     * context changed.
     */
    public synchronized boolean add(@NotNull SessionUpdate.TurnUsage usage) {
        inputTokens = usage.inputTokens();
        outputTokens = usage.outputTokens();
        if (usage.costUsd() != null) {
            costUsd = usage.costUsd();
            costFromSessionGauge = false;
        }
        if (usage.contextUsed() == null || usage.contextSize() == null) return false;
        contextUsed = usage.contextUsed();
        contextSize = usage.contextSize();
        return true;
    }

    /**
     * Takes a {@code usage_update}: the context, and the session's running cost. An update without a cost leaves
     * the last total, as ACP's patch semantics say.
     */
    public synchronized void add(@NotNull SessionUpdate.SessionUsage usage) {
        contextUsed = usage.used();
        contextSize = usage.size();
        Double total = usage.costUsd();
        if (total == null) return;
        sessionCostUsd = total;
        Double start = sessionCostAtTurnStartUsd;
        // A total below the turn's start means the agent began a new session or compacted it.
        costUsd = start == null || total < start ? total : total - start;
        costFromSessionGauge = true;
    }

    public synchronized int inputTokens() {
        return inputTokens;
    }

    public synchronized int outputTokens() {
        return outputTokens;
    }

    public synchronized @Nullable Double costUsd() {
        return costUsd;
    }

    /** Whether {@link #costUsd()} is the rise of the session's running total rather than a cost the turn reported. */
    public synchronized boolean isCostFromSessionGauge() {
        return costFromSessionGauge;
    }

    public synchronized @Nullable Long contextUsed() {
        return contextUsed;
    }

    public synchronized @Nullable Long contextSize() {
        return contextSize;
    }
}
