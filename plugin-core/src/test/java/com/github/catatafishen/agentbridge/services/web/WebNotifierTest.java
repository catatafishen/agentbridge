package com.github.catatafishen.agentbridge.services.web;

import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebNotifierTest {

    private final List<String> sent = new ArrayList<>();
    private boolean subscribers = true;
    private final WebNotifier notifier = new WebNotifier(new WebNotifier.Sender() {
        @Override
        public boolean hasSubscribers() {
            return subscribers;
        }

        @Override
        public void send(@NotNull String payload) {
            sent.add(payload);
        }
    });

    @Test
    void thePayloadNamesOnlyTheKind() {
        notifier.notify(WebNotifier.Kind.QUESTION);
        assertEquals(List.of("{\"kind\":\"question\"}"), sent);
    }

    @Test
    void nothingIsSentWithoutSubscribers() {
        subscribers = false;
        notifier.notify(WebNotifier.Kind.PERMISSION);
        notifier.runningChanged(true);
        notifier.runningChanged(false);
        assertTrue(sent.isEmpty());
    }

    @Test
    void aTurnThatEndsSendsDone() {
        notifier.runningChanged(true);
        notifier.runningChanged(false);
        assertEquals(List.of(WebNotifier.payload(WebNotifier.Kind.DONE)), sent);
    }

    @Test
    void stayingIdleOrStayingBusySendsNothing() {
        notifier.runningChanged(false);
        notifier.runningChanged(true);
        notifier.runningChanged(true);
        assertTrue(sent.isEmpty());
    }

    @Test
    void everyKindHasItsOwnId() {
        assertEquals(List.of("permission", "question", "done", "review"),
            java.util.Arrays.stream(WebNotifier.Kind.values()).map(WebNotifier.Kind::id).toList());
    }
}
