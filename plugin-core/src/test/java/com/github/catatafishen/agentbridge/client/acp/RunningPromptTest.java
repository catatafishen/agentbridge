package com.github.catatafishen.agentbridge.client.acp;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RunningPromptTest {

    private static final Duration LONG = Duration.ofSeconds(10);
    private static final Duration SHORT = Duration.ofMillis(50);

    private final RunningPrompt running = new RunningPrompt();

    @Test
    void theFirstPromptDoesNotWait() throws InterruptedException {
        assertTrue(running.awaitEnd("s1", SHORT));
    }

    @Test
    void aPromptAfterAnsweredOneDoesNotWait() throws InterruptedException {
        running.started("s1", CompletableFuture.completedFuture("end_turn"));

        assertTrue(running.awaitEnd("s1", SHORT));
    }

    @Test
    void aPromptWaitsUntilTheStoppedTurnIsAnswered() throws InterruptedException {
        CompletableFuture<String> stopped = new CompletableFuture<>();
        running.started("s1", stopped);
        CompletableFuture.delayedExecutor(100, TimeUnit.MILLISECONDS).execute(() -> stopped.complete("cancelled"));

        assertTrue(running.awaitEnd("s1", LONG));
        assertTrue(stopped.isDone());
    }

    @Test
    void aStoppedTurnThatFailsHasEnded() throws InterruptedException {
        running.started("s1", CompletableFuture.failedFuture(new IllegalStateException("agent error")));

        assertTrue(running.awaitEnd("s1", SHORT));
    }

    @Test
    void anAgentThatNeverAnswersIsWaitedForOnlyUntilTheTimeout() throws InterruptedException {
        running.started("s1", new CompletableFuture<>());

        assertFalse(running.awaitEnd("s1", SHORT));
    }

    @Test
    void aPromptInAnotherSessionDoesNotWait() throws InterruptedException {
        running.started("s1", new CompletableFuture<>());

        assertTrue(running.awaitEnd("s2", SHORT));
    }
}
