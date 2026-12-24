package com.github.catatafishen.agentbridge.services.web;

import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNull;

/**
 * Decides when a subscribed device gets a push notification, and what it carries.
 *
 * <p>The payload names only what happened ({@code {"kind": "question"}}), never details: push
 * payloads travel through the browser vendor's push service (Google FCM, Apple APNs, Mozilla
 * autopush), and a question, a tool call or a file path may be private. The service worker turns
 * the kind into text and the page loads the details from this server.</p>
 */
public final class WebNotifier {

    /**
     * What needs the user.
     */
    public enum Kind {
        /**
         * A tool call waits for permission.
         */
        PERMISSION("permission"),
        /**
         * The agent asked a question.
         */
        QUESTION("question"),
        /**
         * A turn ended.
         */
        DONE("done"),
        /**
         * Edits wait for review before the agent can go on.
         */
        REVIEW("review");

        private final String id;

        Kind(String id) {
            this.id = id;
        }

        public @NotNull String id() {
            return id;
        }
    }

    /**
     * Sends a payload to every subscribed device.
     */
    public interface Sender {
        /**
         * Whether any device is subscribed; nothing is built or sent otherwise.
         */
        boolean hasSubscribers();

        void send(@NotNull String payload);
    }

    private final Sender sender;
    private boolean running;

    public WebNotifier(@NotNull Sender sender) {
        this.sender = sender;
    }

    public void notify(@NotNull Kind kind) {
        if (sender.hasSubscribers()) sender.send(payload(kind));
    }

    /**
     * Reports whether a turn is running; a device is told when one ends.
     */
    public synchronized void runningChanged(boolean nowRunning) {
        boolean ended = running && !nowRunning;
        running = nowRunning;
        if (ended) notify(Kind.DONE);
    }

    static @NotNull String payload(@NotNull Kind kind) {
        JsonObject json = new JsonObject();
        json.addProperty("kind", kind.id());
        return json.toString();
    }
}
