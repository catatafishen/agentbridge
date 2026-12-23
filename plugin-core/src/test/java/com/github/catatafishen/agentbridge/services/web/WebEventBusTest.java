package com.github.catatafishen.agentbridge.services.web;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebEventBusTest {

    private static JsonObject payload(int n) {
        JsonObject o = new JsonObject();
        o.addProperty("n", n);
        return o;
    }

    private static List<Long> seqs(List<WebEventBus.Event> events) {
        return events.stream().map(WebEventBus.Event::seq).toList();
    }

    @Test
    void sequenceNumbersStartAtOneAndIncrease() {
        WebEventBus bus = new WebEventBus();
        assertEquals(0, bus.lastSeq());
        assertEquals(1, bus.publish("state", payload(1)));
        assertEquals(2, bus.publish("state", payload(2)));
        assertEquals(2, bus.lastSeq());
    }

    @Test
    void subscriberReceivesLiveEventsInOrder() {
        WebEventBus bus = new WebEventBus();
        List<WebEventBus.Event> received = new ArrayList<>();
        bus.subscribe(0, received::add);
        bus.publish("state", payload(1));
        bus.publish("other", payload(2));
        assertEquals(List.of(1L, 2L), seqs(received));
        assertEquals("other", received.get(1).type());
        assertEquals("{\"n\":2}", received.get(1).data());
    }

    @Test
    void backlogHoldsOnlyEventsAfterTheResumePosition() {
        WebEventBus bus = new WebEventBus();
        for (int i = 1; i <= 5; i++) bus.publish("state", payload(i));
        WebEventBus.Subscription subscription = bus.subscribe(3, e -> {
        });
        assertFalse(subscription.gap());
        assertEquals(List.of(4L, 5L), seqs(subscription.backlog()));
    }

    @Test
    void subscriberThatIsUpToDateGetsAnEmptyBacklog() {
        WebEventBus bus = new WebEventBus();
        bus.publish("state", payload(1));
        WebEventBus.Subscription subscription = bus.subscribe(1, e -> {
        });
        assertFalse(subscription.gap());
        assertTrue(subscription.backlog().isEmpty());
    }

    @Test
    void resumingFromAnEvictedPositionReportsAGap() {
        WebEventBus bus = new WebEventBus(3);
        for (int i = 1; i <= 10; i++) bus.publish("state", payload(i));
        WebEventBus.Subscription subscription = bus.subscribe(2, e -> {
        });
        assertTrue(subscription.gap());
        assertTrue(subscription.backlog().isEmpty(), "a partial backlog would look complete");
    }

    @Test
    void resumingFromTheOldestRetainedPositionIsNotAGap() {
        WebEventBus bus = new WebEventBus(3);
        for (int i = 1; i <= 10; i++) bus.publish("state", payload(i));
        WebEventBus.Subscription subscription = bus.subscribe(7, e -> {
        });
        assertFalse(subscription.gap());
        assertEquals(List.of(8L, 9L, 10L), seqs(subscription.backlog()));
    }

    @Test
    void positionFromAPreviousServerRunReportsAGap() {
        WebEventBus bus = new WebEventBus();
        bus.publish("state", payload(1));
        assertTrue(bus.subscribe(500, e -> {
        }).gap());
    }

    @Test
    void freshBusWithAFreshSubscriberHasNoGap() {
        assertFalse(new WebEventBus().subscribe(0, e -> {
        }).gap());
    }

    @Test
    void cancelledSubscriberReceivesNothingMore() {
        WebEventBus bus = new WebEventBus();
        List<WebEventBus.Event> received = new ArrayList<>();
        WebEventBus.Subscription subscription = bus.subscribe(0, received::add);
        bus.publish("state", payload(1));
        subscription.cancel().run();
        bus.publish("state", payload(2));
        assertEquals(List.of(1L), seqs(received));
    }

    @Test
    void capacityMustBePositive() {
        assertThrows(IllegalArgumentException.class, () -> new WebEventBus(0));
    }

    @Test
    void headerPositionWinsOverTheQuery() {
        assertEquals(12, WebEventStream.resumePosition("12", "from=3"));
    }

    @Test
    void queryPositionIsUsedWithoutAHeader() {
        assertEquals(3, WebEventStream.resumePosition(null, "x=1&from=3"));
    }

    @Test
    void unreadablePositionsFallBackToTheStart() {
        assertEquals(0, WebEventStream.resumePosition("abc", "from=-4"));
        assertEquals(0, WebEventStream.resumePosition(null, null));
    }

    @Test
    void frameCarriesIdTypeAndData() {
        String frame = new String(
            WebEventStream.frame(new WebEventBus.Event(7, "state", "{\"a\":1}")), StandardCharsets.UTF_8);
        assertEquals("id: 7\nevent: state\ndata: {\"a\":1}\n\n", frame);
    }
}
