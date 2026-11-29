package com.github.catatafishen.agentbridge.session.exporters;

import com.github.catatafishen.agentbridge.bridge.EntryData;
import com.github.catatafishen.agentbridge.session.BackgroundSubAgentNotes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SubAgentReportTest {

    static final String REPORT = "## Review\nStrengths: small diff.";
    static final String EXPORTED = "[Subagent (general): Review the change]\n" + REPORT;

    /**
     * A background sub-agent as AgentBridge stores it: a status note as its result and the report as its last text.
     */
    static EntryData.SubAgent finishedInBackground() {
        EntryData.SubAgent subAgent = new EntryData.SubAgent("general", "Review the change");
        subAgent.setResult(BackgroundSubAgentNotes.COMPLETED);
        subAgent.setChildren(List.of(
            new EntryData.Text("Looking at the diff."),
            new EntryData.ToolCall("read_file", "{}"),
            new EntryData.Text(REPORT),
            new EntryData.Thinking("Done.")));
        return subAgent;
    }

    @Test
    void aResultThatIsAnAnswerIsTheReport() {
        EntryData.SubAgent subAgent = finishedInBackground();
        subAgent.setResult("Found 3 issues.");
        assertEquals("Found 3 issues.", SubAgentReport.textFor(subAgent));
    }

    @Test
    void aStatusNoteGivesWayToTheLastText() {
        assertEquals(REPORT, SubAgentReport.textFor(finishedInBackground()));
    }

    @ParameterizedTest
    @ValueSource(strings = {BackgroundSubAgentNotes.CONTINUED, BackgroundSubAgentNotes.QUIET})
    void theOtherNotesOfANormalEndAlsoGiveWayToTheLastText(String note) {
        EntryData.SubAgent subAgent = finishedInBackground();
        subAgent.setResult(note);
        assertEquals(REPORT, SubAgentReport.textFor(subAgent));
    }

    @Test
    void aFailureNoteStaysAndTheLastTextIsMarkedUnfinished() {
        EntryData.SubAgent subAgent = finishedInBackground();
        String note = BackgroundSubAgentNotes.FAILED + ": rate limited";
        subAgent.setResult(note);
        assertEquals(note + SubAgentReport.UNFINISHED_TEXT_LABEL + REPORT, SubAgentReport.textFor(subAgent));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        BackgroundSubAgentNotes.RUNNING, BackgroundSubAgentNotes.INTERRUPTED, BackgroundSubAgentNotes.STOPPED,
        BackgroundSubAgentNotes.SESSION_ENDED})
    void aSubAgentThatDidNotFinishKeepsItsNote(String note) {
        EntryData.SubAgent subAgent = finishedInBackground();
        subAgent.setResult(note);
        assertEquals(note + SubAgentReport.UNFINISHED_TEXT_LABEL + REPORT, SubAgentReport.textFor(subAgent));
    }

    @Test
    void aFailureNoteWithoutTextStaysAlone() {
        EntryData.SubAgent subAgent = new EntryData.SubAgent("general", "Review the change");
        subAgent.setResult(BackgroundSubAgentNotes.STOPPED);
        assertEquals(BackgroundSubAgentNotes.STOPPED, SubAgentReport.textFor(subAgent));
    }

    @Test
    void aBlankResultGivesWayToTheLastText() {
        EntryData.SubAgent subAgent = finishedInBackground();
        subAgent.setResult("  ");
        assertEquals(REPORT, SubAgentReport.textFor(subAgent));
    }

    @Test
    void withoutTextTheNoteStays() {
        EntryData.SubAgent subAgent = finishedInBackground();
        subAgent.setChildren(List.of(new EntryData.ToolCall("read_file", "{}"), new EntryData.Text(" ")));
        assertEquals(BackgroundSubAgentNotes.COMPLETED, SubAgentReport.textFor(subAgent));
    }

    @Test
    void withNeitherResultNorChildrenThereIsNoReport() {
        assertEquals("", SubAgentReport.textFor(new EntryData.SubAgent("general", "")));
    }

    @Test
    void exportTextIsTheHeaderThenTheReport() {
        assertEquals(EXPORTED, SubAgentReport.exportText(finishedInBackground()));
    }

    @Test
    void exportTextWithoutDescriptionOrReportIsJustTheHeader() {
        assertEquals("[Subagent (Plan)]", SubAgentReport.exportText(new EntryData.SubAgent("Plan", "")));
    }

    @Test
    void withReportsAsTextReplacesOnlyTheSubAgents() {
        EntryData.Prompt prompt = new EntryData.Prompt("review it");
        List<EntryData> out = SubAgentReport.withReportsAsText(List.of(prompt, finishedInBackground()));
        assertEquals(prompt, out.get(0));
        assertEquals(EXPORTED, ((EntryData.Text) out.get(1)).getRaw());
    }

    @Test
    void asTextKeepsTheSubAgentsTimestampAgentAndModel() {
        EntryData.SubAgent subAgent = new EntryData.SubAgent(
            "general", "d", null, "Answer", "done", 0, null, false, null, "2026-11-28T10:00:00Z", "build", "m1", "id");
        EntryData.Text text = SubAgentReport.asText(subAgent);
        assertEquals("[Subagent (general): d]\nAnswer", text.getRaw());
        assertEquals("2026-11-28T10:00:00Z", text.getTimestamp());
        assertEquals("build", text.getAgent());
        assertEquals("m1", text.getModel());
    }
}
