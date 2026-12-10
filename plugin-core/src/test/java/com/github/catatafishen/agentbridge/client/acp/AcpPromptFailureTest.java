package com.github.catatafishen.agentbridge.client.acp;

import com.github.catatafishen.agentbridge.client.acp.transport.JsonRpcException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AcpPromptFailureTest {

    @Test
    void anErrorAnswerFromTheAgentKeepsTheSession() {
        var busy = new JsonRpcException(-32603, "Internal error: Session already has an active ACP prompt: ses_1");

        assertTrue(AcpPromptFailure.keepsSession(new ExecutionException(busy)));
    }

    @Test
    void aTimedOutTurnKeepsTheSession() {
        assertTrue(AcpPromptFailure.keepsSession(new TimeoutException("Agent inactive for 300s")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "Session not found: ses_1", "Unknown session: ses_1", "session ses_1 does not exist", "No such session",
        "Session expired", "Invalid sessionId: ses_1"})
    void anAgentThatNoLongerHasTheSessionLosesIt(String error) {
        var gone = new JsonRpcException(-32602, error);

        assertFalse(AcpPromptFailure.keepsSession(new ExecutionException(gone)));
    }

    @Test
    void anErrorThatOnlyMentionsSomethingElseNotFoundKeepsTheSession() {
        var noModel = new JsonRpcException(-32603, "Model not found: gpt-9");

        assertTrue(AcpPromptFailure.keepsSession(new ExecutionException(noModel)));
    }

    @Test
    void aProcessThatExitedLosesTheSession() {
        var exited = new IOException("Agent process exited unexpectedly (exit code 1)");

        assertFalse(AcpPromptFailure.keepsSession(new ExecutionException(exited)));
    }

    @Test
    void anUnknownFailureLosesTheSession() {
        assertFalse(AcpPromptFailure.keepsSession(new IllegalStateException("Connection lost")));
    }
}
