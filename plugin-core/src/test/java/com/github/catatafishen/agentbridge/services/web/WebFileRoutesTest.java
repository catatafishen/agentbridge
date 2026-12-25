package com.github.catatafishen.agentbridge.services.web;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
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
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Browsing and searching the project's files over real HTTP.
 */
class WebFileRoutesTest {

    private static WebFileRoutes.Entry file(String path) {
        return new WebFileRoutes.Entry(path.substring(path.lastIndexOf('/') + 1), path, false);
    }

    private static WebFileRoutes.Entry folder(String path) {
        return new WebFileRoutes.Entry(path.substring(path.lastIndexOf('/') + 1), path, true);
    }

    private Map<String, List<WebFileRoutes.Entry>> folders = Map.of(
        "", List.of(file("build.gradle"), folder("src"), file("README.md"), folder("docs")),
        "src", List.of(file("src/Main.java")));
    private List<WebFileRoutes.Entry> found = List.of(file("src/Main.java"));
    private boolean indexing;
    private final List<String> queries = new ArrayList<>();
    private HttpServer server;
    private HttpClient client;
    private String origin;

    @BeforeEach
    void setUp() throws IOException {
        WebFileRoutes routes = new WebFileRoutes(new WebFileRoutes.Source() {
            @Override
            public @NotNull String rootName() {
                return "demo";
            }

            @Override
            public @Nullable List<WebFileRoutes.Entry> children(@NotNull String dir) {
                return folders.get(dir);
            }

            @Override
            public @Nullable List<WebFileRoutes.Entry> search(@NotNull String query, int limit) {
                queries.add(query);
                return indexing ? null : found;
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

    private HttpResponse<String> get(String pathAndQuery) throws IOException, InterruptedException {
        return client.send(HttpRequest.newBuilder(URI.create(origin + pathAndQuery)).GET().build(),
            HttpResponse.BodyHandlers.ofString());
    }

    private static JsonObject json(HttpResponse<String> response) {
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    private static List<String> names(JsonArray entries) {
        List<String> names = new ArrayList<>();
        entries.forEach(entry -> names.add(entry.getAsJsonObject().get("name").getAsString()));
        return names;
    }

    @Test
    void theProjectFolderListsFoldersFirstThenFilesByName() throws Exception {
        JsonObject body = json(get(WebFileRoutes.LIST_PATH));
        assertEquals("demo", body.get("root").getAsString());
        assertEquals("", body.get("dir").getAsString());
        assertEquals(List.of("docs", "src", "build.gradle", "README.md"), names(body.getAsJsonArray("entries")));
        assertFalse(body.get("truncated").getAsBoolean());
    }

    @Test
    void aSubfolderIsListedByItsPathWithOrWithoutATrailingSlash() throws Exception {
        JsonObject body = json(get(WebFileRoutes.LIST_PATH + "?dir=src%2F"));
        assertEquals("src", body.get("dir").getAsString());
        JsonObject main = body.getAsJsonArray("entries").get(0).getAsJsonObject();
        assertEquals("src/Main.java", main.get("path").getAsString());
        assertFalse(main.get("directory").getAsBoolean());
    }

    @Test
    void aPathThatCouldLeaveTheProjectOrIsNoFolderIsNotFound() throws Exception {
        for (String dir : List.of("..", "src/..", "/etc", "src//x", "src%5C..", "nope")) {
            assertEquals(404, get(WebFileRoutes.LIST_PATH + "?dir=" + dir).statusCode(), dir);
        }
    }

    @Test
    void aLongFolderIsCutShort() throws Exception {
        folders = Map.of("", IntStream.range(0, WebFileRoutes.MAX_ENTRIES + 1)
            .mapToObj(i -> file("f" + i)).toList());
        JsonObject body = json(get(WebFileRoutes.LIST_PATH));
        assertEquals(WebFileRoutes.MAX_ENTRIES, body.getAsJsonArray("entries").size());
        assertTrue(body.get("truncated").getAsBoolean());
    }

    @Test
    void aSearchSendsTheMatchesTrimmedAndCapped() throws Exception {
        found = IntStream.range(0, WebFileRoutes.MAX_RESULTS + 5).mapToObj(i -> file("f" + i)).toList();
        JsonObject body = json(get(WebFileRoutes.SEARCH_PATH + "?q=%20main%20"));
        assertEquals("main", body.get("query").getAsString());
        assertEquals(List.of("main"), queries);
        assertEquals(WebFileRoutes.MAX_RESULTS, body.getAsJsonArray("results").size());
    }

    @Test
    void aSearchNeedsTextAndSaysWhenTheIdeIsIndexing() throws Exception {
        assertEquals(400, get(WebFileRoutes.SEARCH_PATH + "?q=%20").statusCode());
        indexing = true;
        HttpResponse<String> response = get(WebFileRoutes.SEARCH_PATH + "?q=main");
        assertEquals(503, response.statusCode());
        assertTrue(json(response).get("error").getAsString().contains("indexing"));
    }

    @Test
    void onlyGetIsAllowedAndOtherPathsAreNotFound() throws Exception {
        HttpResponse<String> post = client.send(HttpRequest.newBuilder(URI.create(origin + WebFileRoutes.LIST_PATH))
            .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(405, post.statusCode());
        assertEquals(404, get(WebFileRoutes.LIST_PATH + "/other").statusCode());
    }

    @Test
    void pathsAreNormalizedOrRefused() {
        assertEquals("", WebFileRoutes.normalize(""));
        assertEquals("", WebFileRoutes.normalize("/"));
        assertEquals("a/b", WebFileRoutes.normalize("a/b/"));
        assertNull(WebFileRoutes.normalize("/a"));
        assertNull(WebFileRoutes.normalize("a/./b"));
        assertNull(WebFileRoutes.normalize("a\\b"));
        assertNull(WebFileRoutes.normalize("a\0b"));
    }
}
