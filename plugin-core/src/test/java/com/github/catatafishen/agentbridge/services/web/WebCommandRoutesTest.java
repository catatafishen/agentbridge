package com.github.catatafishen.agentbridge.services.web;

import com.github.catatafishen.agentbridge.client.BuiltInSlashCommands;
import com.github.catatafishen.agentbridge.client.SlashCommandInfo;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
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
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The slash command API over real HTTP.
 */
class WebCommandRoutesTest {

    private List<SlashCommandInfo> commands = List.of();
    private HttpServer server;
    private HttpClient client;
    private String origin;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        new WebCommandRoutes(() -> commands).register(server::createContext);
        server.start();
        origin = "http://127.0.0.1:" + server.getAddress().getPort();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws IOException, InterruptedException {
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(origin + path));
    }

    @Test
    void theCommandsAreListedWithTheirDescriptionsInOrder() throws Exception {
        commands = BuiltInSlashCommands.withAgentCommands(List.of(new SlashCommandInfo("/compact", "Shrink the context")));
        HttpResponse<String> response = send(request(WebCommandRoutes.COMMANDS_PATH).GET());
        assertEquals(200, response.statusCode());
        JsonArray list = JsonParser.parseString(response.body()).getAsJsonObject().getAsJsonArray("commands");
        assertEquals(3, list.size());
        assertEquals(BuiltInSlashCommands.SESSION_RESTART, list.get(0).getAsJsonObject().get("name").getAsString());
        JsonObject compact = list.get(2).getAsJsonObject();
        assertEquals("/compact", compact.get("name").getAsString());
        assertEquals("Shrink the context", compact.get("description").getAsString());
    }

    @Test
    void withoutAnAgentThereAreNoCommands() throws Exception {
        assertEquals("{\"commands\":[]}", send(request(WebCommandRoutes.COMMANDS_PATH).GET()).body());
    }

    @Test
    void aMissingDescriptionIsEmptyAndANamelessCommandIsLeftOut() {
        JsonArray list = WebCommandRoutes.toJson(Arrays.asList(
            new SlashCommandInfo("/plan", null), new SlashCommandInfo(" ", "nameless"),
            new SlashCommandInfo(null, "nameless"), null)).getAsJsonArray("commands");
        assertEquals(1, list.size());
        assertEquals("", list.get(0).getAsJsonObject().get("description").getAsString());
    }

    @Test
    void onlyGetIsAllowed() throws Exception {
        HttpResponse<String> response = send(request(WebCommandRoutes.COMMANDS_PATH)
            .POST(HttpRequest.BodyPublishers.ofString("{}")));
        assertEquals(405, response.statusCode());
    }

    @Test
    void aLongerPathIsNotFound() throws Exception {
        assertEquals(404, send(request(WebCommandRoutes.COMMANDS_PATH + "/x").GET()).statusCode());
    }
}
