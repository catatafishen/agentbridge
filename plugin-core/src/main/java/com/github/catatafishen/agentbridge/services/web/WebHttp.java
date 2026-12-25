package com.github.catatafishen.agentbridge.services.web;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.function.Supplier;

/**
 * Request and response helpers shared by the routes of the redesigned web UI, so every response
 * carries the same security headers.
 */
final class WebHttp {

    static final String HTML = "text/html; charset=utf-8";
    static final String JSON = "application/json; charset=utf-8";

    /** Larger request bodies are refused; every action posts a few short fields. */
    static final int MAX_BODY_BYTES = 64 * 1024;

    private WebHttp() {
    }

    /** Answers 405 and returns {@code true} unless the request is a GET. */
    static boolean rejectUnlessGet(@NotNull HttpExchange exchange) throws IOException {
        return rejectUnless(exchange, "GET");
    }

    /** Answers 405 and returns {@code true} unless the request is a POST. */
    static boolean rejectUnlessPost(@NotNull HttpExchange exchange) throws IOException {
        return rejectUnless(exchange, "POST");
    }

    private static boolean rejectUnless(HttpExchange exchange, String method) throws IOException {
        if (method.equals(exchange.getRequestMethod())) return false;
        sendStatus(exchange, 405);
        return true;
    }

    /**
     * Serves a snapshot together with the stream position it corresponds to, so the browser can
     * apply exactly the events that follow it.
     */
    static void sendSnapshot(@NotNull HttpExchange exchange, @NotNull WebEventBus events,
                             @NotNull Supplier<JsonObject> snapshot) throws IOException {
        // Position first: a change published while the snapshot is built is then delivered again
        // as an event, which is harmless, rather than being skipped.
        long seq = events.lastSeq();
        JsonObject body = snapshot.get();
        body.addProperty("seq", seq);
        sendJson(exchange, 200, body);
    }

    static void sendJson(@NotNull HttpExchange exchange, int status, @NotNull JsonElement body) throws IOException {
        send(exchange, status, JSON, body.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** Answers with {@code {"error": message}}. */
    static void sendError(@NotNull HttpExchange exchange, int status, @NotNull String message) throws IOException {
        JsonObject body = new JsonObject();
        body.addProperty("error", message);
        sendJson(exchange, status, body);
    }

    static void sendStatus(@NotNull HttpExchange exchange, int status) throws IOException {
        exchange.sendResponseHeaders(status, -1);
        exchange.close();
    }

    static void send(@NotNull HttpExchange exchange, int status, @NotNull String contentType, byte @NotNull [] body)
        throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.getResponseHeaders().set("Referrer-Policy", WebRequestGuard.REFERRER_POLICY);
        if (HTML.equals(contentType)) {
            exchange.getResponseHeaders().set("Content-Security-Policy", WebAppRoutes.CONTENT_SECURITY_POLICY);
        }
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    /**
     * Reads the request body as a JSON object; {@code null} if it is too large or is not an
     * object.
     */
    static @Nullable JsonObject readJsonObject(@NotNull HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) return null;
        try {
            JsonElement json = JsonParser.parseString(new String(body, StandardCharsets.UTF_8));
            return json.isJsonObject() ? json.getAsJsonObject() : null;
        } catch (JsonParseException e) {
            return null;
        }
    }

    /** One decoded query parameter of the request, or {@code null}. */
    static @Nullable String queryParameter(@NotNull HttpExchange exchange, @NotNull String name) {
        return queryParameter(exchange.getRequestURI().getRawQuery(), name);
    }

    /** One decoded query parameter, or {@code null}; also {@code null} if it is malformed. */
    static @Nullable String queryParameter(@Nullable String rawQuery, @NotNull String name) {
        if (rawQuery == null) return null;
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            String key = eq < 0 ? pair : pair.substring(0, eq);
            if (!key.equals(name)) continue;
            String value = eq < 0 ? "" : pair.substring(eq + 1);
            try {
                return URLDecoder.decode(value, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                // Malformed percent-encoding: treated as absent, which every caller refuses.
                return null;
            }
        }
        return null;
    }

    /** A string field of a request body, or {@code null} if it is missing or not a string. */
    static @Nullable String stringField(@NotNull JsonObject body, @NotNull String name) {
        JsonElement value = body.get(name);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
            ? value.getAsString() : null;
    }
}
