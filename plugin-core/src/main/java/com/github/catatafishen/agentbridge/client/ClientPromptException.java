package com.github.catatafishen.agentbridge.client;

/**
 * Thrown when a prompt request fails.
 */
public class ClientPromptException extends Exception {
    private final boolean recoverable;

    public ClientPromptException(String message) {
        this(message, null, false);
    }

    public ClientPromptException(String message, Throwable cause) {
        this(message, cause, false);
    }

    public ClientPromptException(String message, Throwable cause, boolean recoverable) {
        super(message, cause);
        this.recoverable = recoverable;
    }

    /**
     * Whether the agent's session is still usable, so the next prompt can continue the conversation in it.
     */
    public boolean isRecoverable() {
        return recoverable;
    }
}
