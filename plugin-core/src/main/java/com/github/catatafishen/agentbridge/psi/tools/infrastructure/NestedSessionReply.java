package com.github.catatafishen.agentbridge.psi.tools.infrastructure;

import com.github.catatafishen.agentbridge.client.nested.NestedSessionJobs;
import com.github.catatafishen.agentbridge.client.nested.NestedSessionPolicy;
import com.github.catatafishen.agentbridge.client.nested.NestedSessionRunner;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * What the nested-session tools answer. Kept apart from the tools so both say the same thing, and so the wording
 * can be tested without a project.
 */
final class NestedSessionReply {

    static final String READ_TOOL_ID = NestedSessionPolicy.READ_TOOL_ID;

    private NestedSessionReply() {
    }

    /**
     * The reply for a session that ended: its answer, or an error that says why there is none.
     */
    static @NotNull String finished(@NotNull NestedSessionRunner.Result result) {
        String usage = usage(result.usage());
        if (result.status() == NestedSessionRunner.Status.COMPLETED) {
            return result.text() + usage;
        }
        String partial = result.text().isEmpty() ? "" : "\n\nPartial answer:\n" + result.text();
        return "Error: " + result.error() + partial + usage;
    }

    /**
     * The usage footer, or an empty string when the agent reported nothing. Fields it did not report are left out,
     * not shown as zero.
     */
    static @NotNull String usage(@Nullable NestedSessionRunner.Usage usage) {
        if (usage == null) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        if (usage.contextUsed() != null && usage.contextSize() != null && usage.contextSize() > 0) {
            long percent = Math.round(100.0 * usage.contextUsed() / usage.contextSize());
            parts.add("context " + usage.contextUsed() + " of " + usage.contextSize() + " tokens (" + percent + "%)");
        } else if (usage.contextUsed() != null) {
            parts.add("context " + usage.contextUsed() + " tokens");
        } else if (usage.contextSize() != null) {
            parts.add("context window " + usage.contextSize() + " tokens");
        }
        if (usage.inputTokens() != null) {
            parts.add("input " + usage.inputTokens());
        }
        if (usage.outputTokens() != null) {
            parts.add("output " + usage.outputTokens());
        }
        if (usage.costUsd() != null) {
            parts.add(String.format(Locale.ROOT, "cost %.4f USD", usage.costUsd()));
        }
        return parts.isEmpty() ? "" : "\n\n[Nested session usage] " + String.join(", ", parts);
    }

    /**
     * The reply for a session that is still going when the caller stops waiting. It is not an error: the session
     * carries on, and the reply says how to get its result.
     */
    static @NotNull String stillRunning(@NotNull NestedSessionJobs.Job job, int waitedSeconds) {
        String sofar = job.text();
        return "The nested session is still running (waited " + waitedSeconds + "s). Session id: " + job.id()
            + ". Call " + READ_TOOL_ID + " with session_id \"" + job.id() + "\" and wait_seconds to wait for it "
            + "again, or with cancel: true to stop it."
            + (sofar.isEmpty() ? "" : "\n\nAnswer so far:\n" + sofar);
    }

    static @NotNull String unknownSession(@NotNull String id, @NotNull List<String> running) {
        return "Error: No nested session with id '" + id + "'. Its result may have been dropped after an hour. "
            + (running.isEmpty() ? "None is running." : "Running: " + String.join(", ", running) + ".");
    }
}
