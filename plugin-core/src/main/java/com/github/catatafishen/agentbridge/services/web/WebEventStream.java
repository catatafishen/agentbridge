package com.github.catatafishen.agentbridge.services.web;

import com.sun.net.httpserver.HttpExchange;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Serves {@link WebEventBus} to a browser as Server-Sent Events ({@code GET /api/v1/events}).
 *
 * <p>The browser resumes from the {@code Last-Event-ID} header (sent automatically by
 * {@code EventSource} on reconnect) or the {@code from} query parameter. When the events after
 * that position are no longer retained, the stream starts with a {@code reset} event telling the
 * browser to reload its state.</p>
 */
public final class WebEventStream {

    static final String RESET_EVENT = "reset";
    private static final int QUEUE_CAPACITY = 300;
    private static final long KEEP_ALIVE_SECONDS = 20;
    private static final byte[] KEEP_ALIVE = ": ping\n\n".getBytes(StandardCharsets.UTF_8);

    private final WebEventBus bus;
    private final BooleanSupplier serverRunning;

    public WebEventStream(@NotNull WebEventBus bus, @NotNull BooleanSupplier serverRunning) {
        this.bus = bus;
        this.serverRunning = serverRunning;
    }

    public void handle(@NotNull HttpExchange exchange) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return;
        }
        long afterSeq = resumePosition(
            exchange.getRequestHeaders().getFirst("Last-Event-ID"),
            exchange.getRequestURI().getQuery());

        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(200, 0);

        BlockingQueue<WebEventBus.Event> queue = new LinkedBlockingQueue<>(QUEUE_CAPACITY);
        OverflowFlag overflow = new OverflowFlag();
        WebEventBus.Subscription subscription = bus.subscribe(afterSeq, event -> {
            if (!queue.offer(event)) overflow.set();
        });
        try (exchange; OutputStream out = exchange.getResponseBody()) {
            if (subscription.gap()) {
                out.write(frame(new WebEventBus.Event(bus.lastSeq(), RESET_EVENT, "{}")));
            }
            for (WebEventBus.Event event : subscription.backlog()) out.write(frame(event));
            out.flush();
            pump(queue, overflow, out);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            // The browser went away; nothing to report.
        } finally {
            subscription.cancel().run();
        }
    }

    /**
     * Forwards live events until the server stops or the client falls too far behind. A client
     * that overflows its queue is disconnected so it reconnects and resumes from the bus instead
     * of silently missing events.
     */
    private void pump(BlockingQueue<WebEventBus.Event> queue, OverflowFlag overflow, OutputStream out)
        throws IOException, InterruptedException {
        while (serverRunning.getAsBoolean() && !overflow.isSet()) {
            WebEventBus.Event event = queue.poll(KEEP_ALIVE_SECONDS, TimeUnit.SECONDS);
            out.write(event == null ? KEEP_ALIVE : frame(event));
            out.flush();
        }
    }

    /**
     * Where to resume: the {@code Last-Event-ID} header wins over {@code ?from=}; with neither,
     * the stream starts from the beginning of what is retained.
     */
    static long resumePosition(@Nullable String lastEventId, @Nullable String query) {
        Long fromHeader = parseSeq(lastEventId);
        if (fromHeader != null) return fromHeader;
        if (query != null) {
            for (String pair : query.split("&")) {
                if (pair.startsWith("from=")) {
                    Long fromQuery = parseSeq(pair.substring("from=".length()));
                    if (fromQuery != null) return fromQuery;
                }
            }
        }
        return 0;
    }

    private static @Nullable Long parseSeq(@Nullable String value) {
        if (value == null || value.isBlank()) return null;
        try {
            long seq = Long.parseLong(value.trim());
            return seq >= 0 ? seq : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static byte[] frame(@NotNull WebEventBus.Event event) {
        return ("id: " + event.seq() + "\nevent: " + event.type() + "\ndata: " + event.data() + "\n\n")
            .getBytes(StandardCharsets.UTF_8);
    }

    private static final class OverflowFlag {
        private volatile boolean overflowed;

        void set() {
            overflowed = true;
        }

        boolean isSet() {
            return overflowed;
        }
    }
}
