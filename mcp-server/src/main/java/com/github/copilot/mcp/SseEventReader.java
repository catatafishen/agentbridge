package com.github.copilot.mcp;

import java.io.BufferedReader;
import java.io.IOException;
import java.util.function.Consumer;

/**
 * Reads a {@code text/event-stream} body and hands the data of each {@code message} event to a
 * consumer. Comment lines (keep-alives) and events of other types are skipped; a multi-line
 * {@code data} field is joined with newlines, as the SSE specification says.
 */
final class SseEventReader {

    private static final String DEFAULT_EVENT = "message";

    private SseEventReader() {
    }

    /**
     * Reads until the stream ends. Throws whatever the underlying reader throws.
     */
    static void readEvents(BufferedReader reader, Consumer<String> onMessage) throws IOException {
        String event = null;
        StringBuilder data = null;
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.isEmpty()) {
                if (data != null && (event == null || DEFAULT_EVENT.equals(event))) {
                    onMessage.accept(data.toString());
                }
                event = null;
                data = null;
            } else if (line.startsWith("data:")) {
                data = data == null ? new StringBuilder() : data.append('\n');
                data.append(fieldValue(line, "data:".length()));
            } else if (line.startsWith("event:")) {
                event = fieldValue(line, "event:".length());
            }
            // Anything else is a comment (":"), an id/retry field, or a field we do not use.
        }
    }

    /**
     * The field's value: what follows the colon, minus one leading space.
     */
    private static String fieldValue(String line, int valueStart) {
        return line.startsWith(" ", valueStart) ? line.substring(valueStart + 1) : line.substring(valueStart);
    }
}
