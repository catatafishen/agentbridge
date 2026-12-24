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

    @Test
    void jsonIndex_readsAWholeNumber() {
        assertEquals(0, ChatWebServer.jsonIndex("{\"index\":0}"));
        assertEquals(3, ChatWebServer.jsonIndex("{\"index\":3}"));
    }

    @Test
    void jsonIndex_refusesWhatIsNotANonNegativeWholeNumber() {
        assertNull(ChatWebServer.jsonIndex("{\"index\":-1}"));
        assertNull(ChatWebServer.jsonIndex("{\"index\":1.5}"));
        assertNull(ChatWebServer.jsonIndex("{\"index\":\"1\"}"));
        assertNull(ChatWebServer.jsonIndex("{\"index\":99999999999}"));
        assertNull(ChatWebServer.jsonIndex("{\"other\":1}"));
        assertNull(ChatWebServer.jsonIndex("[1]"));
        assertNull(ChatWebServer.jsonIndex("not json"));
        assertNull(ChatWebServer.jsonIndex(""));
    }
}
