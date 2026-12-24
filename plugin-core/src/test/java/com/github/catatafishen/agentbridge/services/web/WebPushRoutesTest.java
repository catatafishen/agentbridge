package com.github.catatafishen.agentbridge.services.web;

import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The push subscription API over real HTTP, against fake subscriptions.
 */
class WebPushRoutesTest {

    private static final String SUBSCRIPTION =
        "{\"endpoint\":\"https://push.example.com/abc\",\"keys\":{\"p256dh\":\"key1\",\"auth\":\"key2\"}}";

    private final List<String> calls = new ArrayList<>();
    private String publicKey = "BPublicKey";
    private HttpServer server;
    private HttpClient client;
    private String origin;

    @BeforeEach
    void setUp() throws IOException {
        WebPushRoutes.Subscriptions subscriptions = new WebPushRoutes.Subscriptions() {
            @Override
            public @Nullable String publicKey() {
                return publicKey;
            }

            @Override
            public void add(@NotNull String endpoint, @NotNull String p256dh, @NotNull String auth) {
                calls.add("add " + endpoint + " " + p256dh + " " + auth);
            }

            @Override
            public void remove(@NotNull String endpoint) {
                calls.add("remove " + endpoint);
            }
        };
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        new WebPushRoutes(subscriptions).register(server::createContext);
        server.start();
        origin = "http://127.0.0.1:" + server.getAddress().getPort();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return client.send(HttpRequest.newBuilder(URI.create(origin + path)).GET().build(),
            HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String json) throws IOException, InterruptedException {
        return client.send(HttpRequest.newBuilder(URI.create(origin + path))
                .POST(HttpRequest.BodyPublishers.ofString(json)).build(),
            HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void theKeyIsServedForSubscribing() throws Exception {
        HttpResponse<String> response = get(WebPushRoutes.PUSH_PATH);
        assertEquals(200, response.statusCode());
        assertEquals("BPublicKey",
            JsonParser.parseString(response.body()).getAsJsonObject().get("publicKey").getAsString());
    }

    @Test
    void withoutAKeyTheServerSaysPushIsUnavailable() throws Exception {
        publicKey = null;
        assertEquals(503, get(WebPushRoutes.PUSH_PATH).statusCode());
    }

    @Test
    void aBrowserSubscriptionIsStored() throws Exception {
        assertEquals(204, post(WebPushRoutes.SUBSCRIBE_PATH, SUBSCRIPTION).statusCode());
        assertEquals(List.of("add https://push.example.com/abc key1 key2"), calls);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"keys\":{\"p256dh\":\"key1\",\"auth\":\"key2\"}}",
        "{\"endpoint\":\"https://push.example.com/abc\"}",
        "{\"endpoint\":\"https://push.example.com/abc\",\"keys\":{\"p256dh\":\"key1\"}}",
        "{\"endpoint\":\"https://push.example.com/abc\",\"keys\":{\"auth\":\"key2\"}}",
        "{\"endpoint\":\"http://push.example.com/abc\",\"keys\":{\"p256dh\":\"key1\",\"auth\":\"key2\"}}",
        "not json"
    })
    void anIncompleteOrInsecureSubscriptionIsRefused(String body) throws Exception {
        assertEquals(400, post(WebPushRoutes.SUBSCRIBE_PATH, body).statusCode());
        assertTrue(calls.isEmpty());
    }

    @Test
    void unsubscribingForgetsTheEndpoint() throws Exception {
        assertEquals(204, post(WebPushRoutes.UNSUBSCRIBE_PATH, "{\"endpoint\":\"https://push.example.com/abc\"}")
            .statusCode());
        assertEquals(400, post(WebPushRoutes.UNSUBSCRIBE_PATH, "{}").statusCode());
        assertEquals(List.of("remove https://push.example.com/abc"), calls);
    }

    @Test
    void wrongMethodsAndUnknownPathsAreRefused() throws Exception {
        assertEquals(405, post(WebPushRoutes.PUSH_PATH, "{}").statusCode());
        assertEquals(405, get(WebPushRoutes.SUBSCRIBE_PATH).statusCode());
        assertEquals(404, get(WebPushRoutes.PUSH_PATH + "/other").statusCode());
    }
}
