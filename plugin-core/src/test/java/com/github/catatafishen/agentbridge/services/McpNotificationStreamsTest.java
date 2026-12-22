package com.github.catatafishen.agentbridge.services;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("McpNotificationStreams")
class McpNotificationStreamsTest {

    private static final String MESSAGE = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}";

    private static HttpExchange exchange(OutputStream body) {
        HttpExchange exchange = mock(HttpExchange.class);
        when(exchange.getResponseHeaders()).thenReturn(new Headers());
        when(exchange.getResponseBody()).thenReturn(body);
        return exchange;
    }

    /**
     * Runs {@code serve} on another thread and returns once the stream is registered.
     */
    private static CompletableFuture<Boolean> open(McpNotificationStreams streams, HttpExchange exchange,
                                                   String sessionId, int expectedSize) {
        CompletableFuture<Boolean> served = CompletableFuture.supplyAsync(() -> {
            try {
                return streams.serve(exchange, sessionId);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            while (streams.size() < expectedSize) Thread.onSpinWait();
        });
        return served;
    }

    @Test
    @DisplayName("a broadcast reaches an open stream, and closing the session ends it")
    void broadcastAndClose() throws Exception {
        McpNotificationStreams streams = new McpNotificationStreams(2);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        HttpExchange exchange = exchange(body);
        CompletableFuture<Boolean> served = open(streams, exchange, "s1", 1);

        streams.broadcast(MESSAGE);
        streams.close("s1");

        assertTrue(served.get(5, TimeUnit.SECONDS));
        assertEquals("event: message\ndata: " + MESSAGE + "\n\n", body.toString(StandardCharsets.UTF_8));
        assertEquals("text/event-stream", exchange.getResponseHeaders().getFirst("Content-Type"));
        verify(exchange).sendResponseHeaders(200, 0);
        assertEquals(0, streams.size());
    }

    @Test
    @DisplayName("a new session is refused once the limit is reached, without a response being sent")
    void limitReached() throws Exception {
        McpNotificationStreams streams = new McpNotificationStreams(1);
        CompletableFuture<Boolean> first = open(streams, exchange(new ByteArrayOutputStream()), "s1", 1);

        HttpExchange refused = exchange(new ByteArrayOutputStream());
        assertFalse(streams.serve(refused, "s2"));
        verify(refused, never()).sendResponseHeaders(anyInt(), anyLong());

        streams.closeAll();
        assertTrue(first.get(5, TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("a second stream for the same session replaces the first, even at the limit")
    void sameSessionReplaces() throws Exception {
        McpNotificationStreams streams = new McpNotificationStreams(1);
        CompletableFuture<Boolean> first = open(streams, exchange(new ByteArrayOutputStream()), "s1", 1);
        ByteArrayOutputStream secondBody = new ByteArrayOutputStream();
        CompletableFuture<Boolean> second = CompletableFuture.supplyAsync(() -> {
            try {
                return streams.serve(exchange(secondBody), "s1");
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });

        assertTrue(first.get(5, TimeUnit.SECONDS));
        streams.broadcast(MESSAGE);
        assertTrue(secondBody.toString(StandardCharsets.UTF_8).contains(MESSAGE));
        streams.closeAll();
        assertTrue(second.get(5, TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("a stream whose client has gone is dropped on broadcast")
    void deadStreamDropped() throws InterruptedException, ExecutionException, TimeoutException {
        McpNotificationStreams streams = new McpNotificationStreams(2);
        OutputStream broken = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("Broken pipe");
            }
        };
        CompletableFuture<Boolean> served = open(streams, exchange(broken), "s1", 1);

        streams.broadcast(MESSAGE);

        assertTrue(served.get(5, TimeUnit.SECONDS));
        assertEquals(0, streams.size());
    }
}
