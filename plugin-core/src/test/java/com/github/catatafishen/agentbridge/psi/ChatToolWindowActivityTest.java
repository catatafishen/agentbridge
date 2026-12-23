package com.github.catatafishen.agentbridge.psi;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatToolWindowActivityTest {

    private final AtomicBoolean toolWindowActive = new AtomicBoolean();
    private final AtomicBoolean onEdt = new AtomicBoolean();
    private final AtomicInteger probes = new AtomicInteger();
    /** Tasks queued for the EDT; the test decides when "the EDT" gets to them. */
    private final List<Runnable> edtTasks = new ArrayList<>();

    private final ChatToolWindowActivity activity = new ChatToolWindowActivity(
        () -> {
            probes.incrementAndGet();
            return toolWindowActive.get();
        },
        onEdt::get,
        edtTasks::add);

    private void runEdtTasks() {
        List<Runnable> tasks = new ArrayList<>(edtTasks);
        edtTasks.clear();
        tasks.forEach(Runnable::run);
    }

    /** Brings the tracker past its first read, after which no query waits. */
    private void firstRead() {
        activity.queueRefresh();
        runEdtTasks();
    }

    @Test
    void queryOffTheEdtReturnsTheCachedStateWithoutReadingIt() {
        toolWindowActive.set(true);
        firstRead();
        int probesBefore = probes.get();
        toolWindowActive.set(false);

        assertTrue(activity.isActive(), "the cached state is returned until the EDT refreshes it");
        assertEquals(probesBefore, probes.get(), "the state must not be read off the EDT");
    }

    @Test
    void queryOffTheEdtQueuesARefreshThatTheNextQuerySees() {
        firstRead();
        toolWindowActive.set(true);

        assertFalse(activity.isActive());
        runEdtTasks();

        assertTrue(activity.isActive());
    }

    @Test
    void queriesWhileARefreshIsWaitingDoNotQueueAnotherOne() {
        firstRead();

        activity.isActive();
        activity.isActive();
        activity.queueRefresh();

        assertEquals(1, edtTasks.size());
    }

    @Test
    void aRefreshCanBeQueuedAgainOnceThePreviousOneRan() {
        firstRead();
        activity.queueRefresh();
        runEdtTasks();

        activity.queueRefresh();

        assertEquals(1, edtTasks.size());
    }

    @Test
    void queryOnTheEdtReadsTheStateDirectly() {
        onEdt.set(true);
        toolWindowActive.set(true);

        assertTrue(activity.isActive());
        assertTrue(edtTasks.isEmpty(), "nothing needs queueing when already on the EDT");

        toolWindowActive.set(false);
        assertFalse(activity.isActive());
    }

    @Test
    void firstQueryBeforeAnyReadWaitsOnlyBrieflyAndReportsNotActive() {
        toolWindowActive.set(true);

        long startNanos = System.nanoTime();
        boolean active = activity.isActive(); // the queued refresh never runs in this test
        long waitedMs = (System.nanoTime() - startNanos) / 1_000_000;

        assertFalse(active);
        assertTrue(waitedMs >= ChatToolWindowActivity.FIRST_REFRESH_WAIT_MS - 20,
            "the first query waits for the first read, waited " + waitedMs + " ms");
    }

    @Test
    void aRefreshThatCouldNotBeQueuedDoesNotBlockLaterOnes() {
        List<Runnable> queued = new ArrayList<>();
        AtomicBoolean reject = new AtomicBoolean(true);
        ChatToolWindowActivity failing = new ChatToolWindowActivity(() -> true, () -> false, task -> {
            if (reject.get()) throw new IllegalStateException("application is shutting down");
            queued.add(task);
        });

        assertThrows(IllegalStateException.class, failing::queueRefresh);
        reject.set(false);
        failing.queueRefresh();

        assertEquals(1, queued.size());
    }
}
