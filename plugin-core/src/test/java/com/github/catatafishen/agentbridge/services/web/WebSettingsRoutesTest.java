package com.github.catatafishen.agentbridge.services.web;

import com.github.catatafishen.agentbridge.bridge.SessionOption;
import com.github.catatafishen.agentbridge.session.SessionOptionChoices;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Settings API over real HTTP, against a fake agent.
 */
class WebSettingsRoutesTest {

    private static final SessionOption EFFORT = SessionOption.perModel("effort", "Effort",
        List.of("", "low", "high"), Map.of("high", "High effort"));

    private final Map<String, String> current = new HashMap<>(Map.of("effort", ""));
    private final List<String> selected = new ArrayList<>();
    private List<SessionOption> options = List.of(EFFORT);
    private HttpServer server;
    private HttpClient client;
    private String origin;

    @BeforeEach
    void setUp() throws IOException {
        WebSettingsRoutes.Source source = new WebSettingsRoutes.Source() {
            @Override
            public @NotNull List<SessionOptionChoices.Choice> sessionOptions() {
                return options.stream()
                    .map(option -> new SessionOptionChoices.Choice(option, current.getOrDefault(option.key(), "")))
                    .toList();
            }

            @Override
            public void selectSessionOption(@NotNull SessionOption option, @NotNull String value) {
                selected.add(option.key() + "=" + value);
                current.put(option.key(), value);
            }
        };
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        new WebSettingsRoutes(source).register(server::createContext);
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

    private HttpResponse<String> post(String json) throws IOException, InterruptedException {
        return client.send(HttpRequest.newBuilder(URI.create(origin + WebSettingsRoutes.OPTIONS_PATH))
                .POST(HttpRequest.BodyPublishers.ofString(json)).build(),
            HttpResponse.BodyHandlers.ofString());
    }

    private static JsonObject firstOption(HttpResponse<String> response) {
        assertEquals(200, response.statusCode(), response.body());
        return JsonParser.parseString(response.body()).getAsJsonObject().getAsJsonArray("options")
            .get(0).getAsJsonObject();
    }

    @Test
    void theOptionsListTheirValuesWithLabelsAndTheOneInEffect() throws Exception {
        JsonObject effort = firstOption(get(WebSettingsRoutes.OPTIONS_PATH));
        assertEquals("effort", effort.get("key").getAsString());
        assertEquals("Effort", effort.get("label").getAsString());
        assertEquals("", effort.get("current").getAsString());
        JsonArray values = effort.getAsJsonArray("values");
        assertEquals("Default", values.get(0).getAsJsonObject().get("label").getAsString());
        assertEquals("Low", values.get(1).getAsJsonObject().get("label").getAsString());
        assertEquals("High effort", values.get(2).getAsJsonObject().get("label").getAsString());
    }

    @Test
    void withoutAnAgentThereAreNoOptions() throws Exception {
        options = List.of();
        HttpResponse<String> response = get(WebSettingsRoutes.OPTIONS_PATH);
        assertEquals("{\"options\":[]}", response.body());
    }

    @Test
    void pickingAValueAppliesItAndAnswersWithTheNewState() throws Exception {
        JsonObject effort = firstOption(post("{\"key\":\"effort\",\"value\":\"high\"}"));
        assertEquals(List.of("effort=high"), selected);
        assertEquals("high", effort.get("current").getAsString());
    }

    @Test
    void anUnknownOptionOrAValueItDoesNotOfferIsRefused() throws Exception {
        assertEquals(404, post("{\"key\":\"mode\",\"value\":\"plan\"}").statusCode());
        assertEquals(400, post("{\"key\":\"effort\",\"value\":\"max\"}").statusCode());
        assertEquals(400, post("{\"key\":\"effort\"}").statusCode());
        assertEquals(400, post("not json").statusCode());
        assertTrue(selected.isEmpty());
    }

    @Test
    void onlyTheOptionsPathAndItsMethodsAreAnswered() throws Exception {
        HttpResponse<String> delete = client.send(HttpRequest.newBuilder(
                URI.create(origin + WebSettingsRoutes.OPTIONS_PATH)).DELETE().build(),
            HttpResponse.BodyHandlers.ofString());
        assertEquals(405, delete.statusCode());
        assertEquals(404, get(WebSettingsRoutes.OPTIONS_PATH + "/more").statusCode());
    }
}
