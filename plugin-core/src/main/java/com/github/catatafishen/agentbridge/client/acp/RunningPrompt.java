package com.github.catatafishen.agentbridge.client.acp;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The last {@code session/prompt} request sent to the agent. After a {@code session/cancel} the agent ends the turn
 * only when it answers that request with {@code cancelled}; until then it may reject another prompt in that session.
 */
final class RunningPrompt {

    private record Request(@Nullable String sessionId, @NotNull CompletableFuture<?> answer) {
    }

    private final AtomicReference<Request> last = new AtomicReference<>();

    void started(@Nullable String sessionId, @NotNull CompletableFuture<?> answer) {
        last.set(new Request(sessionId, answer));
    }

    /**
     * Waits until the agent has answered the last prompt sent to {@code sessionId}, or for at most {@code timeout}.
     *
     * @return false when the agent has still not answered
     */
    boolean awaitEnd(@Nullable String sessionId, @NotNull Duration timeout) throws InterruptedException {
        Request previous = last.get();
        if (previous == null || previous.answer().isDone() || !Objects.equals(previous.sessionId(), sessionId)) {
            return true;
        }
        try {
            previous.answer().get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            // The previous turn failed; it has ended all the same.
        } catch (TimeoutException e) {
            return false;
        }
        return true;
    }
}
