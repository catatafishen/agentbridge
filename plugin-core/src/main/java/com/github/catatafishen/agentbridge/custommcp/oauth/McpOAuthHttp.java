package com.github.catatafishen.agentbridge.custommcp.oauth;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;

/**
 * The few HTTP calls the OAuth flow makes: metadata GETs, the registration POST and token POSTs.
 * Every call returns the status and body instead of throwing on an error status, because discovery
 * probes several URLs and treats a 404 as "try the next one".
 */
final class McpOAuthHttp {

    private static final int HTTP_TIMEOUT_MS = 10_000;
    private static final String CONTENT_TYPE = "Content-Type";
    private static final int MAX_SNIPPET = 300;

    private McpOAuthHttp() {
    }

    /**
     * Status code and body of a response; the body is empty when the server sent none.
     */
    record Response(int status, @NotNull String body) {
        boolean isSuccess() {
            return status >= 200 && status < 300;
        }

        /**
         * The body cut to a length that fits in a log line or an error message.
         */
        @NotNull
        String snippet() {
            return body.length() > MAX_SNIPPET ? body.substring(0, MAX_SNIPPET) + "…" : body;
        }
    }

    @NotNull
    static Response get(@NotNull String url) throws IOException {
        return send(url, "GET", null, null);
    }

    @NotNull
    static Response postForm(@NotNull String url, @NotNull String formBody) throws IOException {
        return send(url, "POST", "application/x-www-form-urlencoded", formBody);
    }

    @NotNull
    static Response postJson(@NotNull String url, @NotNull String json) throws IOException {
        return send(url, "POST", "application/json", json);
    }

    @NotNull
    private static Response send(
        @NotNull String url,
        @NotNull String method,
        @Nullable String contentType,
        @Nullable String body
    ) throws IOException {
        HttpURLConnection conn = open(url);
        try {
            conn.setRequestMethod(method);
            conn.setConnectTimeout(HTTP_TIMEOUT_MS);
            conn.setReadTimeout(HTTP_TIMEOUT_MS);
            conn.setRequestProperty("Accept", "application/json");
            if (body != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty(CONTENT_TYPE, contentType);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.getBytes(StandardCharsets.UTF_8));
                }
            }
            int status = conn.getResponseCode();
            InputStream stream = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (stream == null) return new Response(status, "");
            try (stream) {
                return new Response(status, new String(stream.readAllBytes(), StandardCharsets.UTF_8));
            }
        } finally {
            conn.disconnect();
        }
    }

    @NotNull
    private static HttpURLConnection open(@NotNull String url) throws IOException {
        try {
            return (HttpURLConnection) URI.create(url).toURL().openConnection();
        } catch (IllegalArgumentException e) {
            throw new IOException("Malformed URL: " + url, e);
        }
    }
}
