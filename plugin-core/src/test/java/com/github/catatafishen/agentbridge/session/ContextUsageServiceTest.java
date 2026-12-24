package com.github.catatafishen.agentbridge.session;

import com.github.catatafishen.agentbridge.client.nested.NestedSessionPolicy;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.util.Disposer;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ContextUsageServiceTest {

    @Test
    void storesReportedFigures() {
        var service = new ContextUsageService();
        service.update(50L, 200L);
        var usage = service.current();
        assertNotNull(usage);
        assertEquals(25.0, usage.percent(), 0.001);
    }

    @Test
    void missingOrInvalidFiguresClearTheSnapshot() {
        var service = new ContextUsageService();
        service.update(50L, 200L);
        service.update(null, 200L);
        assertNull(service.current());
        service.update(10L, 0L);
        assertNull(service.current());
    }

    @Test
    void resetClearsTheSnapshot() {
        var service = new ContextUsageService();
        service.update(1L, 2L);
        service.reset();
        assertNull(service.current());
    }

    @Test
    void nestedSessionSeesItsOwnFiguresNotTheChats() {
        var service = new ContextUsageService();
        String key = NestedSessionPolicy.newSessionKey();
        service.update(50L, 200L);
        service.updateNested(key, 10L, 100L);

        assertEquals(10L, service.forSession(key).used());
        assertEquals(50L, service.forSession(null).used());
        assertEquals(50L, service.forSession("mcp-session-1").used());
    }

    @Test
    void nestedSessionWithoutFiguresDoesNotFallBackToTheChats() {
        var service = new ContextUsageService();
        service.update(50L, 200L);
        assertNull(service.forSession(NestedSessionPolicy.newSessionKey()));
    }

    @Test
    void nestedSessionsAreIndependentAndCanBeCleared() {
        var service = new ContextUsageService();
        String a = NestedSessionPolicy.newSessionKey();
        String b = NestedSessionPolicy.newSessionKey();
        service.updateNested(a, 1L, 10L);
        service.updateNested(b, 2L, 10L);
        service.clearNested(a);

        assertNull(service.forSession(a));
        assertEquals(2L, service.forSession(b).used());
    }

    @Test
    void nestedUpdateWithInvalidFiguresRemovesTheEntry() {
        var service = new ContextUsageService();
        String key = NestedSessionPolicy.newSessionKey();
        service.updateNested(key, 1L, 10L);
        service.updateNested(key, null, null);
        assertNull(service.forSession(key));
    }

    @Test
    void chatResetLeavesNestedFiguresAlone() {
        var service = new ContextUsageService();
        String key = NestedSessionPolicy.newSessionKey();
        service.updateNested(key, 1L, 10L);
        service.reset();
        assertNotNull(service.forSession(key));
    }

    @Test
    void chatListenersHearOnlyChangesOfTheChatsFiguresUntilTheirParentIsDisposed() {
        var service = new ContextUsageService();
        AtomicInteger calls = new AtomicInteger();
        Disposable parent = Disposer.newDisposable();
        service.addChatListener(calls::incrementAndGet, parent);

        service.update(1L, 10L);
        service.update(1L, 10L);
        service.updateNested(NestedSessionPolicy.newSessionKey(), 5L, 10L);
        assertEquals(1, calls.get(), "an unchanged figure or a nested session's is not a change");

        service.reset();
        service.reset();
        assertEquals(2, calls.get());

        Disposer.dispose(parent);
        service.update(2L, 10L);
        assertEquals(2, calls.get());
    }

    @Test
    void nestedUpdateRejectsANonNestedKey() {
        var service = new ContextUsageService();
        assertThrows(IllegalArgumentException.class, () -> service.updateNested("mcp-session-1", 1L, 10L));
    }
}
