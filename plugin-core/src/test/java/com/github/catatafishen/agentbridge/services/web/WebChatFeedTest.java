package com.github.catatafishen.agentbridge.services.web;

import com.github.catatafishen.agentbridge.bridge.EntryData;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebChatFeedTest {

    private final WebEventBus bus = new WebEventBus();
    private final List<WebEventBus.Event> received = new ArrayList<>();
    private final List<Runnable> scheduled = new ArrayList<>();
    private final List<WebNotifier.Kind> attention = new ArrayList<>();
    private boolean active = true;
    private long now = 1_000;
    private WebChatFeed feed;

    @BeforeEach
    void setUp() {
        feed = new WebChatFeed(bus, () -> active, (task, delay) -> scheduled.add(task), () -> now, attention::add);
        bus.subscribe(0, received::add);
    }

    @Test
    void aNewPermissionRequestCallsForAttentionOnce() {
        feed.permissionRequested("r1", "edit_text", "Edit Foo.java");
        feed.permissionRequested("r1", "edit_text", "Edit Foo.java");
        feed.permissionRequested("r2", "run_command", "Run ls");
        assertEquals(List.of(WebNotifier.Kind.PERMISSION, WebNotifier.Kind.PERMISSION), attention);
    }

    @Test
    void aNewQuestionCallsForAttentionButARepeatOfTheSameOneDoesNot() {
        feed.questionAsked("q1", "Which?", List.of(), List.of(), 5_000);
        feed.questionAsked("q1", "Which?", List.of(), List.of(), 5_000);
        feed.questionExtended("q1", 9_000);
        feed.questionAsked("q2", "And now?", List.of(), List.of(), 9_000);
        assertEquals(List.of(WebNotifier.Kind.QUESTION, WebNotifier.Kind.QUESTION), attention);
    }

    @Test
    void nothingCallsForAttentionWhileTheServerIsStopped() {
        active = false;
        feed.permissionRequested("r1", "edit_text", "Edit Foo.java");
        feed.questionAsked("q1", "Which?", List.of(), List.of(), 5_000);
        assertTrue(attention.isEmpty());
    }

    private List<String> types() {
        return received.stream().map(WebEventBus.Event::type).toList();
    }

    private JsonObject data(int index) {
        return JsonParser.parseString(received.get(index).data()).getAsJsonObject();
    }

    private JsonObject lastPending() {
        assertEquals(WebChatFeed.PENDING_EVENT, received.getLast().type());
        return data(received.size() - 1);
    }

    private static EntryData.Text text(String id, String raw) {
        return new EntryData.Text(raw, "", "", "", id);
    }

    @Test
    void anEntryIsPublishedWhole() {
        feed.entryChanged(new EntryData.Prompt("hello", "ts", null, "p1"));
        assertEquals(List.of(WebChatFeed.ENTRY_EVENT), types());
        assertEquals("p1", data(0).get("id").getAsString());
        assertEquals("prompt", data(0).get("type").getAsString());
    }

    @Test
    void aMissingEntryPublishesNothing() {
        feed.entryChanged(null);
        assertTrue(received.isEmpty());
    }

    @Test
    void streamedTextIsHeldUntilTheScheduledFlushAndThenSentAsOnePart() {
        EntryData.Text entry = text("t1", "");
        feed.textAppended(entry, "Hel", 3);
        feed.textAppended(entry, "lo", 5);
        assertTrue(received.isEmpty());
        assertEquals(1, scheduled.size(), "one flush is scheduled for the whole burst");

        scheduled.getFirst().run();
        assertEquals(List.of(WebChatFeed.DELTA_EVENT), types());
        assertEquals("t1", data(0).get("id").getAsString());
        assertEquals("text", data(0).get("type").getAsString());
        assertEquals(0, data(0).get("offset").getAsInt());
        assertEquals("Hello", data(0).get("text").getAsString());
    }

    @Test
    void theNextPartOfTheSameEntryStartsWhereTheLastOneEnded() {
        EntryData.Text entry = text("t1", "");
        feed.textAppended(entry, "Hello", 5);
        scheduled.removeFirst().run();
        feed.textAppended(entry, " world", 11);
        scheduled.removeFirst().run();
        assertEquals(5, data(1).get("offset").getAsInt());
        assertEquals(" world", data(1).get("text").getAsString());
    }

    @Test
    void anotherEventFlushesHeldTextFirstSoOrderIsKept() {
        feed.textAppended(text("t1", ""), "Let me check", 12);
        feed.entryChanged(new EntryData.ToolCall("read_file"));
        assertEquals(List.of(WebChatFeed.DELTA_EVENT, WebChatFeed.ENTRY_EVENT), types());
    }

    @Test
    void thinkingTextIsMarkedAsThinking() {
        feed.textAppended(new EntryData.Thinking("", "", "", "", "k1"), "hmm", 3);
        scheduled.getFirst().run();
        assertEquals("thinking", data(0).get("type").getAsString());
    }

    @Test
    void aResetDiscardsHeldTextBecauseTheSnapshotReplacesIt() {
        feed.textAppended(text("t1", ""), "gone", 4);
        feed.reset();
        scheduled.getFirst().run();
        assertEquals(List.of(WebChatFeed.RESET_EVENT), types());
    }

    @Test
    void nothingIsPublishedWhileTheServerIsNotRunning() {
        active = false;
        feed.entryChanged(new EntryData.Prompt("hello"));
        feed.textAppended(text("t1", ""), "x", 1);
        feed.entryRemoved("p1");
        feed.notice("error", "boom");
        feed.permissionRequested("r1", "Run command", "ls");
        feed.reset();
        assertTrue(received.isEmpty());
        assertTrue(scheduled.isEmpty());
    }

    @Test
    void aRequestMadeWhileNotRunningIsInTheSnapshotOnceTheServerRuns() {
        active = false;
        feed.permissionRequested("r1", "Run command", "ls");
        active = true;
        assertEquals(1, feed.snapshot().getAsJsonObject("pending").getAsJsonArray("permissions").size());
    }

    @Test
    void pendingListsEveryOpenPermissionUntilItIsResolved() {
        feed.permissionRequested("r1", "Run command", "ls");
        feed.permissionRequested("r2", "Write file", "a.txt");
        assertEquals(2, lastPending().getAsJsonArray("permissions").size());
        assertEquals("Run command",
            lastPending().getAsJsonArray("permissions").get(0).getAsJsonObject().get("tool").getAsString());

        feed.permissionResolved("r1");
        assertEquals(1, lastPending().getAsJsonArray("permissions").size());
        assertEquals("r2",
            lastPending().getAsJsonArray("permissions").get(0).getAsJsonObject().get("reqId").getAsString());
    }

    @Test
    void resolvingAnUnknownPermissionPublishesNothing() {
        feed.permissionResolved("nope");
        assertTrue(received.isEmpty());
    }

    @Test
    void aQuestionCarriesItsOptionsActionsAndDeadline() {
        feed.questionAsked("q1", "Proceed?", List.of(new WebChatFeed.Option("Yes", "yes please")),
            List.of(new WebChatFeed.Action("Force push", "git_push", "danger")), 5_000);
        JsonObject question = lastPending().getAsJsonObject("question");
        assertEquals("Proceed?", question.get("question").getAsString());
        assertEquals(5_000, question.get("deadline").getAsLong());
        JsonObject option = question.getAsJsonArray("options").get(0).getAsJsonObject();
        assertEquals("Yes", option.get("label").getAsString());
        assertEquals("yes please", option.get("text").getAsString());
        JsonObject action = question.getAsJsonArray("actions").get(0).getAsJsonObject();
        assertEquals("Force push", action.get("label").getAsString());
        assertEquals("git_push", action.get("tool").getAsString());
        assertEquals("danger", action.get("style").getAsString());
    }

    @Test
    void extendingAQuestionKeepsItsActions() {
        feed.questionAsked("q1", "Proceed?", List.of(),
            List.of(new WebChatFeed.Action("Push", "git_push", "default")), 5_000);
        feed.questionExtended("q1", 9_000);
        assertEquals(1, lastPending().getAsJsonObject("question").getAsJsonArray("actions").size());
    }

    @Test
    void aQueuedMessageIsPendingWithItsCaptionUntilItIsSentOrTakenBack() {
        feed.messageQueued("m1", "then run the tests", null);
        JsonObject queued = lastPending().getAsJsonArray("queued").get(0).getAsJsonObject();
        assertEquals("m1", queued.get("id").getAsString());
        assertEquals("then run the tests", queued.get("text").getAsString());
        assertFalse(queued.has("caption"));

        feed.queuedCaptionChanged("m1", "Sends in 5s");
        assertEquals("Sends in 5s",
            lastPending().getAsJsonArray("queued").get(0).getAsJsonObject().get("caption").getAsString());

        feed.queuedMessageRemoved("m1");
        assertEquals(0, lastPending().getAsJsonArray("queued").size());
    }

    @Test
    void aQueuedMessageIsRemovedByItsTextOnceWhenItIsSent() {
        feed.messageQueued("m1", "same", null);
        feed.messageQueued("m2", "same", null);
        feed.queuedMessageRemovedByText("same");
        JsonObject left = lastPending().getAsJsonArray("queued").get(0).getAsJsonObject();
        assertEquals(1, lastPending().getAsJsonArray("queued").size());
        assertEquals("m2", left.get("id").getAsString());
    }

    @Test
    void changesToQueuedMessagesThatAreNotThereOrDoNotChangeAnythingPublishNothing() {
        feed.messageQueued("m1", "x", "Sends in 5s");
        int before = received.size();
        feed.queuedCaptionChanged("m1", "Sends in 5s");
        feed.queuedCaptionChanged("nope", "Sends in 1s");
        feed.queuedMessageRemoved("nope");
        feed.queuedMessageRemovedByText("other");
        assertEquals(before, received.size());
    }

    @Test
    void extendingAQuestionMovesItsDeadline() {
        feed.questionAsked("q1", "Proceed?", List.of(), List.of(), 5_000);
        feed.questionExtended("q1", 9_000);
        assertEquals(9_000, lastPending().getAsJsonObject("question").get("deadline").getAsLong());
    }

    @Test
    void anAnswerToAnEarlierQuestionDoesNotCloseTheCurrentOne() {
        feed.questionAsked("q1", "First?", List.of(), List.of(), 5_000);
        feed.questionAsked("q2", "Second?", List.of(), List.of(), 5_000);
        int before = received.size();
        feed.questionResolved("q1");
        feed.questionExtended("q1", 9_000);
        assertEquals(before, received.size());
        assertEquals("q2", feed.snapshot().getAsJsonObject("pending")
            .getAsJsonObject("question").get("reqId").getAsString());
    }

    @Test
    void aResolvedQuestionIsNull() {
        feed.questionAsked("q1", "Proceed?", List.of(), List.of(), 5_000);
        feed.questionResolved("q1");
        assertTrue(lastPending().get("question").isJsonNull());
    }

    @Test
    void aQuestionPastItsDeadlineIsNoLongerPending() {
        feed.questionAsked("q1", "Proceed?", List.of(), List.of(), 5_000);
        now = 5_000;
        assertTrue(feed.snapshot().getAsJsonObject("pending").get("question").isJsonNull());
    }

    @Test
    void aQueuedNudgeIsPendingUntilItIsDeliveredOrCancelled() {
        feed.nudgeQueued("n1", "use the other file");
        assertEquals("use the other file",
            lastPending().getAsJsonArray("nudges").get(0).getAsJsonObject().get("text").getAsString());
        feed.nudgeDone("n1");
        assertEquals(0, lastPending().getAsJsonArray("nudges").size());
    }

    @Test
    void aNoticeCarriesItsLevel() {
        feed.notice("error", "Agent crashed");
        assertEquals(List.of(WebChatFeed.NOTICE_EVENT), types());
        assertEquals("error", data(0).get("level").getAsString());
        assertEquals("Agent crashed", data(0).get("message").getAsString());
    }

    @Test
    void aRemovalNamesTheEntry() {
        feed.entryRemoved("p1");
        assertEquals(List.of(WebChatFeed.REMOVE_EVENT), types());
        assertEquals("p1", data(0).get("id").getAsString());
    }

    @Test
    void theSnapshotIsEmptyWithoutAChatPanel() {
        JsonObject snapshot = feed.snapshot();
        assertEquals(0, snapshot.getAsJsonArray("entries").size());
        assertFalse(snapshot.get("truncated").getAsBoolean());
    }

    @Test
    void theSnapshotHoldsTheNewestEntriesAndSaysWhenOlderOnesAreLeftOut() {
        List<EntryData> entries = new ArrayList<>();
        for (int i = 0; i < WebChatFeed.SNAPSHOT_ENTRIES + 2; i++) entries.add(text("t" + i, "x"));
        feed.attach(() -> entries);

        JsonObject snapshot = feed.snapshot();
        assertEquals(WebChatFeed.SNAPSHOT_ENTRIES, snapshot.getAsJsonArray("entries").size());
        assertTrue(snapshot.get("truncated").getAsBoolean());
        assertEquals("t2", snapshot.getAsJsonArray("entries").get(0).getAsJsonObject().get("id").getAsString());
    }

    @Test
    void attachingAPanelTellsBrowsersToReload() {
        feed.attach(List::of);
        assertEquals(List.of(WebChatFeed.RESET_EVENT), types());
    }

    @Test
    void detachingThePanelDropsWhatWasWaitingForTheUser() {
        feed.permissionRequested("r1", "Run command", "ls");
        feed.questionAsked("q1", "Proceed?", List.of(), List.of(), 5_000);
        feed.nudgeQueued("n1", "x");
        feed.messageQueued("m1", "y", null);
        feed.attach(null);

        JsonObject pending = feed.snapshot().getAsJsonObject("pending");
        assertEquals(0, pending.getAsJsonArray("permissions").size());
        assertEquals(0, pending.getAsJsonArray("nudges").size());
        assertEquals(0, pending.getAsJsonArray("queued").size());
        assertTrue(pending.get("question").isJsonNull());
    }
}
