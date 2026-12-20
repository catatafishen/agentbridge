package com.github.catatafishen.agentbridge.client;

import org.jetbrains.annotations.Nullable;

import java.time.Instant;

/**
 * Thrown when a prompt request fails.
 */
public class ClientPromptException extends Exception {
    private final boolean recoverable;
    private final Instant retryAt;

    public ClientPromptException(String message) {
        this(message, null, false);
    }

    public ClientPromptException(String message, Throwable cause) {
        this(message, cause, false);
    }

    public ClientPromptException(String message, Throwable cause, boolean recoverable) {
        this(message, cause, recoverable, null);
    }

    public ClientPromptException(String message, Throwable cause, boolean recoverable, @Nullable Instant retryAt) {
        super(message, cause);
        this.recoverable = recoverable;
        this.retryAt = retryAt;
    }

    /**
     * Whether the agent's session is still usable, so the next prompt can continue the conversation in it.
     */
    public boolean isRecoverable() {
        return recoverable;
    }

    /**
     * When the agent said it accepts prompts again, for a prompt refused by a rate or usage limit.
     */
    public @Nullable Instant getRetryAt() {
        return retryAt;
    }
}
