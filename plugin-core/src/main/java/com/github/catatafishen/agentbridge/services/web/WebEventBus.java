package com.github.catatafishen.agentbridge.services.web;

import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * The ordered stream of typed events that the web UI renders from.
 *
 * <p>Every event has a sequence number, a {@code type} and a JSON object payload. The most recent
 * events are retained so a browser that reconnects can resume after the last event it saw instead
 * of reloading everything.</p>
 */
public final class WebEventBus {

    public static final int DEFAULT_CAPACITY = 500;

    /**
     * @param seq  position in the stream, starting at 1 and increasing by one per event
     * @param type event name, e.g. {@code state}
     * @param data the payload, already serialised as a JSON object
     */
    public record Event(long seq, @NotNull String type, @NotNull String data) {
    }

    /**
     * A live registration on the bus.
     *
     * @param backlog retained events newer than the position the subscriber asked to resume from
     * @param gap     {@code true} when events after that position have already been discarded, so
     *                the subscriber must reload its state rather than rely on the backlog
     */
    public record Subscription(@NotNull List<Event> backlog, boolean gap, @NotNull Runnable cancel) {
    }

    private final int capacity;
    private final Deque<Event> retained = new ArrayDeque<>();
    private final List<Consumer<Event>> listeners = new CopyOnWriteArrayList<>();
    private long lastSeq;

    public WebEventBus() {
        this(DEFAULT_CAPACITY);
    }

    public WebEventBus(int capacity) {
        if (capacity < 1) throw new IllegalArgumentException("capacity must be positive: " + capacity);
        this.capacity = capacity;
    }

    /**
     * Appends an event and delivers it to every subscriber.
     *
     * <p>Listeners run on the publishing thread while the bus is locked, which keeps delivery in
     * sequence order; they must hand the event off without blocking.</p>
     *
     * @return the event's sequence number
     */
    public synchronized long publish(@NotNull String type, @NotNull JsonObject data) {
        Event event = new Event(++lastSeq, type, data.toString());
        retained.addLast(event);
        if (retained.size() > capacity) retained.removeFirst();
        for (Consumer<Event> listener : listeners) listener.accept(event);
        return event.seq();
    }

    /**
     * The sequence number of the newest event, or 0 when nothing has been published.
     */
    public synchronized long lastSeq() {
        return lastSeq;
    }

    /**
     * Registers {@code listener} for all events after {@code afterSeq}.
     *
     * <p>Registration and the backlog snapshot are atomic, so no event is delivered twice or
     * missed between them.</p>
     */
    public synchronized @NotNull Subscription subscribe(long afterSeq, @NotNull Consumer<Event> listener) {
        long oldestRetained = retained.isEmpty() ? lastSeq + 1 : retained.peekFirst().seq();
        // A position ahead of the stream means the client last talked to a previous server run.
        boolean gap = afterSeq > lastSeq || afterSeq + 1 < oldestRetained;
        List<Event> backlog = new ArrayList<>();
        if (!gap) {
            for (Event event : retained) {
                if (event.seq() > afterSeq) backlog.add(event);
            }
        }
        listeners.add(listener);
        return new Subscription(List.copyOf(backlog), gap, () -> listeners.remove(listener));
    }
}
