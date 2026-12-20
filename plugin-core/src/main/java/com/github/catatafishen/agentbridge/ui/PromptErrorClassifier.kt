package com.github.catatafishen.agentbridge.ui

import com.github.catatafishen.agentbridge.client.ClientException
import com.github.catatafishen.agentbridge.client.ClientPromptException
import java.time.Instant

/**
 * Pure error classification for prompt errors.
 * Extracted from [PromptOrchestrator] to enable unit testing without UI dependencies.
 */
object PromptErrorClassifier {

    /**
     * Classification result for a prompt error — all decisions are captured as data,
     * so the UI layer can act on them without re-analyzing the exception.
     */
    data class Classification(
        val isCancelled: Boolean,
        val isAuthError: Boolean,
        val isRecoverable: Boolean,
        val isProcessCrashWithRecovery: Boolean,
        val shouldRestorePrompt: Boolean,
        val displayMessage: String,
        /** When a prompt refused by a rate or usage limit can be sent again, or null when not known. */
        val rateLimitResetAt: Instant? = null,
    )

    @JvmOverloads
    fun classify(
        exception: Exception,
        turnHadContent: Boolean,
        isAuthenticationError: (String) -> Boolean,
        isClientHealthy: Boolean,
        now: Instant = Instant.now(),
    ): Classification {
        val isCancelled = exception is InterruptedException
            || exception.cause is InterruptedException

        val authErrorMessage = findAuthErrorMessage(exception, isAuthenticationError)
        val isAuthError = authErrorMessage != null
        var msg = authErrorMessage
            ?: if (isCancelled) "Request cancelled" else exception.message ?: "Unknown error"

        // For ACP errors, ensure the message is descriptive
        if (exception is ClientException && !msg.startsWith("(")) {
            msg = "ACP error: $msg"
        }

        // Detect Node.js ES module error anywhere in the cause chain.
        // The raw node warning ("To load an ES module, set 'type': 'module'...") is cryptic;
        // it usually means package.json is missing from the CLI install directory
        // (e.g., after a sandboxed run or broken install) — not necessarily an old Node.js.
        if (!isAuthError && !isCancelled && causeChainMentions(exception, "To load an ES module")) {
            msg = "The agent CLI failed to start as an ES module — this usually means " +
                "package.json is missing from the CLI install directory " +
                "(e.g., after a sandboxed run or broken install). " +
                "Try reinstalling the CLI. " +
                "If you are using an older Node.js version, upgrading Node.js may also help."
        }

        // Agent process crashed but already recovered — preserve session
        val isProcessCrashWithRecovery = !isCancelled
            && causeChainMentions(exception, "process exited unexpectedly")
            && isClientHealthy

        return Classification(
            isCancelled = isCancelled,
            isAuthError = isAuthError,
            isRecoverable = isCancelled || isRecoverableClientError(exception),
            isProcessCrashWithRecovery = isProcessCrashWithRecovery,
            shouldRestorePrompt = !turnHadContent && !isCancelled,
            displayMessage = msg,
            rateLimitResetAt = if (isCancelled) null else rateLimitResetAt(exception, msg, now),
        )
    }

    /**
     * The retry time the client read from the agent's error, else a reset time named in the message (Claude CLI's
     * "resets 6:20pm (Europe/Helsinki)"). Either way with [RateLimitResetParser.SAFETY_MARGIN] added.
     */
    private fun rateLimitResetAt(exception: Exception, message: String, now: Instant): Instant? {
        val retryAt = causeChain(exception).filterIsInstance<ClientPromptException>().firstNotNullOfOrNull { it.retryAt }
        return retryAt?.plus(RateLimitResetParser.SAFETY_MARGIN) ?: RateLimitResetParser.parse(message, now)
    }

    /** The message of the first exception in the cause chain that is an authentication error, or null. */
    private fun findAuthErrorMessage(exception: Exception, isAuthenticationError: (String) -> Boolean): String? =
        causeChain(exception).map { it.message ?: "" }.firstOrNull(isAuthenticationError)

    /** Whether any exception in the cause chain has a message containing [text], ignoring case. */
    private fun causeChainMentions(exception: Exception, text: String): Boolean =
        causeChain(exception).any { it.message?.contains(text, ignoreCase = true) == true }

    private fun causeChain(exception: Exception): Sequence<Throwable> =
        generateSequence(exception as Throwable) { it.cause }

    /** Whether the client says the agent session survives this error. */
    private fun isRecoverableClientError(exception: Exception): Boolean =
        (exception is ClientException && exception.isRecoverable)
            || (exception is ClientPromptException && exception.isRecoverable)

    /**
     * Returns true if the exception cause chain contains a non-recoverable [ClientException],
     * indicating the agent CLI binary was not found.
     */
    fun isCLINotFoundError(e: Exception): Boolean {
        var cause: Throwable? = e
        while (cause != null) {
            if (cause is ClientException && !cause.isRecoverable) return true
            cause = cause.cause
        }
        return false
    }
}
