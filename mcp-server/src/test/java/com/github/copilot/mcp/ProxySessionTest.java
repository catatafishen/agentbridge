package com.github.copilot.mcp;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@DisplayName("ProxySession")
class ProxySessionTest {

    @Test
    @DisplayName("blank ids are ignored")
    void blankIgnored() {
        ProxySession session = new ProxySession();
        session.set("a");
        session.set(null);
        session.set(" ");
        assertEquals("a", session.get());
    }

    @Test
    @DisplayName("a wait with a time limit returns the current id when nothing changes")
    void waitTimesOut() throws InterruptedException {
        ProxySession session = new ProxySession();
        assertNull(session.awaitOtherThan(null, 10));
        session.set("a");
        assertEquals("a", session.awaitOtherThan("a", 10));
    }

    @Test
    @DisplayName("an id other than the excluded one returns at once")
    void differentIdReturnsAtOnce() throws InterruptedException {
        ProxySession session = new ProxySession();
        session.set("b");
        assertEquals("b", session.awaitOtherThan("a", 0));
    }

    @Test
    @DisplayName("a waiter wakes when a new session is set")
    void waiterWakesOnNewSession() throws InterruptedException, ExecutionException, TimeoutException {
        ProxySession session = new ProxySession();
        session.set("old");
        CompletableFuture<String> waiter = CompletableFuture.supplyAsync(() -> {
            try {
                return session.awaitOtherThan("old", 0);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        });
        session.set("new");
        assertEquals("new", waiter.get(5, TimeUnit.SECONDS));
    }
}
