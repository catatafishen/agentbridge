package com.github.catatafishen.agentbridge.services;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The request parsing {@link ChatWebServer} does for the chat actions and Web Push subscriptions.
 */
class ChatWebServerTest {

    // ── jsonString ───────────────────────────────────────────────────────────

    @Test
    void jsonString_extractsStringValue() {
        assertEquals("hello", ChatWebServer.jsonString("{\"key\":\"hello\"}", "key"));
    }

    @Test
    void jsonString_returnsNullForMissingKey() {
        assertNull(ChatWebServer.jsonString("{\"other\":\"value\"}", "key"));
    }

    @Test
    void jsonString_returnsNullForInvalidJson() {
        assertNull(ChatWebServer.jsonString("not json", "key"));
    }

    @Test
    void jsonString_returnsNullForEmptyBody() {
        assertNull(ChatWebServer.jsonString("", "key"));
    }

    @Test
    void jsonString_convertsNumberToString() {
        assertEquals("42.0", ChatWebServer.jsonString("{\"key\":42}", "key"));
    }

    // ── parseSubscription ────────────────────────────────────────────────────

    @Test
    void parseSubscription_readsEndpointAndKeys() {
        String json = """
            {"endpoint":"https://push.example.com/abc","keys":{"p256dh":"key1","auth":"key2"}}
            """;
        var sub = ChatWebServer.parseSubscription(json);
        assertNotNull(sub);
        assertEquals("https://push.example.com/abc", sub.endpoint());
        assertEquals("key1", sub.p256dh());
        assertEquals("key2", sub.auth());
    }

    static Stream<String> incompleteSubscriptionJson() {
        return Stream.of(
            "{\"keys\":{\"p256dh\":\"key1\",\"auth\":\"key2\"}}",
            "{\"endpoint\":\"https://push.example.com/abc\"}",
            "{\"endpoint\":\"https://push.example.com/abc\",\"keys\":{\"p256dh\":\"key1\"}}",
            "{\"endpoint\":\"https://push.example.com/abc\",\"keys\":{\"auth\":\"key2\"}}",
            "not json"
        );
    }

    @ParameterizedTest
    @MethodSource("incompleteSubscriptionJson")
    void parseSubscription_returnsNullWhenAFieldIsMissing(String json) {
        assertNull(ChatWebServer.parseSubscription(json));
    }
}
