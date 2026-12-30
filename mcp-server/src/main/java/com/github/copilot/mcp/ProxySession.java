package com.github.copilot.mcp;

/**
 * The {@code Mcp-Session-Id} the server handed the proxy on its latest {@code initialize}.
 *
 * <p>The request threads set it and read it on every request; the notification listener waits on
 * it, so it can open its event stream once a session exists and reopen it when the proxy
 * re-initializes after the old session expired.</p>
 */
final class ProxySession {

    private String id;

    synchronized String get() {
        return id;
    }

    synchronized void set(String sessionId) {
        if (sessionId == null || sessionId.isBlank() || sessionId.equals(id)) return;
        id = sessionId;
        notifyAll();
    }

    /**
     * Waits until there is a session id other than {@code excluded} (which may be null), or until
     * {@code timeoutMillis} has passed; 0 waits without a time limit.
     *
     * @return the current session id, which on timeout may still be null or {@code excluded}
     */
    synchronized String awaitOtherThan(String excluded, long timeoutMillis) throws InterruptedException {
        long deadline = timeoutMillis > 0 ? System.currentTimeMillis() + timeoutMillis : Long.MAX_VALUE;
        while (id == null || id.equals(excluded)) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) break;
            wait(timeoutMillis > 0 ? remaining : 0);
        }
        return id;
    }
}
