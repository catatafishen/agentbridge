package com.github.copilot.mcp;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("SseEventReader")
class SseEventReaderTest {

    private static List<String> read(String stream) throws IOException {
        List<String> messages = new ArrayList<>();
        SseEventReader.readEvents(new BufferedReader(new StringReader(stream)), messages::add);
        return messages;
    }

    @Test
    @DisplayName("message events are delivered in order")
    void messagesInOrder() throws IOException {
        assertEquals(List.of("{\"a\":1}", "{\"b\":2}"),
            read("event: message\ndata: {\"a\":1}\n\nevent: message\ndata: {\"b\":2}\n\n"));
    }

    @Test
    @DisplayName("an event without a type is a message")
    void untypedEventIsMessage() throws IOException {
        assertEquals(List.of("x"), read("data: x\n\n"));
    }

    @Test
    @DisplayName("keep-alive comments are skipped")
    void commentsSkipped() throws IOException {
        assertEquals(List.of("x"), read(": keepalive\n\ndata: x\n\n: keepalive\n\n"));
    }

    @Test
    @DisplayName("events of other types are skipped")
    void otherTypesSkipped() throws IOException {
        assertEquals(List.of("x"), read("event: endpoint\ndata: /message\n\ndata: x\n\n"));
    }

    @Test
    @DisplayName("multi-line data is joined with newlines")
    void multiLineData() throws IOException {
        assertEquals(List.of("one\ntwo"), read("data: one\ndata: two\n\n"));
    }

    @Test
    @DisplayName("only one space after the colon is removed")
    void oneLeadingSpaceRemoved() throws IOException {
        assertEquals(List.of(" x", "y"), read("data:  x\n\ndata:y\n\n"));
    }

    @Test
    @DisplayName("an event cut off by the end of the stream is not delivered")
    void unterminatedEventDropped() throws IOException {
        assertEquals(List.of(), read("data: x\n"));
    }
}
