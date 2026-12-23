package com.github.catatafishen.agentbridge.services.web;

import com.github.catatafishen.agentbridge.services.LiveToolCallEntry;
import com.github.catatafishen.agentbridge.services.hooks.HookStageResult;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Activity API over real HTTP, and how tool-call changes are batched into events.
 */
class WebActivityRoutesTest {

    private final List<LiveToolCallEntry> calls = new ArrayList<>();
    private final List<Runnable> scheduled = new ArrayList<>();
    private final WebEventBus events = new WebEventBus();
    private boolean serverRunning = true;
    private Path sessionDirectory;
    private WebActivityRoutes routes;
    private HttpServer server;
    private HttpClient client;
    private String origin;

    @TempDir
    Path temp;

    @BeforeEach
    void setUp() throws IOException {
        WebActivityRoutes.Source source = new WebActivityRoutes.Source() {
            @Override
            public @NotNull List<LiveToolCallEntry> toolCalls() {
                return List.copyOf(calls);
            }

            @Override
            public @Nullable Path sessionDirectory() {
                return sessionDirectory;
            }
        };
        // Batches run when the test says so, not after a delay.
        routes = new WebActivityRoutes(events, () -> serverRunning, source, (task, delay) -> scheduled.add(task));
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        routes.register((path, handler) -> server.createContext(path, handler));
        server.start();
        origin = "http://127.0.0.1:" + server.getAddress().getPort();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private static LiveToolCallEntry started(String tool) {
        return LiveToolCallEntry.started(tool, "Run " + tool, "{\"q\":1}", null, "read", false);
    }

    private void runBatches() {
        List<Runnable> due = List.copyOf(scheduled);
        scheduled.clear();
        due.forEach(Runnable::run);
    }

    /**
     * The data of every event published so far.
     */
    private List<JsonObject> published() {
        return events.subscribe(0, event -> {
        }).backlog().stream().map(event -> JsonParser.parseString(event.data()).getAsJsonObject()).toList();
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return client.send(HttpRequest.newBuilder(URI.create(origin + path)).GET().build(),
            HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void changesWithinOneBatchArePublishedOnce() {
        calls.add(started("read_file"));
        routes.toolCallsChanged();
        calls.add(started("search_text"));
        routes.toolCallsChanged();
        assertEquals(1, scheduled.size());
        runBatches();
        assertEquals(1, published().size());
        assertEquals(2, published().getFirst().getAsJsonArray("tools").size());
    }

    @Test
    void onlyTheCallsThatChangedAreSentAgain() {
        LiveToolCallEntry first = started("read_file");
        calls.add(first);
        calls.add(started("search_text"));
        routes.toolCallsChanged();
        runBatches();

        calls.set(0, first.completed("ok", 12, true));
        routes.toolCallsChanged();
        runBatches();

        JsonObject second = published().get(1);
        assertFalse(second.get("replace").getAsBoolean());
        JsonArray tools = second.getAsJsonArray("tools");
        assertEquals(1, tools.size());
        assertEquals("complete", tools.get(0).getAsJsonObject().get("status").getAsString());
    }

    @Test
    void aClearedListReplacesWhatTheBrowserHolds() {
        calls.add(started("read_file"));
        routes.toolCallsChanged();
        runBatches();

        calls.clear();
        calls.add(started("git_status"));
        routes.toolCallsChanged();
        runBatches();

        JsonObject replaced = published().get(1);
        assertTrue(replaced.get("replace").getAsBoolean());
        assertEquals(1, replaced.getAsJsonArray("tools").size());
    }

    @Test
    void nothingIsPublishedWhileTheServerIsStoppedOrNothingChanged() {
        serverRunning = false;
        calls.add(started("read_file"));
        routes.toolCallsChanged();
        assertTrue(scheduled.isEmpty());

        serverRunning = true;
        routes.toolCallsChanged();
        runBatches();
        routes.toolCallsChanged();
        runBatches();
        assertEquals(1, published().size());
    }

    @Test
    void theSnapshotListsTheCallsWithoutTheirInputOrOutput() throws Exception {
        calls.add(started("read_file"));
        events.publish("other", new JsonObject());
        JsonObject body = JsonParser.parseString(get("/api/v1/activity").body()).getAsJsonObject();
        assertEquals(1, body.get("seq").getAsLong());
        JsonObject call = body.getAsJsonArray("tools").get(0).getAsJsonObject();
        assertEquals("read_file", call.get("tool").getAsString());
        assertEquals("running", call.get("status").getAsString());
        assertFalse(call.has("input"));
    }

    @Test
    void oneCallIsFetchedInFullByItsId() throws Exception {
        LiveToolCallEntry call = started("read_file").completed("contents", 5, false)
            .withHookStages(List.of(new HookStageResult("pre", "check.sh", "allowed", 3, null)));
        calls.add(call);
        JsonObject body = JsonParser.parseString(get("/api/v1/activity/tool?id=" + call.callId()).body())
            .getAsJsonObject();
        assertEquals("contents", body.get("output").getAsString());
        assertEquals("failed", body.get("status").getAsString());
        assertEquals("check.sh", body.getAsJsonArray("hookStages").get(0).getAsJsonObject().get("script").getAsString());

        assertEquals(404, get("/api/v1/activity/tool?id=999999999").statusCode());
        assertEquals(404, get("/api/v1/activity/tool?id=abc").statusCode());
        assertEquals(404, get("/api/v1/activity/tool").statusCode());
    }

    @Test
    void theSessionShowsThePlanWithItsProgressAndTheFileNames() throws Exception {
        sessionDirectory = temp;
        Files.writeString(temp.resolve("plan.md"), "# Plan\n- [x] read\n- [ ] fix\n");
        Files.writeString(temp.resolve("notes.txt"), "secret notes");
        JsonObject body = JsonParser.parseString(get("/api/v1/activity/session").body()).getAsJsonObject();
        assertTrue(body.get("available").getAsBoolean());
        JsonObject plan = body.getAsJsonObject("plan");
        assertEquals(1, plan.get("done").getAsInt());
        assertEquals(2, plan.get("total").getAsInt());
        assertEquals(List.of("notes.txt", "plan.md"), body.getAsJsonArray("files").asList().stream()
            .map(file -> file.getAsJsonObject().get("path").getAsString()).toList());
        assertFalse(body.toString().contains("secret notes"), "file contents are never sent");
    }

    @Test
    void withoutASessionThereIsNothingToShow() throws Exception {
        JsonObject body = JsonParser.parseString(get("/api/v1/activity/session").body()).getAsJsonObject();
        assertFalse(body.get("available").getAsBoolean());
        assertFalse(body.has("plan"));
    }

    @Test
    void onlyReadsAreAnswered() throws Exception {
        HttpResponse<String> post = client.send(HttpRequest.newBuilder(URI.create(origin + "/api/v1/activity"))
            .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(405, post.statusCode());
        assertEquals(404, get("/api/v1/activity/elsewhere").statusCode());
    }
}
