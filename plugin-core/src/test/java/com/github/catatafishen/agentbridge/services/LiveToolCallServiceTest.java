package com.github.catatafishen.agentbridge.services;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.swing.event.ChangeListener;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link LiveToolCallService} — in-memory ring buffer for live tool calls.
 * Does not require IntelliJ platform (service is instantiated directly).
 */
class LiveToolCallServiceTest {

    private LiveToolCallService service;

    @BeforeEach
    void setUp() {
        service = new LiveToolCallService();
    }

    @Test
    void initially_empty() {
        assertEquals(0, service.size());
        assertTrue(service.getEntries().isEmpty());
    }

    @Test
    void recordStart_adds_running_entry() {
        long callId = service.recordStart("read_file", "Read File", "{}", "FILE", false, null);
        assertTrue(callId > 0);
        assertEquals(1, service.size());

        LiveToolCallEntry entry = service.getEntries().getFirst();
        assertEquals("read_file", entry.toolName());
        assertEquals("Read File", entry.displayName());
        assertTrue(entry.isRunning());
    }

    @Test
    void complete_updates_entry() {
        long callId = service.recordStart("git_status", "Git Status", "{}", "GIT", false, null);
        service.complete(callId, "on branch main", 42, true);

        LiveToolCallEntry entry = service.getEntries().getFirst();
        assertFalse(entry.isRunning());
        assertEquals(Boolean.TRUE, entry.success());
        assertEquals(42, entry.durationMs());
        assertEquals("on branch main", entry.output());
    }

    @Test
    void complete_with_failure() {
        long callId = service.recordStart("run_command", "Run Command", "{\"cmd\":\"bad\"}", null, false, null);
        service.complete(callId, "Error: command failed", 100, false);

        LiveToolCallEntry entry = service.getEntries().getFirst();
        assertEquals(Boolean.FALSE, entry.success());
    }

    @Test
    void complete_unknown_callId_is_noop() {
        service.recordStart("test", "Test", "{}", null, false, null);
        // Should not throw — unknown IDs are silently ignored (entry may have been evicted)
        service.complete(999_999, "output", 10, true);
        assertEquals(1, service.size());
        assertTrue(service.getEntries().getFirst().isRunning());
    }

    @Test
    void multiple_entries_ordered() {
        service.recordStart("first", "First", "{}", null, false, null);
        service.recordStart("second", "Second", "{}", null, false, null);
        service.recordStart("third", "Third", "{}", null, false, null);

        List<LiveToolCallEntry> entries = service.getEntries();
        assertEquals(3, entries.size());
        assertEquals("first", entries.get(0).toolName());
        assertEquals("second", entries.get(1).toolName());
        assertEquals("third", entries.get(2).toolName());
    }

    @Test
    void clear_removes_all_entries() {
        service.recordStart("a", "A", "{}", null, false, null);
        service.recordStart("b", "B", "{}", null, false, null);
        service.clear();
        assertEquals(0, service.size());
        assertTrue(service.getEntries().isEmpty());
    }

    @Test
    void getEntries_returns_defensive_copy() {
        service.recordStart("test", "Test", "{}", null, false, null);
        List<LiveToolCallEntry> snapshot = service.getEntries();
        service.recordStart("another", "Another", "{}", null, false, null);
        assertEquals(1, snapshot.size());
    }

    @Test
    void listener_notified_on_start() {
        AtomicInteger count = new AtomicInteger();
        service.addChangeListener(e -> count.incrementAndGet());
        service.recordStart("tool", "Tool", "{}", null, false, null);
        assertEquals(1, count.get());
    }

    @Test
    void listener_notified_on_complete() {
        AtomicInteger count = new AtomicInteger();
        long callId = service.recordStart("tool", "Tool", "{}", null, false, null);
        service.addChangeListener(e -> count.incrementAndGet());
        service.complete(callId, "done", 5, true);
        assertEquals(1, count.get());
    }

    @Test
    void listener_notified_on_clear() {
        AtomicInteger count = new AtomicInteger();
        service.recordStart("tool", "Tool", "{}", null, false, null);
        service.addChangeListener(e -> count.incrementAndGet());
        service.clear();
        assertEquals(1, count.get());
    }

    /**
     * Regression: listeners were notified while the service held its lock. The web Activity
     * listener takes its own lock, and its flush reads {@link LiveToolCallService#getEntries()}
     * under that lock, so the two threads deadlocked and every later tool call hung.
     * Reading the entries from another thread inside the listener only succeeds if the
     * service's lock has been released before the notification.
     */
    @Test
    void listeners_are_notified_without_holding_the_lock() {
        AtomicInteger readsFromOtherThread = new AtomicInteger();
        service.addChangeListener(e -> {
            try {
                CompletableFuture.supplyAsync(service::getEntries).get(5, TimeUnit.SECONDS);
                readsFromOtherThread.incrementAndGet();
            } catch (Exception ex) {
                if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
                throw new AssertionError("getEntries() blocked on another thread during notification", ex);
            }
        });

        long callId = service.recordStart("tool", "Tool", "{}", null, false, null);
        service.setDisplayName(callId, "Better title");
        service.setHookStages(callId, List.of());
        service.complete(callId, "done", 5, true);
        service.clear();

        assertEquals(5, readsFromOtherThread.get());
    }

    @Test
    void setDisplayName_does_not_notify_when_acp_title_already_set() {
        long callId = service.recordStart("tool", "Tool", "{}", null, false, null);
        service.setDisplayName(callId, "Better title");
        AtomicInteger count = new AtomicInteger();
        service.addChangeListener(e -> count.incrementAndGet());

        service.setDisplayName(callId, "Tool");

        assertEquals(0, count.get());
    }

    @Test
    void removeChangeListener_stops_notifications() {
        AtomicInteger count = new AtomicInteger();
        ChangeListener listener = e -> count.incrementAndGet();
        service.addChangeListener(listener);
        service.recordStart("a", "A", "{}", null, false, null);
        assertEquals(1, count.get());

        service.removeChangeListener(listener);
        service.recordStart("b", "B", "{}", null, false, null);
        assertEquals(1, count.get());
    }

    @Test
    void eviction_when_exceeding_max() {
        for (int i = 0; i < 210; i++) {
            service.recordStart("tool_" + i, "Tool " + i, "{}", null, false, null);
        }
        assertEquals(200, service.size());
        assertEquals("tool_10", service.getEntries().getFirst().toolName());
    }

    @Test
    void setDisplayName_updates_display_name() {
        long callId = service.recordStart("run_command", "Run Command", "{}", null, false, null);
        service.setDisplayName(callId, "Run failing tests");

        assertEquals("Run failing tests", service.getEntries().getFirst().displayName());
        assertTrue(service.getEntries().getFirst().acpTitleSet());
    }

    @Test
    void setDisplayName_no_downgrade_once_acp_title_set() {
        long callId = service.recordStart("run_command", "Run Command", "{}", null, false, null);
        service.setDisplayName(callId, "Run failing tests");
        service.setDisplayName(callId, "Run Command"); // attempt to downgrade — must be ignored

        assertEquals("Run failing tests", service.getEntries().getFirst().displayName());
    }

    @Test
    void setDisplayName_unknown_callId_is_noop() {
        service.recordStart("tool", "Tool", "{}", null, false, null);
        service.setDisplayName(999_999, "Other"); // safe no-op
        assertEquals("Tool", service.getEntries().getFirst().displayName());
    }

    @Test
    void completion_survives_eviction() {
        // Record first entry, remember its callId
        long earlyCallId = service.recordStart("tool_0", "Tool 0", "{}", null, false, null);

        // Fill to capacity and beyond — tool_0 gets evicted
        for (int i = 1; i <= 205; i++) {
            service.recordStart("tool_" + i, "Tool " + i, "{}", null, false, null);
        }
        assertEquals(200, service.size());
        // tool_0 has been evicted — completing it is a safe no-op
        service.complete(earlyCallId, "late result", 10, true);
        // No entry was incorrectly modified
        assertTrue(service.getEntries().getFirst().isRunning());

        // But completing a still-present entry works
        long recentCallId = service.recordStart("recent", "Recent", "{}", null, false, null);
        service.complete(recentCallId, "done", 5, true);
        LiveToolCallEntry recent = service.getEntries().getLast();
        assertFalse(recent.isRunning());
        assertEquals("done", recent.output());
    }
}
