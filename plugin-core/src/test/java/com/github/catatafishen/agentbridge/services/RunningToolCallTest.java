package com.github.catatafishen.agentbridge.services;

import com.github.catatafishen.agentbridge.psi.ToolResult;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link RunningToolCall} and for finding one through {@link ToolCallTracker}.
 */
class RunningToolCallTest {

    private static final String TOOL = "run_command";

    private final RunningToolCall call = new RunningToolCall();
    private final ToolCallTracker tracker = new ToolCallTracker();

    private static JsonObject args() {
        JsonObject args = new JsonObject();
        args.addProperty("command", "make");
        return args;
    }

    private ToolCallRecord acpRegister(JsonObject args) {
        return tracker.acpRegister("acp-1", null, TOOL, args, null, ToolCallRecord.RoutingType.REGULAR, null);
    }

    @Test
    void cancelAnswersTheAgentAndInterruptsTheWorker() {
        call.attachWorker(Thread.currentThread());

        assertTrue(call.cancelByUser("Wrong module, build only plugin-core"));

        assertTrue(call.detachWorker(), "the worker must have been interrupted");
        ToolResult result = call.future().join();
        assertTrue(result.isError());
        assertEquals("Wrong module, build only plugin-core", result.contentOrEmpty());
    }

    @Test
    void blankMessageFallsBackToTheDefault() {
        call.cancelByUser("  ");

        String message = call.future().join().contentOrEmpty();
        assertTrue(message.matches("User cancelled after \\d+s"), message);
    }

    @Test
    void cancelAfterCompletionKeepsTheResultAndDoesNotInterrupt() {
        ToolResult finished = ToolResult.error("done");
        call.attachWorker(Thread.currentThread());
        call.future().complete(finished);

        assertFalse(call.cancelByUser("stop"));

        assertFalse(call.detachWorker());
        assertSame(finished, call.future().join());
    }

    @Test
    void detachedWorkerIsNotInterrupted() {
        call.attachWorker(Thread.currentThread());
        call.detachWorker();

        call.cancelByUser("stop");

        assertFalse(Thread.interrupted());
        assertNull(call.worker());
    }

    @Test
    void trackerFindsTheRunningCallOfAChip() {
        String chipId = acpRegister(args()).getRecordId();
        assertNull(tracker.findRunningCall(chipId), "not started yet");

        tracker.mcpRegister(TOOL, args(), null, null, call);

        assertSame(call, tracker.findRunningCall(chipId));
    }

    @Test
    void trackerKeepsTheRunningCallWhenArgumentsArriveLate() {
        String chipId = acpRegister(null).getRecordId();
        tracker.mcpRegister(TOOL, args(), null, null, call);

        tracker.acpProvideArgs("acp-1", args());

        assertSame(call, tracker.findRunningCall(chipId));
    }

    @Test
    void trackerDoesNotOfferFinishedOrCancelledCalls() {
        String finishedId = tracker.mcpRegister(TOOL, args(), null, null, call).getRecordId();
        tracker.mcpComplete(finishedId, "ok", true);
        assertNull(tracker.findRunningCall(finishedId));

        RunningToolCall cancelled = new RunningToolCall();
        String cancelledId = tracker.mcpRegister(TOOL, args(), null, null, cancelled).getRecordId();
        assertEquals(cancelled, tracker.findRunningCall(cancelledId));
        cancelled.cancelByUser("stop");
        assertNull(tracker.findRunningCall(cancelledId));
    }
}
