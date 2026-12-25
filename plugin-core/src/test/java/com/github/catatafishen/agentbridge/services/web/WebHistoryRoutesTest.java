package com.github.catatafishen.agentbridge.services.web;

import com.github.catatafishen.agentbridge.bridge.EntryData;
import com.github.catatafishen.agentbridge.session.db.ConversationService;
import com.github.catatafishen.agentbridge.session.db.SessionSearch;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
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
import java.util.Set;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The History API over real HTTP, against a fake conversation database.
 */
class WebHistoryRoutesTest {

    private final List<SessionSearch.SessionSummary> sessions = new ArrayList<>();
    private final List<SessionSearch.Params> searches = new ArrayList<>();
    private Map<String, List<EntryData>> turnEntries = Map.of();
    private String currentSessionId;
    private final List<String> resumes = new ArrayList<>();
    private boolean agentConnected;
    private HttpServer server;
    private HttpClient client;
    private String origin;

    @BeforeEach
    void setUp() throws IOException {
        WebHistoryRoutes.Source source = new WebHistoryRoutes.Source() {
            @Override
            public @NotNull List<SessionSearch.SessionSummary> search(@NotNull SessionSearch.Params params) {
                searches.add(params);
                int from = Math.min(params.offset(), sessions.size());
                return sessions.subList(from, Math.min(sessions.size(), from + params.limit()));
            }

            @Override
            public ConversationService.@Nullable SessionRecord session(@NotNull String id) {
                return id.equals("s1") ? new ConversationService.SessionRecord("s1", "Claude Code", "", 10, 20, 2) : null;
            }

            @Override
            public @NotNull List<SessionSearch.TurnPreview> turns(@NotNull String sessionId) {
                return List.of(
                    new SessionSearch.TurnPreview("t1", "Fix the login test", 10, "main",
                        List.of(new SessionSearch.CommitRef("abc123", "Inject a clock")), 6, 2),
                    new SessionSearch.TurnPreview("t2", "Now the docs", 15, null, List.of(), 0, 0));
            }

            @Override
            public @NotNull List<EntryData> turnEntries(@NotNull String turnId) {
                return turnEntries.getOrDefault(turnId, List.of());
            }

            @Override
            public @NotNull List<String> branches() {
                return List.of("main", "fix/clock");
            }

            @Override
            public @Nullable String currentSessionId() {
                return currentSessionId;
            }
        };
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        WebHistoryRoutes.Resumer resumer = new WebHistoryRoutes.Resumer() {
            @Override
            public boolean agentConnected() {
                return agentConnected;
            }

            @Override
            public void resume(@NotNull String profileId, @NotNull String sessionId) {
                resumes.add(profileId + ":" + sessionId);
            }
        };
        new WebHistoryRoutes(source, resumer).register((path, handler) -> server.createContext(path, handler));
        server.start();
        origin = "http://127.0.0.1:" + server.getAddress().getPort();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private static SessionSearch.SessionSummary summary(String id, int commits) {
        List<SessionSearch.CommitRef> refs = IntStream.range(0, commits)
            .mapToObj(i -> new SessionSearch.CommitRef("hash" + i, "commit " + i)).toList();
        return new SessionSearch.SessionSummary(id, "Claude Code", "", "Prompt of " + id, null, 1, 2, 3, 4, 5,
            List.of("main"), Set.of(), refs);
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return client.send(HttpRequest.newBuilder(URI.create(origin + path)).GET().build(),
            HttpResponse.BodyHandlers.ofString());
    }

    private JsonObject getJson(String path) throws IOException, InterruptedException {
        HttpResponse<String> response = get(path);
        assertEquals(200, response.statusCode(), response.body());
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    @Test
    void aPageOfSessionsSaysWhetherMoreFollowAndMarksTheCurrentOne() throws Exception {
        for (int i = 0; i < WebHistoryRoutes.PAGE_SIZE + 1; i++) sessions.add(summary("s" + i, 0));
        currentSessionId = "s0";
        JsonObject body = getJson("/api/v1/history");
        JsonArray page = body.getAsJsonArray("sessions");
        assertEquals(WebHistoryRoutes.PAGE_SIZE, page.size());
        assertTrue(body.get("hasMore").getAsBoolean());
        assertTrue(page.get(0).getAsJsonObject().get("current").getAsBoolean());
        assertFalse(page.get(1).getAsJsonObject().get("current").getAsBoolean());
        assertEquals("Prompt of s0", page.get(0).getAsJsonObject().get("label").getAsString());
        assertEquals(List.of("main", "fix/clock"), body.getAsJsonArray("branches").asList().stream()
            .map(JsonElement::getAsString).toList());

        JsonObject last = getJson("/api/v1/history?offset=" + WebHistoryRoutes.PAGE_SIZE);
        assertEquals(1, last.getAsJsonArray("sessions").size());
        assertFalse(last.get("hasMore").getAsBoolean());
    }

    @Test
    void theSearchTextAndBranchArePassedToTheSearch() throws Exception {
        getJson("/api/v1/history?q=login%20test&branch=fix%2Fclock");
        SessionSearch.Params params = searches.getLast();
        assertEquals("login test", params.text());
        assertEquals("fix/clock", params.branch());
        assertEquals(WebHistoryRoutes.PAGE_SIZE + 1, params.limit());
    }

    @Test
    void aSessionListsOnlyItsNewestCommitsAndCountsThemAll() throws Exception {
        sessions.add(summary("s1", WebHistorySerializer.MAX_COMMITS + 3));
        JsonObject session = getJson("/api/v1/history").getAsJsonArray("sessions").get(0).getAsJsonObject();
        assertEquals(WebHistorySerializer.MAX_COMMITS, session.getAsJsonArray("commits").size());
        assertEquals(WebHistorySerializer.MAX_COMMITS + 3, session.get("commitCount").getAsInt());
        assertEquals("hash0", session.getAsJsonArray("commits").get(0).getAsJsonObject().get("hash").getAsString());
    }

    @Test
    void aBadOffsetIsRefused() throws Exception {
        assertEquals(400, get("/api/v1/history?offset=-3").statusCode());
        assertEquals(400, get("/api/v1/history?offset=many").statusCode());
    }

    @Test
    void aSessionPageHasItsTurnsAndIsNamedAfterItsFirstPrompt() throws Exception {
        JsonObject body = getJson("/api/v1/history/session?id=s1");
        assertEquals("Fix the login test", body.get("label").getAsString());
        JsonArray turns = body.getAsJsonArray("turns");
        assertEquals(2, turns.size());
        JsonObject first = turns.get(0).getAsJsonObject();
        assertEquals("main", first.get("branch").getAsString());
        assertEquals("Inject a clock", first.getAsJsonArray("commits").get(0).getAsJsonObject()
            .get("message").getAsString());
        assertNull(turns.get(1).getAsJsonObject().get("branch"));

        assertEquals(404, get("/api/v1/history/session?id=nope").statusCode());
        assertEquals(404, get("/api/v1/history/session").statusCode());
    }

    @Test
    void aTurnIsSentAsTranscriptEntries() throws Exception {
        turnEntries = Map.of("t1", List.of(
            new EntryData.Prompt("Fix the login test", "ts", null, "p1"),
            new EntryData.Text("Done.", "ts", "", "", "x1")));
        JsonObject body = getJson("/api/v1/history/turn?id=t1");
        JsonArray entries = body.getAsJsonArray("entries");
        assertEquals("prompt", entries.get(0).getAsJsonObject().get("type").getAsString());
        assertEquals("Done.", entries.get(1).getAsJsonObject().get("text").getAsString());
        assertFalse(body.get("truncated").getAsBoolean());

        assertEquals(404, get("/api/v1/history/turn?id=t9").statusCode());
    }

    @Test
    void aVeryLongTurnIsCut() throws Exception {
        List<EntryData> many = IntStream.range(0, WebHistorySerializer.MAX_TURN_ENTRIES + 5)
            .mapToObj(i -> (EntryData) new EntryData.Text("part " + i, "ts", "", "", "x" + i)).toList();
        turnEntries = Map.of("t1", many);
        JsonObject body = getJson("/api/v1/history/turn?id=t1");
        assertEquals(WebHistorySerializer.MAX_TURN_ENTRIES, body.getAsJsonArray("entries").size());
        assertTrue(body.get("truncated").getAsBoolean());
    }

    private HttpResponse<String> postResume(String json) throws IOException, InterruptedException {
        return client.send(HttpRequest.newBuilder(URI.create(origin + "/api/v1/history/resume"))
            .POST(HttpRequest.BodyPublishers.ofString(json)).header("Content-Type", "application/json").build(),
            HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void resumingASessionConnectsTheChosenAgent() throws Exception {
        assertEquals(202, postResume("{\"sessionId\":\"s1\",\"profileId\":\"claude\"}").statusCode());
        assertEquals(List.of("claude:s1"), resumes);
    }

    @Test
    void noSessionIsResumedWhileAnAgentIsConnected() throws Exception {
        agentConnected = true;
        HttpResponse<String> response = postResume("{\"sessionId\":\"s1\",\"profileId\":\"claude\"}");
        assertEquals(409, response.statusCode());
        assertTrue(response.body().contains("Disconnect"), response.body());
        assertTrue(resumes.isEmpty());
    }

    @Test
    void anUnknownSessionOrAMissingFieldIsNotResumed() throws Exception {
        assertEquals(404, postResume("{\"sessionId\":\"nope\",\"profileId\":\"claude\"}").statusCode());
        assertEquals(400, postResume("{\"sessionId\":\"s1\"}").statusCode());
        assertEquals(400, postResume("{\"profileId\":\"claude\",\"sessionId\":\"\"}").statusCode());
        assertTrue(resumes.isEmpty());
        assertEquals(405, get("/api/v1/history/resume").statusCode());
    }

    @Test
    void onlyReadsAreAnswered() throws Exception {
        HttpResponse<String> post = client.send(HttpRequest.newBuilder(URI.create(origin + "/api/v1/history"))
            .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(405, post.statusCode());
        assertEquals(404, get("/api/v1/history/elsewhere").statusCode());
    }
}
