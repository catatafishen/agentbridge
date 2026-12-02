package com.github.catatafishen.agentbridge.ui;

import com.github.catatafishen.agentbridge.bridge.EntryData;
import com.github.catatafishen.agentbridge.bridge.MessageFormatter;
import com.github.catatafishen.agentbridge.services.ToolCallRecord;
import com.github.catatafishen.agentbridge.services.ToolCallTracker;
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
 * A tool call ended by Stop is saved with its end status, so a restored session does not show it running.
 */
public class BroadcastChatPanelStoppedToolCallTest extends BasePlatformTestCase {

    private static final String STOP_REASON = "Stopped by user";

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
        // A new session takes its start time from the prompt.
        EntryData.Prompt prompt = new EntryData.Prompt("Read a.txt", "2026-01-01T00:00:00Z");
        List<EntryData> turn = new ArrayList<>(List.of(prompt));
        turn.addAll(panel.getEntryStore().getEntries());
        conversations.appendEntries(basePath, turn);
        return id;
    }

    private EntryData.ToolCall stopAndReload() {
        tracker.stopAllInFlight(STOP_REASON);
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();
        conversations.awaitPendingSave(5_000);
        List<EntryData> saved = conversations.loadEntries(basePath);
        assertNotNull(saved);
        return saved.stream()
            .filter(EntryData.ToolCall.class::isInstance)
            .map(EntryData.ToolCall.class::cast)
            .findFirst()
            .orElseThrow();
    }

    public void testAStoppedToolCallIsSavedAsFailedWithTheReason() {
        startSavedToolCall();

        EntryData.ToolCall saved = stopAndReload();

        assertEquals(MessageFormatter.ChipStatus.FAILED, saved.getStatus());
        assertEquals(STOP_REASON, saved.getResult());
    }

    public void testAToolThatRanBeforeTheStopIsSavedWithItsOwnResult() {
        String id = startSavedToolCall();
        tracker.mcpComplete(id, "file contents", true);

        EntryData.ToolCall saved = stopAndReload();

        assertEquals(MessageFormatter.ChipStatus.COMPLETE, saved.getStatus());
        assertEquals("file contents", saved.getResult());
    }
}
