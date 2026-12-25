package com.github.catatafishen.agentbridge.services;

import com.github.catatafishen.agentbridge.services.McpPauseService.PauseCause;
import com.github.catatafishen.agentbridge.services.McpPauseService.PauseState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class McpPauseServiceTest {

    private McpPauseService service;

    @BeforeEach
    void setUp() {
        service = new McpPauseService();
    }

    @AfterEach
    void tearDown() {
        // Ensure no lingering pause state
        service.resume("test");
    }

    @Nested
    class InitialState {
        @Test
        void notPausedByDefault() {
            assertFalse(service.isPaused());
        }

        @Test
        void stateIsRunningByDefault() {
            assertEquals(PauseState.RUNNING, service.getPauseState());
        }
    }

    @Nested
    class SetPaused {
        @Test
        void requestingPauseSetsIsPaused() {
            service.pause(PauseCause.BUTTON);
            assertTrue(service.isPaused());
        }

        @Test
        void requestingPauseTransitionsToPending() {
            service.pause(PauseCause.BUTTON);
            assertEquals(PauseState.PENDING, service.getPauseState());
        }

        @Test
        void resumingClearsPause() {
            service.pause(PauseCause.BUTTON);
            service.resume("test");
            assertFalse(service.isPaused());
            assertEquals(PauseState.RUNNING, service.getPauseState());
        }
    }

    @Nested
    class AwaitResumeIfPaused {
        @Test
        void returnsImmediatelyWhenNotPaused() {
            // Should not block
            service.awaitResumeIfPaused("read_file");
            assertEquals(PauseState.RUNNING, service.getPauseState());
        }

        @Test
        void blocksUntilResumed() throws Exception {
            service.pause(PauseCause.BUTTON);

            var latch = new CountDownLatch(1);
            var pausedLatch = new CountDownLatch(1);

            // Use listener to detect PAUSED state deterministically (no sleep needed)
            service.addListener(state -> {
                if (state == PauseState.PAUSED) pausedLatch.countDown();
            });

            var thread = new Thread(() -> {
                service.awaitResumeIfPaused("read_file");
                latch.countDown();
            });
            thread.start();

            // Wait for the thread to enter the wait (listener fires on blockedCallCount increment)
            assertTrue(pausedLatch.await(2, TimeUnit.SECONDS), "Should transition to PAUSED");
            assertEquals(PauseState.PAUSED, service.getPauseState());

            // Resume
            service.resume("test");
            assertTrue(latch.await(2, TimeUnit.SECONDS), "Thread should have unblocked");

            thread.join(2000);
        }

        @Test
        void returnsNullWhenNotPaused() {
            assertNull(service.awaitResumeIfPaused("read_file"));
        }

        @Test
        void waitLimitReturnsTheTypingErrorWhenPausedByTyping() {
            service.setMaxWaitMs(50);
            service.pause(PauseCause.TYPING);

            String error = service.awaitResumeIfPaused("read_file");

            assertEquals(PauseCause.TYPING.expiredError(), error);
            assertTrue(error.startsWith("Error: "), "the protocol handler marks the result as an error");
            assertTrue(error.contains("types in the chat box"));
            assertEquals(PauseState.PENDING, service.getPauseState(), "the call no longer counts as blocked");
        }

        @Test
        void waitLimitReturnsTheButtonErrorWhenPausedByTheButton() {
            service.setMaxWaitMs(50);
            service.pause(PauseCause.BUTTON);

            assertEquals(PauseCause.BUTTON.expiredError(), service.awaitResumeIfPaused("read_file"));
        }

        @Test
        void resumeBeforeTheWaitLimitLetsTheCallProceed() throws Exception {
            service.setMaxWaitMs(10_000);
            service.pause(PauseCause.TYPING);
            var pausedLatch = new CountDownLatch(1);
            service.addListener(state -> {
                if (state == PauseState.PAUSED) pausedLatch.countDown();
            });

            var result = CompletableFuture.supplyAsync(() -> service.awaitResumeIfPaused("read_file"));
            assertTrue(pausedLatch.await(2, TimeUnit.SECONDS));
            service.resume("sent");

            assertNull(result.get(2, TimeUnit.SECONDS));
        }
    }

    @Nested
    class Cause {
        @Test
        void pauseRecordsTheCause() {
            service.pause(PauseCause.TYPING);
            assertEquals(PauseCause.TYPING, service.getCause());
        }

        @Test
        void resumeClearsTheCause() {
            service.pause(PauseCause.TYPING);
            service.resume("cleared");
            assertNull(service.getCause());
        }
    }

    @Nested
    class Listeners {
        @Test
        void listenerNotifiedOnPause() {
            List<PauseState> states = new ArrayList<>();
            service.addListener(states::add);

            service.pause(PauseCause.BUTTON);
            assertTrue(states.contains(PauseState.PENDING));
        }

        @Test
        void listenerNotifiedOnResume() {
            List<PauseState> states = new ArrayList<>();
            service.addListener(states::add);

            service.pause(PauseCause.BUTTON);
            service.resume("test");
            assertTrue(states.contains(PauseState.RUNNING));
        }

        @Test
        void removedListenerNotNotified() {
            List<PauseState> states = new ArrayList<>();
            McpPauseService.PauseListener listener = states::add;
            service.addListener(listener);
            service.removeListener(listener);

            service.pause(PauseCause.BUTTON);
            assertTrue(states.isEmpty());
        }
    }
}
