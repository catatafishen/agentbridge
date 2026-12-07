package com.github.catatafishen.agentbridge.ui;

import com.github.catatafishen.agentbridge.bridge.EntryData;
import com.github.catatafishen.agentbridge.bridge.MessageFormatter;
import com.github.catatafishen.agentbridge.services.ToolCallRecord;
import com.github.catatafishen.agentbridge.services.ToolCallTracker;
import com.github.catatafishen.agentbridge.session.BackgroundSubAgentNotes;
import com.github.catatafishen.agentbridge.session.db.ConversationDatabase;
import com.github.catatafishen.agentbridge.session.db.ConversationService;
import com.intellij.openapi.components.ComponentManager;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.util.io.FileUtil;
import com.intellij.testFramework.PlatformTestUtil;
import com.intellij.testFramework.ServiceContainerUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;

import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;

/**
 * A tool call or sub-agent ended by Stop is saved with its end status, so a restored session shows how it ended.
 */
public class BroadcastChatPanelStoppedToolCallTest extends BasePlatformTestCase {

    private static final String STOP_REASON = BackgroundSubAgentNotes.STOPPED_BY_USER;

    private ConversationDatabase database;
    private ConversationService conversations;
    private String basePath;
    private BroadcastChatPanel panel;
    private ToolCallTracker tracker;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        database = new ConversationDatabase();
        database.initializeWithConnection(DriverManager.getConnection("jdbc:sqlite::memory:"));
        conversations = new ConversationService(database);
        conversations.setCurrentAgent("test-agent");
        ServiceContainerUtil.replaceService(
            (ComponentManager) getProject(), ConversationService.class, conversations, getTestRootDisposable());
        basePath = FileUtil.createTempDirectory("stopped-tool-call", null, true).getPath();
        panel = new BroadcastChatPanel(getProject(), new NativeChatPanel(getProject()));
        tracker = ToolCallTracker.getInstance(getProject());
    }

    @Override
    protected void tearDown() throws Exception {
        try {
            Disposer.dispose(panel);
            database.dispose();
            // Closes the project's own conversation DB before the framework deletes the temp project dir (Windows locks it).
            ConversationDatabase.getInstance(getProject()).dispose();
        } finally {
            super.tearDown();
        }
    }

    private String startSavedToolCall() {
        ToolCallRecord callRecord = tracker.acpRegister("acp-1", "read_file", "Read a.txt", null, "read",
            ToolCallRecord.RoutingType.REGULAR, null);
        String id = callRecord.getRecordId();
        panel.addToolCallEntry(id, "read_file", null, "read", false);
        saveTurn("Read a.txt");
        return id;
    }

    private String startSubAgent() {
        ToolCallRecord callRecord = tracker.acpRegister("acp-2", "task", "Explore the project", null, "other",
            ToolCallRecord.RoutingType.SUB_AGENT, null);
        String id = callRecord.getRecordId();
        panel.addSubAgentEntry(id, "general", "Explore the project", "Look around",
            new ChatPanelApi.SubAgentInitialState());
        return id;
    }

    private void startSubAgentToolCall(String subAgentId) {
        ToolCallRecord callRecord = tracker.acpRegister("acp-3", "read_file", "Read b.txt", null, "read",
            ToolCallRecord.RoutingType.SUB_AGENT_INTERNAL, null);
        String id = callRecord.getRecordId();
        panel.addSubAgentToolCall(subAgentId, id, "read_file", null, "read");
        panel.updateSubAgentToolCall(id, MessageFormatter.ChipStatus.RUNNING, null, null, false, null, null);
    }

    private void saveTurn(String promptText) {
        // A new session takes its start time from the prompt.
        EntryData.Prompt prompt = new EntryData.Prompt(promptText, "2026-01-01T00:00:00Z");
        List<EntryData> turn = new ArrayList<>(List.of(prompt));
        turn.addAll(panel.getEntryStore().getEntries());
        conversations.appendEntries(basePath, turn);
    }

    private <T extends EntryData> T stopAndReload(Class<T> type) {
        tracker.stopAllInFlight(STOP_REASON);
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();
        conversations.awaitPendingSave(5_000);
        List<EntryData> saved = conversations.loadEntries(basePath);
        assertNotNull(saved);
        return saved.stream()
            .filter(type::isInstance)
            .map(type::cast)
            .findFirst()
            .orElseThrow();
    }

    public void testAStoppedToolCallIsSavedAsFailedWithTheReason() {
        startSavedToolCall();

        EntryData.ToolCall saved = stopAndReload(EntryData.ToolCall.class);

        assertEquals(MessageFormatter.ChipStatus.FAILED, saved.getStatus());
        assertEquals(STOP_REASON, saved.getResult());
    }

    public void testAToolThatRanBeforeTheStopIsSavedWithItsOwnResult() {
        String id = startSavedToolCall();
        tracker.mcpComplete(id, "file contents", true);

        EntryData.ToolCall saved = stopAndReload(EntryData.ToolCall.class);

        assertEquals(MessageFormatter.ChipStatus.COMPLETE, saved.getStatus());
        assertEquals("file contents", saved.getResult());
    }

    public void testAStoppedSubAgentIsSavedAsFailedWithTheStoppedNote() {
        startSubAgent();
        saveTurn("Explore the project");

        EntryData.SubAgent saved = stopAndReload(EntryData.SubAgent.class);

        assertEquals(MessageFormatter.ChipStatus.FAILED, saved.getStatus());
        assertEquals(BackgroundSubAgentNotes.STOPPED, saved.getResult());
    }

    public void testAStoppedSubAgentsRunningToolCallIsSavedAsFailed() {
        startSubAgentToolCall(startSubAgent());
        saveTurn("Explore the project");

        EntryData.SubAgent saved = stopAndReload(EntryData.SubAgent.class);

        EntryData.ToolCall child = (EntryData.ToolCall) saved.getChildren().getFirst();
        assertEquals(MessageFormatter.ChipStatus.FAILED, child.getStatus());
        assertEquals(STOP_REASON, child.getResult());
    }

    public void testASubAgentThatEndedBeforeTheStopKeepsItsResult() {
        String id = startSubAgent();
        saveTurn("Explore the project");
        panel.updateSubAgentResult(id, MessageFormatter.ChipStatus.COMPLETE, "Found it", null, false, null);

        EntryData.SubAgent saved = stopAndReload(EntryData.SubAgent.class);

        assertEquals(MessageFormatter.ChipStatus.COMPLETE, saved.getStatus());
        assertEquals("Found it", saved.getResult());
    }
}
