package com.github.catatafishen.agentbridge.services.web;

import com.github.catatafishen.agentbridge.psi.review.AgentEditSession.RevertGateAction;
import com.github.catatafishen.agentbridge.psi.review.ApprovalState;
import com.github.catatafishen.agentbridge.psi.review.ReviewItem;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exercises the Changes API over real HTTP, against a loopback server and a fake review session.
 */
class WebReviewRoutesTest {

    private static final String ROOT = "/project";

    private final FakeReview review = new FakeReview();
    private final WebEventBus events = new WebEventBus();
    private boolean serverRunning = true;
    private HttpServer server;
    private WebReviewRoutes routes;
    private HttpClient client;
    private String origin;

    @BeforeEach
    void setUp() throws IOException {
        review.items.add(item("src/Main.java", ReviewItem.Status.MODIFIED, "a\nb\nc\n"));
        review.items.add(item("src/Gone.java", ReviewItem.Status.DELETED, "old\n"));
        review.content.put(ROOT + "/src/Main.java", "a\nB\nc\n");
        // Actions run straight away instead of on the event dispatch thread.
        routes = new WebReviewRoutes(events, () -> serverRunning, review, Runnable::run);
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

    private static ReviewItem item(String relativePath, ReviewItem.Status status, String before) {
        return new ReviewItem(ROOT + "/" + relativePath, relativePath, status, before, ApprovalState.PENDING,
            1_700_000_000_000L, 1, 1);
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return client.send(HttpRequest.newBuilder(URI.create(origin + path)).GET().build(),
            HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String json) throws IOException, InterruptedException {
        return client.send(HttpRequest.newBuilder(URI.create(origin + path))
            .POST(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonObject json(HttpResponse<String> response) {
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    @Test
    void theSnapshotListsTheChangedFilesByRelativePathWithItsStreamPosition() throws Exception {
        events.publish("other", new JsonObject());
        JsonObject body = json(get("/api/v1/review"));
        assertEquals(1, body.get("seq").getAsLong());
        JsonObject first = body.getAsJsonArray("items").get(0).getAsJsonObject();
        assertEquals("src/Main.java", first.get("path").getAsString());
        assertEquals("modified", first.get("status").getAsString());
        assertFalse(first.get("approved").getAsBoolean());
        assertFalse(body.get("gateActive").getAsBoolean());
        assertFalse(body.toString().contains(ROOT), "absolute paths stay on the server");
    }

    @Test
    void theDiffOfAChangedFileComparesItsSnapshotWithItsCurrentText() throws Exception {
        JsonObject body = json(get("/api/v1/review/diff?path=src%2FMain.java"));
        assertEquals("[\" a\",\"-b\",\"+B\",\" c\"]",
            body.getAsJsonArray("hunks").get(0).getAsJsonObject().getAsJsonArray("lines").toString());
    }

    @Test
    void theWholeFileIsSentWhenAllContextIsAskedFor() throws Exception {
        JsonObject body = json(get("/api/v1/review/diff?path=src%2FMain.java&context=all"));
        assertEquals(1, body.getAsJsonArray("hunks").size());
        assertEquals(1, body.getAsJsonArray("hunks").get(0).getAsJsonObject().get("oldStart").getAsInt());
        assertEquals(3, body.get("oldLineCount").getAsInt());
        assertEquals(3, body.get("newLineCount").getAsInt());
    }

    @Test
    void theDiffOfADeletedFileShowsItsOldTextRemoved() throws Exception {
        JsonObject body = json(get("/api/v1/review/diff?path=src/Gone.java"));
        assertEquals("[\"-old\"]",
            body.getAsJsonArray("hunks").get(0).getAsJsonObject().getAsJsonArray("lines").toString());
    }

    @Test
    void noOtherFileCanBeReadThroughTheDiff() throws Exception {
        assertEquals(404, get("/api/v1/review/diff?path=../../etc/passwd").statusCode());
        assertEquals(404, get("/api/v1/review/diff?path=src/Other.java").statusCode());
        assertEquals(404, get("/api/v1/review/diff").statusCode());
    }

    @Test
    void approvingAChangedFileActsOnItsAbsolutePath() throws Exception {
        assertEquals(204, post("/api/v1/review/approve", "{\"path\":\"src/Main.java\"}").statusCode());
        assertEquals(204, post("/api/v1/review/unapprove", "{\"path\":\"src/Main.java\"}").statusCode());
        assertEquals(List.of("approve " + ROOT + "/src/Main.java", "unapprove " + ROOT + "/src/Main.java"), review.calls);
    }

    @Test
    void actingOnAFileTheAgentDidNotChangeIsRefused() throws Exception {
        assertEquals(404, post("/api/v1/review/approve", "{\"path\":\"src/Other.java\"}").statusCode());
        assertEquals(404, post("/api/v1/review/approve", "not json").statusCode());
        assertTrue(review.calls.isEmpty());
    }

    @Test
    void approveAllNeedsNoPath() throws Exception {
        assertEquals(204, post("/api/v1/review/approve-all", "{}").statusCode());
        assertEquals(List.of("approveAll"), review.calls);
    }

    @Test
    void eachRevertChoiceMapsToTheGateActionOfTheIdesRevertDialog() throws Exception {
        post("/api/v1/review/revert", "{\"path\":\"src/Main.java\",\"mode\":\"revert\",\"reason\":\"no\"}");
        post("/api/v1/review/revert", "{\"path\":\"src/Main.java\",\"mode\":\"continue\"}");
        post("/api/v1/review/revert", "{\"path\":\"src/Main.java\",\"mode\":\"send-now\"}");
        String path = ROOT + "/src/Main.java";
        assertEquals(List.of(
            "revert " + path + " no " + RevertGateAction.DEFAULT,
            "revert " + path + " null " + RevertGateAction.CONTINUE_REVIEWING,
            "revert " + path + " null " + RevertGateAction.SEND_NOW), review.calls);
    }

    @Test
    void aRevertWithAnUnknownChoiceOrAnOverlongReasonIsRefused() throws Exception {
        assertEquals(400, post("/api/v1/review/revert", "{\"path\":\"src/Main.java\",\"mode\":\"later\"}").statusCode());
        String reason = "x".repeat(WebReviewRoutes.MAX_REASON_LENGTH + 1);
        assertEquals(400, post("/api/v1/review/revert",
            "{\"path\":\"src/Main.java\",\"mode\":\"revert\",\"reason\":\"" + reason + "\"}").statusCode());
        assertTrue(review.calls.isEmpty());
    }

    @Test
    void readsAndActionsAnswerOnlyTheirOwnMethod() throws Exception {
        assertEquals(405, get("/api/v1/review/approve").statusCode());
        assertEquals(405, post("/api/v1/review", "{}").statusCode());
        assertEquals(404, get("/api/v1/review/elsewhere").statusCode());
    }

    @Test
    void changesArePublishedOnlyWhileTheServerRuns() {
        routes.publish();
        assertEquals(1, events.lastSeq());
        serverRunning = false;
        routes.publish();
        assertEquals(1, events.lastSeq());
    }

    @Test
    void aQueryParameterIsDecodedAndAMalformedOneMatchesNothing() {
        assertEquals("a/b c", WebHttp.queryParameter("x=1&path=a%2Fb+c", "path"));
        assertNull(WebHttp.queryParameter("path=%ZZ", "path"));
        assertEquals("", WebHttp.queryParameter("path", "path"));
        assertNull(WebHttp.queryParameter((String) null, "path"));
    }

    private static final class FakeReview implements WebReviewRoutes.Review {
        final List<ReviewItem> items = new ArrayList<>();
        final Map<String, String> content = new HashMap<>();
        final List<String> calls = new ArrayList<>();

        @Override
        public @NotNull List<ReviewItem> items() {
            return items;
        }

        @Override
        public boolean gateActive() {
            return false;
        }

        @Override
        public @Nullable String currentContent(@NotNull String absolutePath) {
            return content.get(absolutePath);
        }

        @Override
        public void approve(@NotNull String absolutePath) {
            calls.add("approve " + absolutePath);
        }

        @Override
        public void unapprove(@NotNull String absolutePath) {
            calls.add("unapprove " + absolutePath);
        }

        @Override
        public void approveAll() {
            calls.add("approveAll");
        }

        @Override
        public void revert(@NotNull String absolutePath, @Nullable String reason, @NotNull RevertGateAction action) {
            calls.add("revert " + absolutePath + " " + reason + " " + action);
        }
    }
}
