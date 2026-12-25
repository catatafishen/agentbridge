package com.github.catatafishen.agentbridge.services.web;

import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebSessionStoreTest {

    private WebPairingCodesTest.MutableClock clock;
    private InMemoryPersistence persistence;
    private WebSessionStore store;

    @BeforeEach
    void setUp() {
        clock = new WebPairingCodesTest.MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        persistence = new InMemoryPersistence();
        store = newStore();
    }

    private WebSessionStore newStore() {
        return new WebSessionStore(persistence, clock, new SecureRandom());
    }

    @Test
    void createdTokenAuthenticates() {
        String token = store.create("Chrome on Android");
        WebSessionStore.Session session = store.authenticate(token);
        assertNotNull(session);
        assertEquals("Chrome on Android", session.label());
    }

    @Test
    void unknownEmptyAndMissingTokensAreRejected() {
        store.create("device");
        assertNull(store.authenticate("not-a-token"));
        assertNull(store.authenticate(""));
        assertNull(store.authenticate(null));
    }

    @Test
    void onlyTheHashOfATokenIsPersisted() {
        String token = store.create("device");
        WebSessionStore.Session saved = persistence.saved.getFirst();
        assertNotEquals(token, saved.tokenHash());
        assertEquals(WebSessionStore.hash(token), saved.tokenHash());
    }

    @Test
    void sessionsSurviveARestart() {
        String token = store.create("device");
        assertNotNull(newStore().authenticate(token));
    }

    @Test
    void revokedDeviceNoLongerAuthenticates() {
        String keep = store.create("keep");
        String drop = store.create("drop");
        WebSessionStore.Session dropped = store.authenticate(drop);
        assertNotNull(dropped);

        assertTrue(store.revoke(dropped.id()));

        assertNull(store.authenticate(drop));
        assertNotNull(store.authenticate(keep));
        assertFalse(store.revoke(dropped.id()), "revoking twice reports nothing was removed");
    }

    @Test
    void revokeAllForgetsEveryDevice() {
        String a = store.create("a");
        String b = store.create("b");
        store.revokeAll();
        assertNull(store.authenticate(a));
        assertNull(store.authenticate(b));
        assertTrue(store.list().isEmpty());
    }

    @Test
    void sessionUnusedForTheIdlePeriodExpires() {
        String token = store.create("device");
        clock.advance(WebSessionStore.IDLE_EXPIRY.plusSeconds(1));
        assertNull(store.authenticate(token));
        assertTrue(store.list().isEmpty());
    }

    @Test
    void usingASessionKeepsItAlive() {
        String token = store.create("device");
        clock.advance(WebSessionStore.IDLE_EXPIRY.minusDays(1));
        assertNotNull(store.authenticate(token));
        clock.advance(WebSessionStore.IDLE_EXPIRY.minusDays(1));
        assertNotNull(store.authenticate(token), "the earlier use must have refreshed lastSeen");
    }

    @Test
    void lastSeenIsNotRewrittenOnEveryRequest() {
        String token = store.create("device");
        int savesAfterCreate = persistence.saveCount;

        clock.advance(Duration.ofMinutes(5));
        store.authenticate(token);
        assertEquals(savesAfterCreate, persistence.saveCount);

        clock.advance(WebSessionStore.LAST_SEEN_GRANULARITY);
        store.authenticate(token);
        assertEquals(savesAfterCreate + 1, persistence.saveCount);
    }

    @Test
    void deviceIdIsAShortPrefixOfTheHashNotTheToken() {
        String token = store.create("device");
        WebSessionStore.Session session = store.list().getFirst();
        assertEquals(12, session.id().length());
        assertTrue(session.tokenHash().startsWith(session.id()));
        assertFalse(token.contains(session.id()));
    }

    private static final class InMemoryPersistence implements WebSessionStore.Persistence {
        private List<WebSessionStore.Session> saved = new ArrayList<>();
        private int saveCount;

        @Override
        public @NotNull List<WebSessionStore.Session> load() {
            return saved;
        }

        @Override
        public void save(@NotNull List<WebSessionStore.Session> sessions) {
            saved = sessions;
            saveCount++;
        }
    }
}
