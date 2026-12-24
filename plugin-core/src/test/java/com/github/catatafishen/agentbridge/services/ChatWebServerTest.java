package com.github.catatafishen.agentbridge.services;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * How {@link ChatWebServer} reads the fields of a chat action's body.
 */
class ChatWebServerTest {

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
}
