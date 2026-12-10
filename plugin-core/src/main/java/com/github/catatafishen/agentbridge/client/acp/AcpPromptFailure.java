package com.github.catatafishen.agentbridge.client.acp;

import com.github.catatafishen.agentbridge.client.acp.transport.JsonRpcException;
import org.jetbrains.annotations.NotNull;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeoutException;

/**
 * Whether the agent's session is still usable after a {@code session/prompt} failed.
 */
public final class AcpPromptFailure {

    /** How agents word an error about a session they no longer have, next to the word "session". */
    private static final List<String> SESSION_GONE =
        List.of("not found", "unknown", "does not exist", "no such", "expired", "invalid");

    private AcpPromptFailure() {
    }

    /**
     * True when the agent answered the prompt with an error (busy, rate limit, provider error) or the turn timed
     * out: the session is still there. False when the agent says the session does not exist, or no answer came
     * because the process or the connection failed.
     */
    public static boolean keepsSession(@NotNull Throwable failure) {
        boolean sessionAlive = false;
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (isSessionNotFound(t.getMessage())) return false;
            if (t instanceof JsonRpcException || t instanceof TimeoutException) sessionAlive = true;
        }
        return sessionAlive;
    }

    private static boolean isSessionNotFound(String message) {
        if (message == null) return false;
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("session") && SESSION_GONE.stream().anyMatch(lower::contains);
    }
}
