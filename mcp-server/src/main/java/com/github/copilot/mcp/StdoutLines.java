package com.github.copilot.mcp;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

/**
 * Writes newline-delimited JSON-RPC messages to the agent. Responses come from the stdin loop and the
 * request threads, notifications from the listener thread; one lock keeps their lines from interleaving.
 */
final class StdoutLines {

    private static final Object LOCK = new Object();

    private StdoutLines() {
    }

    @SuppressWarnings("java:S106") // System.out is intentional — MCP stdio transport is stdout
    static void write(String message) throws IOException {
        write(System.out, message);
    }

    static void write(PrintStream out, String message) throws IOException {
        synchronized (LOCK) {
            out.write(message.getBytes(StandardCharsets.UTF_8));
            out.write('\n');
            out.flush();
            if (out.checkError()) throw new IOException("stdout is closed");
        }
    }
}
