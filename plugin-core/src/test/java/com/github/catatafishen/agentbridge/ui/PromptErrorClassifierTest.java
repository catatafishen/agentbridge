package com.github.catatafishen.agentbridge.ui;

import com.github.catatafishen.agentbridge.client.ClientException;
import com.github.catatafishen.agentbridge.client.ClientPromptException;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.ExecutionException;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PromptErrorClassifierTest {

    // Helper: an isAuthenticationError predicate that never matches
    private static final Function<String, Boolean> NO_AUTH = msg -> false;

    // Helper: an isAuthenticationError predicate that matches messages containing "auth"
    private static final Function<String, Boolean> AUTH_CONTAINS = msg -> msg.contains("auth");

    private PromptErrorClassifier.Classification classify(
        Exception exception,
        boolean turnHadContent,
        Function<String, Boolean> isAuthError,
        boolean isClientHealthy) {
        return PromptErrorClassifier.INSTANCE.classify(exception, turnHadContent, isAuthError::apply, isClientHealthy);
    }

    // ── classify: InterruptedException ──────────────────────────────────

    @Test
    void classify_interruptedException_isCancelled() {
        var result = classify(new InterruptedException("interrupted"), false, NO_AUTH, true);
        assertTrue(result.isCancelled());
    }

    @Test
    void classify_interruptedException_displayMessageIsCancelled() {
        var result = classify(new InterruptedException("interrupted"), false, NO_AUTH, true);
        assertEquals("Request cancelled", result.getDisplayMessage());
    }

    @Test
    void classify_interruptedException_shouldNotRestorePromptWhenNoContent() {
        var result = classify(new InterruptedException("interrupted"), false, NO_AUTH, true);
        // cancelled → shouldRestorePrompt = !turnHadContent && !isCancelled = false
        assertFalse(result.getShouldRestorePrompt());
    }

    @Test
    void classify_interruptedException_isRecoverable() {
        var result = classify(new InterruptedException("interrupted"), false, NO_AUTH, true);
        assertTrue(result.isRecoverable());
    }

    // ── classify: InterruptedException as cause ─────────────────────────

    @Test
    void classify_interruptedExceptionAsCause_isCancelled() {
        var wrapper = new RuntimeException("wrapper", new InterruptedException("interrupted"));
        var result = classify(wrapper, false, NO_AUTH, true);
        assertTrue(result.isCancelled());
    }

    @Test
    void classify_interruptedExceptionAsCause_displayMessageIsCancelled() {
        var wrapper = new RuntimeException("wrapper", new InterruptedException("interrupted"));
        var result = classify(wrapper, false, NO_AUTH, true);
        assertEquals("Request cancelled", result.getDisplayMessage());
    }

    // ── classify: ClientException recoverable ────────────────────────────

    @Test
    void classify_recoverableAgentException_isRecoverable() {
        var ex = new ClientException("timeout", null, true);
        var result = classify(ex, false, NO_AUTH, true);
        assertTrue(result.isRecoverable());
    }

    @Test
    void classify_recoverableAgentException_shouldRestorePromptWhenNoContent() {
        var ex = new ClientException("timeout", null, true);
        var result = classify(ex, false, NO_AUTH, true);
        assertTrue(result.getShouldRestorePrompt());
    }

    @Test
    void classify_recoverableAgentException_notCancelled() {
        var ex = new ClientException("timeout", null, true);
        var result = classify(ex, false, NO_AUTH, true);
        assertFalse(result.isCancelled());
    }

    @Test
    void classify_recoverableAgentException_prefixesMessageWithAcpError() {
        var ex = new ClientException("timeout", null, true);
        var result = classify(ex, false, NO_AUTH, true);
        assertEquals("ACP error: timeout", result.getDisplayMessage());
    }

    // ── classify: ClientException non-recoverable ────────────────────────

    @Test
    void classify_nonRecoverableAgentException_isNotRecoverable() {
        var ex = new ClientException("fatal error", null, false);
        var result = classify(ex, false, NO_AUTH, true);
        assertFalse(result.isRecoverable());
    }

    @Test
    void classify_nonRecoverableAgentException_shouldRestorePromptWhenNoContent() {
        var ex = new ClientException("fatal error", null, false);
        var result = classify(ex, false, NO_AUTH, true);
        assertTrue(result.getShouldRestorePrompt());
    }

    // ── classify: ClientPromptException ──────────────────────────────────

    @Test
    void aPromptFailureThatKeepsTheSessionIsRecoverable() {
        var ex = new ClientPromptException("Prompt failed: session busy", null, true);
        assertTrue(classify(ex, false, NO_AUTH, true).isRecoverable());
    }

    @Test
    void aPromptFailureThatLosesTheSessionIsNotRecoverable() {
        var ex = new ClientPromptException("Prompt failed: Agent process exited unexpectedly", null, false);
        assertFalse(classify(ex, false, NO_AUTH, false).isRecoverable());
    }

    @Test
    void aPromptFailureWithoutAFlagIsNotRecoverable() {
        assertFalse(classify(new ClientPromptException("Prompt failed"), false, NO_AUTH, true).isRecoverable());
    }

    // ── classify: ClientException with auth error ────────────────────────

    @Test
    void classify_agentExceptionWithAuthError_isAuthError() {
        var ex = new ClientException("auth token expired", null, true);
        var result = classify(ex, false, AUTH_CONTAINS, true);
        assertTrue(result.isAuthError());
    }

    @Test
    void classify_agentExceptionWithAuthError_displayMessageContainsAuthMessage() {
        var ex = new ClientException("auth token expired", null, true);
        var result = classify(ex, false, AUTH_CONTAINS, true);
        // The message is set to the cause message that matched the auth check.
        // Since the exception itself matches, msg = causeMsg = "auth token expired"
        // Then the ClientException prefix logic: since it doesn't start with "(" → "ACP error: auth token expired"
        assertEquals("ACP error: auth token expired", result.getDisplayMessage());
    }

    // ── classify: nested auth error in cause chain ──────────────────────

    @Test
    void classify_nestedAuthErrorInCauseChain_isAuthError() {
        var innerCause = new RuntimeException("auth session invalid");
        var wrapper = new RuntimeException("something failed", innerCause);
        var result = classify(wrapper, false, AUTH_CONTAINS, true);
        assertTrue(result.isAuthError());
    }

    @Test
    void classify_nestedAuthErrorInCauseChain_displaysAuthMessage() {
        var innerCause = new RuntimeException("auth session invalid");
        var wrapper = new RuntimeException("something failed", innerCause);
        var result = classify(wrapper, false, AUTH_CONTAINS, true);
        assertEquals("auth session invalid", result.getDisplayMessage());
    }

    // ── classify: regular exception with clientHealthy=true ─────────────

    @Test
    void classify_regularExceptionClientHealthy_shouldRestorePromptWhenNoContent() {
        var ex = new RuntimeException("something went wrong");
        var result = classify(ex, false, NO_AUTH, true);
        assertTrue(result.getShouldRestorePrompt());
    }

    @Test
    void classify_regularExceptionClientHealthy_notCancelled() {
        var ex = new RuntimeException("something went wrong");
        var result = classify(ex, false, NO_AUTH, true);
        assertFalse(result.isCancelled());
    }

    @Test
    void classify_regularExceptionClientHealthy_displayMessageIsExceptionMessage() {
        var ex = new RuntimeException("something went wrong");
        var result = classify(ex, false, NO_AUTH, true);
        assertEquals("something went wrong", result.getDisplayMessage());
    }

    // ── classify: regular exception with clientHealthy=false ────────────

    @Test
    void classify_regularExceptionClientNotHealthy_notCancelled() {
        var ex = new RuntimeException("connection timeout");
        var result = classify(ex, false, NO_AUTH, false);
        assertFalse(result.isCancelled());
    }

    @Test
    void classify_regularExceptionClientNotHealthy_displaysExceptionMessage() {
        var ex = new RuntimeException("connection timeout");
        var result = classify(ex, false, NO_AUTH, false);
        assertEquals("connection timeout", result.getDisplayMessage());
    }

    // ── classify: turnHadContent=true ───────────────────────────────────

    @Test
    void classify_turnHadContent_shouldNotRestorePrompt() {
        var ex = new RuntimeException("error after content");
        var result = classify(ex, true, NO_AUTH, true);
        assertFalse(result.getShouldRestorePrompt());
    }

    @Test
    void classify_cancelledWithTurnHadContent_shouldNotRestorePrompt() {
        var ex = new InterruptedException("cancelled");
        var result = classify(ex, true, NO_AUTH, true);
        // shouldRestorePrompt = !turnHadContent && !isCancelled → false
        assertFalse(result.getShouldRestorePrompt());
    }

    // ── classify: null message exception ────────────────────────────────

    @Test
    void classify_exceptionWithNullMessage_displaysUnknownError() {
        var ex = new RuntimeException((String) null);
        var result = classify(ex, false, NO_AUTH, true);
        assertEquals("Unknown error", result.getDisplayMessage());
    }

    // ── classify: ClientException message starting with "(" ──────────────

    @Test
    void classify_agentExceptionMessageStartingWithParen_noPrefixAdded() {
        var ex = new ClientException("(error code 42)", null, false);
        var result = classify(ex, false, NO_AUTH, true);
        assertEquals("(error code 42)", result.getDisplayMessage());
    }

    // ── classify: process crash with recovery ───────────────────────────

    @Test
    void classify_processExitedUnexpectedly_clientHealthy_isProcessCrashWithRecovery() {
        var ex = new RuntimeException("process exited unexpectedly");
        var result = classify(ex, false, NO_AUTH, true);
        assertTrue(result.isProcessCrashWithRecovery());
    }

    @Test
    void classify_processExitedUnexpectedly_clientNotHealthy_notProcessCrashWithRecovery() {
        var ex = new RuntimeException("process exited unexpectedly");
        var result = classify(ex, false, NO_AUTH, false);
        assertFalse(result.isProcessCrashWithRecovery());
    }

    @Test
    void classify_processExitedUnexpectedlyInCauseChain_clientHealthy_isProcessCrashWithRecovery() {
        var inner = new RuntimeException("process exited unexpectedly");
        var wrapper = new RuntimeException("wrapper", inner);
        var result = classify(wrapper, false, NO_AUTH, true);
        assertTrue(result.isProcessCrashWithRecovery());
    }

    @Test
    void classify_processExitedUnexpectedlyCaseInsensitive_isProcessCrashWithRecovery() {
        var ex = new RuntimeException("Process Exited Unexpectedly");
        var result = classify(ex, false, NO_AUTH, true);
        assertTrue(result.isProcessCrashWithRecovery());
    }

    @Test
    void classify_cancelled_processExitedUnexpectedly_notProcessCrash() {
        // When cancelled (cause is InterruptedException), isProcessCrashWithRecovery is always false
        var wrapper = new RuntimeException("process exited unexpectedly", new InterruptedException());
        var result = classify(wrapper, false, NO_AUTH, true);
        // cause is InterruptedException → isCancelled = true → isProcessCrashWithRecovery = false
        assertFalse(result.isProcessCrashWithRecovery());
    }

    @Test
    void classify_normalException_notProcessCrashWithRecovery() {
        var ex = new RuntimeException("normal error");
        var result = classify(ex, false, NO_AUTH, true);
        assertFalse(result.isProcessCrashWithRecovery());
    }

    // ── classify: default ClientException constructor (recoverable) ──────

    @Test
    void classify_defaultAgentExceptionConstructor_isRecoverable() {
        var ex = new ClientException("default");
        var result = classify(ex, false, NO_AUTH, true);
        assertTrue(result.isRecoverable());
    }

    // ── classify: ClientException with full constructor ──────────────────

    @Test
    void classify_agentExceptionWithErrorCodeAndData_prefixesMessage() {
        var ex = new ClientException("rate limited", null, true, 429, "{\"retry_after\":30}");
        var result = classify(ex, false, NO_AUTH, true);
        assertEquals("ACP error: rate limited", result.getDisplayMessage());
    }

    // ── classify: ES module Node.js error ───────────────────────────────

    @Test
    void classify_esModuleErrorInMessage_returnsActionableMessage() {
        var ex = new IOException(
            "Agent process exited unexpectedly: (node:2) Warning: To load an ES module, " +
                "set \"type\": \"module\" in the package.json or use the .mjs extension.");
        var result = classify(ex, false, NO_AUTH, true);
        assertTrue(result.getDisplayMessage().contains("package.json"),
            "Expected message to mention package.json, got: " + result.getDisplayMessage());
        assertTrue(result.getDisplayMessage().contains("reinstalling the CLI"),
            "Expected actionable reinstall message, got: " + result.getDisplayMessage());
    }

    @Test
    void classify_esModuleErrorInCauseChain_returnsActionableMessage() {
        var nodeEx = new IOException(
            "To load an ES module, set \"type\": \"module\" in the package.json");
        var wrapper = new RuntimeException("Agent process exited unexpectedly: ...", nodeEx);
        var result = classify(wrapper, false, NO_AUTH, true);
        assertTrue(result.getDisplayMessage().contains("package.json"),
            "Expected message to mention package.json, got: " + result.getDisplayMessage());
        assertTrue(result.getDisplayMessage().contains("reinstalling the CLI"),
            "Expected actionable reinstall message, got: " + result.getDisplayMessage());
    }

    @Test
    void classify_unrelatedProcessCrash_doesNotTriggerEsModuleMessage() {
        var ex = new IOException("Agent process exited unexpectedly: signal 9");
        var result = classify(ex, false, NO_AUTH, true);
        assertFalse(result.getDisplayMessage().contains("package.json"),
            "ES module message should not appear for unrelated crash");
    }

    // ── isCLINotFoundError ──────────────────────────────────────────────

    @Test
    void isCLINotFoundError_nonRecoverableAgentException_returnsTrue() {
        var ex = new ClientException("CLI not found", null, false);
        assertTrue(PromptErrorClassifier.INSTANCE.isCLINotFoundError(ex));
    }

    @Test
    void isCLINotFoundError_recoverableAgentException_returnsFalse() {
        var ex = new ClientException("not found");
        // Default constructor is recoverable
        assertFalse(PromptErrorClassifier.INSTANCE.isCLINotFoundError(ex));
    }

    @Test
    void isCLINotFoundError_wrappedNonRecoverableAgentExceptionInCauseChain_returnsTrue() {
        var agentEx = new ClientException("not found", null, false);
        var wrapper = new RuntimeException("wrapper", agentEx);
        assertTrue(PromptErrorClassifier.INSTANCE.isCLINotFoundError(wrapper));
    }

    @Test
    void isCLINotFoundError_regularException_returnsFalse() {
        var ex = new RuntimeException("not found");
        assertFalse(PromptErrorClassifier.INSTANCE.isCLINotFoundError(ex));
    }

    @Test
    void isCLINotFoundError_nullCauseChain_returnsFalse() {
        var ex = new RuntimeException("error");
        assertFalse(PromptErrorClassifier.INSTANCE.isCLINotFoundError(ex));
    }

    @Test
    void isCLINotFoundError_deeplyNestedNonRecoverableAgentException_returnsTrue() {
        var agentEx = new ClientException("binary missing", null, false);
        var mid = new RuntimeException("mid", agentEx);
        var outer = new RuntimeException("outer", mid);
        assertTrue(PromptErrorClassifier.INSTANCE.isCLINotFoundError(outer));
    }

    @Test
    void isCLINotFoundError_deeplyNestedRecoverableAgentException_returnsFalse() {
        var agentEx = new ClientException("timeout", null, true);
        var mid = new RuntimeException("mid", agentEx);
        var outer = new RuntimeException("outer", mid);
        assertFalse(PromptErrorClassifier.INSTANCE.isCLINotFoundError(outer));
    }

    // ── Classification data class accessors ─────────────────────────────

    @Test
    void classification_allFieldsAccessible() {
        var result = classify(new RuntimeException("test"), false, NO_AUTH, true);
        assertNotNull(result.getDisplayMessage());
        // Boolean accessors should work
        assertFalse(result.isCancelled());
        assertFalse(result.isAuthError());
        assertFalse(result.isProcessCrashWithRecovery());
    }

    @Test
    void classification_equalsAndHashCode() {
        var result1 = classify(new RuntimeException("test"), false, NO_AUTH, true);
        var result2 = classify(new RuntimeException("test"), false, NO_AUTH, true);
        assertEquals(result1, result2);
        assertEquals(result1.hashCode(), result2.hashCode());
    }

    @Test
    void classification_toString_containsFieldValues() {
        var result = classify(new RuntimeException("test"), false, NO_AUTH, true);
        String str = result.toString();
        assertTrue(str.contains("isCancelled"));
        assertTrue(str.contains("displayMessage"));
    }

    // ── rateLimitResetAt ────────────────────────────────────────────────

    private static final Instant NOW = Instant.parse("2026-12-20T14:00:00Z");

    private PromptErrorClassifier.Classification classifyAt(Exception exception) {
        return PromptErrorClassifier.INSTANCE.classify(exception, false, NO_AUTH::apply, true, NOW);
    }

    @Test
    void retryTimeFromTheClientPlusTheSafetyMarginIsTheResetTime() {
        Instant retryAt = NOW.plusSeconds(3600);
        var result = classifyAt(new ClientPromptException("Prompt failed for OpenCode: limit", null, true, retryAt));
        assertEquals(retryAt.plus(RateLimitResetParser.INSTANCE.getSAFETY_MARGIN()), result.getRateLimitResetAt());
    }

    @Test
    void retryTimeIsFoundInTheCauseChain() {
        Instant retryAt = NOW.plusSeconds(60);
        var wrapped = new ExecutionException(new ClientPromptException("limit", null, true, retryAt));
        assertEquals(retryAt.plus(RateLimitResetParser.INSTANCE.getSAFETY_MARGIN()), classifyAt(wrapped).getRateLimitResetAt());
    }

    @Test
    void retryTimeFromTheClientWinsOverAResetTimeInTheMessage() {
        Instant retryAt = NOW.plusSeconds(600);
        var e = new ClientPromptException("You've hit your limit · resets 6:20pm (UTC)", null, true, retryAt);
        assertEquals(retryAt.plus(RateLimitResetParser.INSTANCE.getSAFETY_MARGIN()), classifyAt(e).getRateLimitResetAt());
    }

    @Test
    void withoutARetryTimeTheResetTimeInTheMessageIsUsed() {
        var e = new ClientPromptException("You've hit your 5-hour limit · resets 6:20pm (UTC)");
        Instant expected = NOW.atZone(ZoneOffset.UTC).withHour(18).withMinute(20).toInstant()
            .plus(RateLimitResetParser.INSTANCE.getSAFETY_MARGIN());
        assertEquals(expected, classifyAt(e).getRateLimitResetAt());
    }

    @Test
    void anErrorWithNeitherHasNoResetTime() {
        assertNull(classifyAt(new ClientPromptException("Prompt failed for OpenCode: boom")).getRateLimitResetAt());
    }

    @Test
    void aCancelledPromptHasNoResetTime() {
        var cancelled = new ClientPromptException("cancelled", new InterruptedException(), true, NOW.plusSeconds(60));
        assertNull(classifyAt(cancelled).getRateLimitResetAt());
    }
}
