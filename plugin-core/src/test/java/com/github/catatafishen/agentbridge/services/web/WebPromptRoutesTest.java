package com.github.catatafishen.agentbridge.services.web;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Uploading attachments and sending prompts over real HTTP.
 */
class WebPromptRoutesTest {

    @TempDir
    Path dir;
    private final List<WebPromptRoutes.Prompt> sent = new ArrayList<>();
    private final Set<String> projectFiles = Set.of("src/Main.java", "README.md");
    private WebPromptRoutes routes;
    private HttpServer server;
    private HttpClient client;
    private String origin;

    @BeforeEach
    void setUp() throws IOException {
        routes = new WebPromptRoutes(new WebPromptRoutes.Host() {
            @Override
            public @NotNull Path attachmentDirectory() {
                return dir;
            }

            @Override
            public boolean isProjectFile(@NotNull String path) {
                return projectFiles.contains(path);
            }

            @Override
            public void send(@NotNull WebPromptRoutes.Prompt prompt) {
                sent.add(prompt);
            }
        });
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        routes.register(server::createContext);
        server.start();
        origin = "http://127.0.0.1:" + server.getAddress().getPort();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private HttpResponse<String> upload(String name, byte[] bytes) throws IOException, InterruptedException {
        String query = name == null ? "" : "?name=" + URLEncoder.encode(name, StandardCharsets.UTF_8);
        return client.send(HttpRequest.newBuilder(URI.create(origin + WebPromptRoutes.ATTACHMENTS_PATH + query))
            .POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> prompt(String json) throws IOException, InterruptedException {
        return client.send(HttpRequest.newBuilder(URI.create(origin + WebPromptRoutes.PROMPT_PATH))
            .POST(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonObject json(HttpResponse<String> response) {
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    @Test
    void anUploadIsSavedAndNamedAndAnImageIsMarkedSo() throws Exception {
        byte[] bytes = {1, 2, 3};
        HttpResponse<String> response = upload("my photo.png", bytes);
        assertEquals(201, response.statusCode(), response.body());
        JsonObject body = json(response);
        assertEquals("my_photo.png", body.get("name").getAsString());
        assertTrue(body.get("image").getAsBoolean());
        assertArrayEquals(bytes, Files.readAllBytes(dir.resolve("my_photo.png")));
        assertFalse(json(upload("notes.txt", bytes)).get("image").getAsBoolean());
    }

    @Test
    void anUploadWithTheSameNameDoesNotOverwriteTheFirst() throws Exception {
        upload("shot.png", new byte[]{1});
        assertEquals("shot-1.png", json(upload("shot.png", new byte[]{2})).get("name").getAsString());
        assertArrayEquals(new byte[]{1}, Files.readAllBytes(dir.resolve("shot.png")));
    }

    @Test
    void anUploadNeedsANameAndMustNotBeTooLarge() throws Exception {
        assertEquals(400, upload(null, new byte[]{1}).statusCode());
        assertEquals(413, upload("big.bin", new byte[WebPromptRoutes.MAX_BYTES + 1]).statusCode());
        try (var files = Files.list(dir)) {
            assertEquals(0, files.count());
        }
    }

    @Test
    void aPromptCarriesItsAttachmentsInTheOrderGiven() throws Exception {
        String first = json(upload("a.png", new byte[]{1})).get("id").getAsString();
        String second = json(upload("b.txt", new byte[]{2})).get("id").getAsString();
        HttpResponse<String> response = prompt("{\"text\":\"look\",\"attachments\":[\"" + second + "\",\"" + first + "\"]}");
        assertEquals(204, response.statusCode(), response.body());
        assertEquals(1, sent.size());
        assertEquals("look", sent.getFirst().text());
        assertEquals(List.of("b.txt", "a.png"), sent.getFirst().attachments().stream()
            .map(WebPromptRoutes.Attachment::name).toList());
    }

    @Test
    void aPromptWithoutAttachmentsSendsNone() throws Exception {
        assertEquals(204, prompt("{\"text\":\"hi\"}").statusCode());
        assertEquals(List.of(), sent.getFirst().attachments());
        assertEquals(List.of(), sent.getFirst().files());
    }

    @Test
    void aPromptReferencesProjectFilesInOrderEachOnce() throws Exception {
        HttpResponse<String> response =
            prompt("{\"text\":\"see\",\"files\":[\"README.md\",\"src/Main.java\",\"README.md\"]}");
        assertEquals(204, response.statusCode(), response.body());
        assertEquals(List.of("README.md", "src/Main.java"), sent.getFirst().files());
    }

    @Test
    void aFileThatIsNotInTheProjectRefusesThePromptAndKeepsItsUploads() throws Exception {
        String id = json(upload("a.png", new byte[]{1})).get("id").getAsString();
        HttpResponse<String> response = prompt("{\"text\":\"x\",\"attachments\":[\"" + id
            + "\"],\"files\":[\"src/Main.java\",\"../secret\"]}");
        assertEquals(404, response.statusCode());
        assertTrue(json(response).get("error").getAsString().contains("../secret"));
        assertTrue(sent.isEmpty());
        assertEquals(204, prompt("{\"text\":\"x\",\"attachments\":[\"" + id + "\"]}").statusCode());
    }

    @Test
    void anAttachmentGoesWithOnePromptOnly() throws Exception {
        String id = json(upload("a.png", new byte[]{1})).get("id").getAsString();
        assertEquals(204, prompt("{\"text\":\"one\",\"attachments\":[\"" + id + "\"]}").statusCode());
        assertEquals(410, prompt("{\"text\":\"two\",\"attachments\":[\"" + id + "\"]}").statusCode());
        assertEquals(1, sent.size());
    }

    @Test
    void anUnknownAttachmentRefusesThePromptAndKeepsTheOthersWaiting() throws Exception {
        String id = json(upload("a.png", new byte[]{1})).get("id").getAsString();
        HttpResponse<String> response = prompt("{\"text\":\"x\",\"attachments\":[\"" + id + "\",\"gone\"]}");
        assertEquals(410, response.statusCode());
        assertTrue(json(response).get("error").getAsString().contains("Attach it again"));
        assertTrue(sent.isEmpty());
        List<WebPromptRoutes.Attachment> stillWaiting = routes.take(List.of(id));
        assertEquals(1, stillWaiting == null ? 0 : stillWaiting.size());
    }

    @Test
    void aPromptNeedsTextAndAListOfIds() throws Exception {
        assertEquals(400, prompt("{\"text\":\"  \"}").statusCode());
        assertEquals(400, prompt("{\"text\":\"x\",\"attachments\":\"a\"}").statusCode());
        assertEquals(400, prompt("{\"text\":\"x\",\"attachments\":[1]}").statusCode());
        assertEquals(400, prompt("{\"text\":\"x\",\"files\":\"README.md\"}").statusCode());
        assertEquals(400, prompt("not json").statusCode());
        assertTrue(sent.isEmpty());
    }

    @Test
    void onlyTheNewestUploadsWait() throws Exception {
        String oldest = routes.save("first.bin", new byte[]{0}).id();
        for (int i = 0; i < WebPromptRoutes.MAX_PENDING; i++) routes.save("f" + i + ".bin", new byte[]{1});
        assertNull(routes.take(List.of(oldest)));
        assertTrue(Files.exists(dir.resolve("first.bin")));
    }

    @Test
    void onlyPostIsAllowedAndLongerPathsAreNotFound() throws Exception {
        HttpResponse<String> get = client.send(HttpRequest.newBuilder(URI.create(origin + WebPromptRoutes.PROMPT_PATH))
            .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(405, get.statusCode());
        HttpResponse<String> longer = client.send(HttpRequest.newBuilder(
                URI.create(origin + WebPromptRoutes.ATTACHMENTS_PATH + "/x")).POST(HttpRequest.BodyPublishers.noBody())
            .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(404, longer.statusCode());
    }
}
