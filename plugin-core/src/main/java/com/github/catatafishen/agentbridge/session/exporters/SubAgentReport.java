package com.github.catatafishen.agentbridge.session.exporters;

import com.github.catatafishen.agentbridge.bridge.EntryData;
import com.github.catatafishen.agentbridge.session.BackgroundSubAgentNotes;
import org.jetbrains.annotations.NotNull;

import java.util.List;

/**
 * What an exported conversation says about a sub-agent: a header with its type and description, then its report.
 *
 * <p>A background sub-agent's saved result is only a status note ("✓ Finished. The main agent's report follows."):
 * the agent hands the report to the main agent inside its own session and never sends it to the client. The only
 * copy AgentBridge keeps is the sub-agent's last text in {@link EntryData.SubAgent#getChildren()}, so without it a
 * conversation rebuilt for an agent (reconnect, agent switch) loses the report. Only the report goes in, not the
 * sub-agent's tool calls or reasoning: the main agent got only the report in the first place.</p>
 */
final class SubAgentReport {

    /**
     * Put between the note and the last text of a sub-agent that did not finish: that text is where it stopped.
     */
    static final String UNFINISHED_TEXT_LABEL = "\nWhat it wrote last, not a finished report:\n";

    private SubAgentReport() {
    }

    /**
     * The sub-agent's report: its result when that is an answer; for a sub-agent that finished normally its last
     * text, else the note. For one that did not finish (still running, failed, interrupted, stopped, its session
     * ended) the note stays, followed by its last text marked as unfinished. {@code ""} when there is nothing.
     */
    @NotNull
    static String textFor(@NotNull EntryData.SubAgent subAgent) {
        String result = subAgent.getResult();
        String lastText = lastText(subAgent.getChildren());
        if (result == null || result.isBlank()) return lastText;
        if (!BackgroundSubAgentNotes.isNote(result)) return result;
        if (lastText.isBlank()) return result;
        if (BackgroundSubAgentNotes.isFinishedNote(result)) return lastText;
        return result + UNFINISHED_TEXT_LABEL + lastText;
    }

    /**
     * {@code [Subagent (type): description]}, then the report on the next line when there is one.
     */
    @NotNull
    static String exportText(@NotNull EntryData.SubAgent subAgent) {
        StringBuilder sb = new StringBuilder("[Subagent (").append(subAgent.getAgentType()).append(")");
        if (!subAgent.getDescription().isEmpty()) sb.append(": ").append(subAgent.getDescription());
        sb.append("]");
        String report = textFor(subAgent);
        if (!report.isEmpty()) sb.append("\n").append(report);
        return sb.toString();
    }

    /**
     * {@link #exportText} as an assistant text entry, for exporters that have no sub-agent form of their own.
     */
    @NotNull
    static EntryData.Text asText(@NotNull EntryData.SubAgent subAgent) {
        return new EntryData.Text(
            exportText(subAgent), subAgent.getTimestamp(), subAgent.getAgent(), subAgent.getModel());
    }

    /**
     * {@code entries} with each sub-agent replaced by {@link #asText}.
     */
    @NotNull
    static List<EntryData> withReportsAsText(@NotNull List<EntryData> entries) {
        return entries.stream()
            .map(e -> e instanceof EntryData.SubAgent subAgent ? asText(subAgent) : e)
            .toList();
    }

    @NotNull
    private static String lastText(@NotNull List<EntryData> children) {
        for (int i = children.size() - 1; i >= 0; i--) {
            if (children.get(i) instanceof EntryData.Text text && !text.getRaw().isBlank()) return text.getRaw();
        }
        return "";
    }
}
