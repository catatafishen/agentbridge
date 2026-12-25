package com.github.catatafishen.agentbridge.services.web;

import com.github.catatafishen.agentbridge.ui.ColorPair;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.awt.*;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The appearance API over real HTTP.
 */
class WebAppearanceRoutesTest {

    private Map<String, ColorPair> palette = Map.of();
    private HttpServer server;
    private HttpClient client;
    private String origin;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        new WebAppearanceRoutes(() -> palette).register(server::createContext);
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
    void eachRoleIsSentInBothThemesAsHexInOrder() throws Exception {
        Map<String, ColorPair> colours = new LinkedHashMap<>();
        colours.put("user", new ColorPair(new Color(0x28, 0x6B, 0xC0), new Color(86, 156, 214)));
        colours.put("edit", new ColorPair(new Color(0, 0, 0), new Color(255, 255, 255)));
        palette = colours;
        HttpResponse<String> response = send(request(WebAppearanceRoutes.APPEARANCE_PATH).GET());
        assertEquals(200, response.statusCode());
        JsonObject body = JsonParser.parseString(response.body()).getAsJsonObject();
        JsonObject light = body.getAsJsonObject("light");
        JsonObject dark = body.getAsJsonObject("dark");
        assertEquals(List.of("user", "edit"), List.copyOf(light.keySet()));
        assertEquals("#286bc0", light.get("user").getAsString());
        assertEquals("#569cd6", dark.get("user").getAsString());
        assertEquals("#000000", light.get("edit").getAsString());
        assertEquals("#ffffff", dark.get("edit").getAsString());
    }

    @Test
    void anEmptyPaletteSendsEmptyThemes() throws Exception {
        assertEquals("{\"light\":{},\"dark\":{}}", send(request(WebAppearanceRoutes.APPEARANCE_PATH).GET()).body());
    }

    @Test
    void hexIgnoresAlpha() {
        assertEquals("#0a0b0c", WebAppearanceRoutes.hex(new Color(10, 11, 12, 40)));
    }

    @Test
    void onlyGetIsAllowed() throws Exception {
        HttpResponse<String> response = send(request(WebAppearanceRoutes.APPEARANCE_PATH)
            .POST(HttpRequest.BodyPublishers.ofString("{}")));
        assertEquals(405, response.statusCode());
    }

    @Test
    void aLongerPathIsNotFound() throws Exception {
        assertEquals(404, send(request(WebAppearanceRoutes.APPEARANCE_PATH + "/x").GET()).statusCode());
    }
}
