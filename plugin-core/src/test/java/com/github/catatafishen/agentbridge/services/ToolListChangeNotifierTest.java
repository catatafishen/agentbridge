package com.github.catatafishen.agentbridge.services;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("ToolListChangeNotifier")
class ToolListChangeNotifierTest {

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();

    @AfterEach
    void shutDown() {
        scheduler.shutdownNow();
    }

    @Test
    @DisplayName("a burst of changes sends one notification")
    void burstSendsOnce() throws InterruptedException {
        List<String> sent = new CopyOnWriteArrayList<>();
        CountDownLatch delivered = new CountDownLatch(1);
        ToolListChangeNotifier notifier = new ToolListChangeNotifier(scheduler, 200, message -> {
            sent.add(message);
            delivered.countDown();
        });

        for (int i = 0; i < 10; i++) notifier.onToolsChanged();

        assertTrue(delivered.await(5, TimeUnit.SECONDS));
        // Shutting down runs every scheduled task still pending, so a second send would show up.
        scheduler.shutdown();
        assertTrue(scheduler.awaitTermination(5, TimeUnit.SECONDS));
        assertEquals(List.of(ToolListChangeNotifier.TOOLS_LIST_CHANGED), sent);
    }

    @Test
    @DisplayName("a change after a notification was sent sends another one")
    void laterChangeSendsAgain() throws InterruptedException {
        CountDownLatch first = new CountDownLatch(1);
        CountDownLatch second = new CountDownLatch(2);
        ToolListChangeNotifier notifier = new ToolListChangeNotifier(scheduler, 0, message -> {
            first.countDown();
            second.countDown();
        });

        notifier.onToolsChanged();
        assertTrue(first.await(5, TimeUnit.SECONDS));
        notifier.onToolsChanged();

        assertTrue(second.await(5, TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("a change after the scheduler has shut down is dropped")
    void changeAfterShutdownIsDropped() {
        ToolListChangeNotifier notifier = new ToolListChangeNotifier(scheduler, 0, message -> {
        });
        scheduler.shutdownNow();
        assertDoesNotThrow(notifier::onToolsChanged);
    }

    @Test
    @DisplayName("the notification is a JSON-RPC notification without an id")
    void notificationShape() {
        assertEquals("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}",
            ToolListChangeNotifier.TOOLS_LIST_CHANGED);
    }
}
