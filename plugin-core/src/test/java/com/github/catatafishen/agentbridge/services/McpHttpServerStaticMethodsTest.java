package com.github.catatafishen.agentbridge.services;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.openapi.project.Project;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.ScheduledExecutorService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Tests for static helper methods in {@link McpHttpServer}.
 */
class McpHttpServerStaticMethodsTest {

    // ── truncateForLog (private, via reflection) ───────────

    private static Method truncateForLog;

    @BeforeAll
    static void setup() throws Exception {
        truncateForLog = McpHttpServer.class.getDeclaredMethod("truncateForLog", String.class);
        truncateForLog.setAccessible(true);
    }

    private String callTruncateForLog(String s) throws Exception {
        return (String) truncateForLog.invoke(null, s);
    }

    @Test
    void nullReturnsNull() throws Exception {
        assertNull(callTruncateForLog(null));
    }

    @Test
    void emptyStringUnchanged() throws Exception {
        assertEquals("", callTruncateForLog(""));
    }

    @Test
    void shortStringUnchanged() throws Exception {
        assertEquals("hello", callTruncateForLog("hello"));
    }

    @Test
    void exactlyAtLimitUnchanged() throws Exception {
        String atLimit = "x".repeat(2000);
        assertEquals(atLimit, callTruncateForLog(atLimit));
    }

    @Test
    void overLimitTruncatesWithSuffix() throws Exception {
        String overLimit = "a".repeat(2500);
        String result = callTruncateForLog(overLimit);
        assertTrue(result.startsWith("a".repeat(2000)));
        assertTrue(result.contains("[truncated 500 chars]"));
    }

    @Test
    void truncationCountIsAccurate() throws Exception {
        String input = "b".repeat(3000);
        String result = callTruncateForLog(input);
        assertTrue(result.contains("[truncated 1000 chars]"));
    }

    @Test
    void onePastLimitTruncates() throws Exception {
        String input = "c".repeat(2001);
        String result = callTruncateForLog(input);
        assertTrue(result.contains("[truncated 1 chars]"));
        assertTrue(result.startsWith("c".repeat(2000)));
    }

    @Test
    void initializeResultRequiresAValidObjectResult() {
        assertFalse(McpHttpServer.containsInitializeResult(null));
        assertFalse(McpHttpServer.containsInitializeResult("{broken"));
        assertFalse(McpHttpServer.containsInitializeResult("[]"));
        assertFalse(McpHttpServer.containsInitializeResult("{}"));
        assertFalse(McpHttpServer.containsInitializeResult("{\"result\":[]}"));
        assertFalse(McpHttpServer.containsInitializeResult(
            "{\"result\":{},\"error\":{\"code\":-32603}}"));
        assertTrue(McpHttpServer.containsInitializeResult("{\"result\":{}}"));
    }

    // ── buildJsonRpcErrorResponse ──────────────────────────

    @Nested
    class BuildJsonRpcErrorResponseTest {

        @Test
        void basicStructure() {
            String json = McpHttpServer.buildJsonRpcErrorResponse(-32600, "Invalid Request");
            JsonObject parsed = JsonParser.parseString(json).getAsJsonObject();

            assertEquals("2.0", parsed.get("jsonrpc").getAsString());
            assertTrue(parsed.has("error"));
            JsonObject error = parsed.getAsJsonObject("error");
            assertEquals(-32600, error.get("code").getAsInt());
            assertEquals("Invalid Request", error.get("message").getAsString());
        }

        @Test
        void internalErrorCode() {
            String json = McpHttpServer.buildJsonRpcErrorResponse(-32603, "Internal error: NPE");
            JsonObject parsed = JsonParser.parseString(json).getAsJsonObject();

            assertEquals("2.0", parsed.get("jsonrpc").getAsString());
            JsonObject error = parsed.getAsJsonObject("error");
            assertEquals(-32603, error.get("code").getAsInt());
            assertEquals("Internal error: NPE", error.get("message").getAsString());
        }

        @Test
        void specialCharactersInMessageAreEscaped() {
            String msg = "Error with \"quotes\" and \\ backslash and newline\n";
            String json = McpHttpServer.buildJsonRpcErrorResponse(-32000, msg);
            // Gson handles JSON escaping; the result should be valid JSON
            JsonObject parsed = JsonParser.parseString(json).getAsJsonObject();
            assertEquals(msg, parsed.getAsJsonObject("error").get("message").getAsString());
        }

        @Test
        void emptyMessage() {
            String json = McpHttpServer.buildJsonRpcErrorResponse(-32600, "");
            JsonObject parsed = JsonParser.parseString(json).getAsJsonObject();
            assertEquals("", parsed.getAsJsonObject("error").get("message").getAsString());
        }

        @Test
        void noIdFieldPresent() {
            String json = McpHttpServer.buildJsonRpcErrorResponse(-32600, "test");
            JsonObject parsed = JsonParser.parseString(json).getAsJsonObject();
            assertFalse(parsed.has("id"), "Error response should not include 'id' field");
        }

        @Test
        void parseNotFoundCode() {
            String json = McpHttpServer.buildJsonRpcErrorResponse(-32601, "Method not found");
            JsonObject error = JsonParser.parseString(json).getAsJsonObject().getAsJsonObject("error");
            assertEquals(-32601, error.get("code").getAsInt());
        }
    }

    // ── Streamable HTTP session ownership ─────────────────

    @Nested
    class TransportSessionResolutionTest {

        @Test
        void initializePublishesSessionOnlyWithInitializeResult() throws Exception {
            McpHttpServer server = new McpHttpServer(mock(Project.class));
            Headers requestHeaders = new Headers();
            Headers responseHeaders = new Headers();
            HttpExchange exchange = exchange(requestHeaders, responseHeaders,
                new ByteArrayOutputStream());

            McpHttpServer.HttpOwnerResolution resolution = server.resolveHttpOwner(exchange,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}");
            assertNotNull(resolution);
            String sessionId = resolution.newSessionId();

            assertNotNull(sessionId);
            assertEquals(McpHttpServer.HttpOwnerKind.INITIALIZE, resolution.kind());
            assertEquals("http:" + sessionId, resolution.ownerKey());
            assertNull(responseHeaders.getFirst(McpHttpServer.MCP_SESSION_ID_HEADER));

            assertTrue(server.completeInitialization(exchange, resolution,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}"));
            assertEquals(sessionId,
                responseHeaders.getFirst(McpHttpServer.MCP_SESSION_ID_HEADER));

            requestHeaders.set(McpHttpServer.MCP_SESSION_ID_HEADER, sessionId);
            McpHttpServer.HttpOwnerResolution established = server.resolveHttpOwner(exchange,
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
            assertNotNull(established);
            assertEquals(McpHttpServer.HttpOwnerKind.ESTABLISHED, established.kind());
            assertEquals(resolution.ownerKey(), established.ownerKey());
            assertNull(established.newSessionId());
        }

        @Test
        void failedInitializeDoesNotPublishOrRetainSession() throws Exception {
            Project project = mock(Project.class);
            AgentTabTracker tracker = mock(AgentTabTracker.class);
            when(project.getService(AgentTabTracker.class)).thenReturn(tracker);
            McpHttpServer server = new McpHttpServer(project);
            Headers requestHeaders = new Headers();
            Headers responseHeaders = new Headers();
            HttpExchange exchange = exchange(requestHeaders, responseHeaders,
                new ByteArrayOutputStream());

            McpHttpServer.HttpOwnerResolution resolution = server.resolveHttpOwner(exchange,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}");
            assertNotNull(resolution);
            assertFalse(server.completeInitialization(exchange, resolution,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":-32602}}"));
            assertNull(responseHeaders.getFirst(McpHttpServer.MCP_SESSION_ID_HEADER));
            verify(tracker).closeOwnedTerminalTabs(resolution.ownerKey());

            requestHeaders.set(McpHttpServer.MCP_SESSION_ID_HEADER, resolution.newSessionId());
            assertNull(server.resolveHttpOwner(exchange,
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}"));
        }

        @Test
        void establishedRequestWithoutSessionIsRejected() throws Exception {
            McpHttpServer server = new McpHttpServer(mock(Project.class));
            ByteArrayOutputStream responseBody = new ByteArrayOutputStream();
            HttpExchange exchange = exchange(new Headers(), new Headers(), responseBody);

            assertNull(server.resolveHttpOwner(exchange,
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}"));

            verify(exchange).sendResponseHeaders(eq(400), anyLong());
            JsonObject response = JsonParser.parseString(
                responseBody.toString(java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
            assertTrue(response.getAsJsonObject("error").get("message").getAsString()
                .contains(McpHttpServer.MCP_SESSION_ID_HEADER));

            Headers blankHeaders = new Headers();
            blankHeaders.set(McpHttpServer.MCP_SESSION_ID_HEADER, "   ");
            HttpExchange blank = exchange(blankHeaders, new Headers(),
                new ByteArrayOutputStream());
            assertNull(server.resolveHttpOwner(blank,
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}"));
            verify(blank).sendResponseHeaders(eq(400), anyLong());
        }

        @Test
        void malformedJsonUsesAnUnscopedProtocolErrorOwner() throws Exception {
            McpHttpServer server = new McpHttpServer(mock(Project.class));
            HttpExchange exchange = exchange(new Headers(), new Headers(),
                new ByteArrayOutputStream());

            McpHttpServer.HttpOwnerResolution owner =
                server.resolveHttpOwner(exchange, "{broken");

            assertNotNull(owner);
            assertEquals(McpHttpServer.HttpOwnerKind.INVALID, owner.kind());
            assertNull(owner.ownerKey());
            assertNull(owner.newSessionId());
            assertTrue(server.completeInitialization(exchange, owner, null));
        }

        @Test
        void unknownSessionIsRejected() throws Exception {
            McpHttpServer server = new McpHttpServer(mock(Project.class));
            Headers requestHeaders = new Headers();
            requestHeaders.set(McpHttpServer.MCP_SESSION_ID_HEADER, "unknown");
            HttpExchange exchange = exchange(requestHeaders, new Headers(),
                new ByteArrayOutputStream());

            assertNull(server.resolveHttpOwner(exchange,
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}"));

            verify(exchange).sendResponseHeaders(eq(404), anyLong());
        }

        @Test
        void unknownSessionWithConnectedAgentTriggersAutoReconnect() throws Exception {
            Project project = mock(Project.class);
            ActiveAgentManager agentManager = mock(ActiveAgentManager.class);
            when(project.getService(ActiveAgentManager.class)).thenReturn(agentManager);
            when(agentManager.isConnected()).thenReturn(true);
            when(agentManager.getAgentGeneration()).thenReturn(7L);
            McpHttpServer server = new McpHttpServer(project);
            // Run the reconnect synchronously so the assertions below are deterministic —
            // the real app-wide executor's scheduling latency is unpredictable when many
            // tests share the same JVM.
            server.setReconnectExecutorForTest(Runnable::run);
            // A session of the running agent process that this server issued and then retired.
            String retiredId = issueAndRetireSession(server, 7L);
            Headers requestHeaders = new Headers();
            requestHeaders.set(McpHttpServer.MCP_SESSION_ID_HEADER, retiredId);
            HttpExchange exchange = exchange(requestHeaders, new Headers(),
                new ByteArrayOutputStream());

            assertNull(server.resolveHttpOwner(exchange,
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}"));

            verify(agentManager).restart();

            // A second expired-session request within the cooldown window must not trigger
            // a second restart — otherwise a burst of failed tool calls from the same dying
            // agent would thrash restart() repeatedly.
            HttpExchange secondExchange = exchange(requestHeaders, new Headers(),
                new ByteArrayOutputStream());
            assertNull(server.resolveHttpOwner(secondExchange,
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}"));
            verify(agentManager, times(1)).restart();
        }

        /**
         * Regression: a session ID this server never issued (stale from before an IDE restart,
         * or held by another client such as a leftover CLI process) used to restart the active
         * agent, killing its running turn and dropping in-flight tool results.
         */
        @Test
        void sessionNeverIssuedByThisServerDoesNotRestartActiveAgent() throws Exception {
            Project project = mock(Project.class);
            ActiveAgentManager agentManager = mock(ActiveAgentManager.class);
            when(project.getService(ActiveAgentManager.class)).thenReturn(agentManager);
            when(agentManager.isConnected()).thenReturn(true);
            McpHttpServer server = new McpHttpServer(project);
            server.setReconnectExecutorForTest(Runnable::run);
            Headers requestHeaders = new Headers();
            requestHeaders.set(McpHttpServer.MCP_SESSION_ID_HEADER, "stale-from-other-client");
            HttpExchange exchange = exchange(requestHeaders, new Headers(),
                new ByteArrayOutputStream());

            assertNull(server.resolveHttpOwner(exchange,
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}"));

            verify(exchange).sendResponseHeaders(eq(404), anyLong());
            verify(agentManager, never()).restart();
        }

        @Test
        void shouldAutoReconnectOnlyForRetiredSessionOfTheRunningAgentProcess() {
            // never issued by this server -> never restart
            assertFalse(McpHttpServer.shouldAutoReconnect(null, 5, false));
            // retired session of the running agent process -> restart
            assertTrue(McpHttpServer.shouldAutoReconnect(5L, 5, false));
            // retired session with no recorded generation -> not restartable
            assertFalse(McpHttpServer.shouldAutoReconnect(McpSessionRegistry.NO_GENERATION, 5, false));
            // no agent manager (current generation unknown) must not match an unrecorded session
            assertFalse(McpHttpServer.shouldAutoReconnect(
                McpSessionRegistry.NO_GENERATION, McpSessionRegistry.NO_GENERATION, false));
            // session of an earlier agent process -> leave the running agent alone
            assertFalse(McpHttpServer.shouldAutoReconnect(4L, 5, false));
            // other requests in flight would be dropped by a restart
            assertFalse(McpHttpServer.shouldAutoReconnect(5L, 5, true));
        }

        /**
         * Review finding: a client name is caller-supplied, so a second client claiming the active
         * agent's name must not be able to restart it. Only the generation counts.
         */
        @Test
        void sessionFromAnEarlierAgentProcessDoesNotRestartTheRunningAgent() throws Exception {
            Project project = mock(Project.class);
            ActiveAgentManager agentManager = mock(ActiveAgentManager.class);
            when(project.getService(ActiveAgentManager.class)).thenReturn(agentManager);
            when(agentManager.isConnected()).thenReturn(true);
            when(agentManager.getAgentGeneration()).thenReturn(8L);
            McpHttpServer server = new McpHttpServer(project);
            server.setReconnectExecutorForTest(Runnable::run);
            String retiredId = issueAndRetireSession(server, 7L);
            Headers requestHeaders = new Headers();
            requestHeaders.set(McpHttpServer.MCP_SESSION_ID_HEADER, retiredId);

            assertNull(server.resolveHttpOwner(exchange(requestHeaders, new Headers(),
                new ByteArrayOutputStream()), "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}"));

            verify(agentManager, never()).restart();
        }

        private String issueAndRetireSession(McpHttpServer server, long generation) throws Exception {
            java.lang.reflect.Field field = McpHttpServer.class.getDeclaredField("httpSessions");
            field.setAccessible(true);
            McpSessionRegistry registry = (McpSessionRegistry) field.get(server);
            String id = registry.openSession(0);
            assertNotNull(id);
            registry.recordGeneration(id, generation);
            assertTrue(registry.closeSession(id));
            return id;
        }

        /**
         * Review finding: the restart must be atomic with request admission. While a tool
         * request holds the shared side of the gate, the queued restart must be skipped.
         */
        @Test
        void restartIsSkippedWhileARequestHoldsTheGate() throws Exception {
            Project project = mock(Project.class);
            ActiveAgentManager agentManager = mock(ActiveAgentManager.class);
            when(project.getService(ActiveAgentManager.class)).thenReturn(agentManager);
            when(agentManager.isConnected()).thenReturn(true);
            when(agentManager.getAgentGeneration()).thenReturn(7L);
            McpHttpServer server = new McpHttpServer(project);
            java.util.List<Runnable> queued = new java.util.ArrayList<>();
            server.setReconnectExecutorForTest(queued::add);
            String retiredId = issueAndRetireSession(server, 7L);
            Headers requestHeaders = new Headers();
            requestHeaders.set(McpHttpServer.MCP_SESSION_ID_HEADER, retiredId);
            assertNull(server.resolveHttpOwner(exchange(requestHeaders, new Headers(),
                    new ByteArrayOutputStream()),
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}"));
            assertEquals(1, queued.size(), "restart is queued, not yet run");

            java.lang.reflect.Field gateField = McpHttpServer.class.getDeclaredField("restartGate");
            gateField.setAccessible(true);
            var gate = (java.util.concurrent.locks.ReentrantReadWriteLock) gateField.get(server);
            // A tool request arrives after the check but before the queued restart runs.
            gate.readLock().lock();
            try {
                queued.get(0).run();
            } finally {
                gate.readLock().unlock();
            }

            verify(agentManager, never()).restart();
        }

        @Test
        void unknownSessionWithDisconnectedAgentDoesNotAutoReconnect() throws Exception {
            Project project = mock(Project.class);
            ActiveAgentManager agentManager = mock(ActiveAgentManager.class);
            when(project.getService(ActiveAgentManager.class)).thenReturn(agentManager);
            when(agentManager.isConnected()).thenReturn(false);
            McpHttpServer server = new McpHttpServer(project);
            server.setReconnectExecutorForTest(Runnable::run);
            Headers requestHeaders = new Headers();
            requestHeaders.set(McpHttpServer.MCP_SESSION_ID_HEADER, "unknown");
            HttpExchange exchange = exchange(requestHeaders, new Headers(),
                new ByteArrayOutputStream());

            assertNull(server.resolveHttpOwner(exchange,
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}"));

            verify(agentManager, never()).restart();
        }

        @Test
        void optionsRequestPublishesCorsContract() throws Exception {
            McpHttpServer server = new McpHttpServer(mock(Project.class));
            Headers responseHeaders = new Headers();
            HttpExchange exchange = exchange(new Headers(), responseHeaders,
                new ByteArrayOutputStream());
            when(exchange.getRequestMethod()).thenReturn("OPTIONS");

            invokePrivate(server, "handleMcp", new Class<?>[]{HttpExchange.class}, exchange);

            assertEquals("*", responseHeaders.getFirst("Access-Control-Allow-Origin"));
            assertEquals("GET, POST, DELETE, OPTIONS",
                responseHeaders.getFirst("Access-Control-Allow-Methods"));
            assertTrue(responseHeaders.getFirst("Access-Control-Allow-Headers")
                .contains(McpHttpServer.MCP_SESSION_ID_HEADER));
            assertEquals(McpHttpServer.MCP_SESSION_ID_HEADER,
                responseHeaders.getFirst("Access-Control-Expose-Headers"));
            verify(exchange).sendResponseHeaders(204, -1);
            verify(exchange).close();
        }

        @Test
        void unsupportedHttpMethodIsRejected() throws Exception {
            McpHttpServer server = new McpHttpServer(mock(Project.class));
            HttpExchange exchange = exchange(new Headers(), new Headers(),
                new ByteArrayOutputStream());
            when(exchange.getRequestMethod()).thenReturn("PUT");

            invokePrivate(server, "handleMcp", new Class<?>[]{HttpExchange.class}, exchange);

            verify(exchange).sendResponseHeaders(405, -1);
            verify(exchange).close();
        }

        @Test
        void deleteRequiresAnEstablishedSession() throws Exception {
            McpHttpServer server = new McpHttpServer(mock(Project.class));
            ByteArrayOutputStream missingBody = new ByteArrayOutputStream();
            HttpExchange missing = exchange(new Headers(), new Headers(), missingBody);
            when(missing.getRequestMethod()).thenReturn("DELETE");

            invokePrivate(server, "handleMcp", new Class<?>[]{HttpExchange.class}, missing);

            verify(missing).sendResponseHeaders(eq(400), anyLong());
            assertTrue(missingBody.toString(java.nio.charset.StandardCharsets.UTF_8)
                .contains(McpHttpServer.MCP_SESSION_ID_HEADER));

            Headers unknownHeaders = new Headers();
            unknownHeaders.set(McpHttpServer.MCP_SESSION_ID_HEADER, "unknown");
            HttpExchange unknown = exchange(unknownHeaders, new Headers(),
                new ByteArrayOutputStream());
            when(unknown.getRequestMethod()).thenReturn("DELETE");

            invokePrivate(server, "handleMcp", new Class<?>[]{HttpExchange.class}, unknown);

            verify(unknown).sendResponseHeaders(eq(404), anyLong());
        }

        @Test
        void notificationStreamRequiresAnEventStreamAcceptAndAnOpenSession() throws Exception {
            McpHttpServer server = new McpHttpServer(mock(Project.class));

            HttpExchange noAccept = exchange(new Headers(), new Headers(), new ByteArrayOutputStream());
            when(noAccept.getRequestMethod()).thenReturn("GET");
            invokePrivate(server, "handleMcp", new Class<?>[]{HttpExchange.class}, noAccept);
            verify(noAccept).sendResponseHeaders(eq(406), anyLong());

            Headers missingHeaders = new Headers();
            missingHeaders.set("Accept", "text/event-stream");
            HttpExchange missing = exchange(missingHeaders, new Headers(), new ByteArrayOutputStream());
            when(missing.getRequestMethod()).thenReturn("GET");
            invokePrivate(server, "handleMcp", new Class<?>[]{HttpExchange.class}, missing);
            verify(missing).sendResponseHeaders(eq(400), anyLong());

            Headers unknownHeaders = new Headers();
            unknownHeaders.set("Accept", "text/event-stream");
            unknownHeaders.set(McpHttpServer.MCP_SESSION_ID_HEADER, "unknown");
            HttpExchange unknown = exchange(unknownHeaders, new Headers(), new ByteArrayOutputStream());
            when(unknown.getRequestMethod()).thenReturn("GET");
            invokePrivate(server, "handleMcp", new Class<?>[]{HttpExchange.class}, unknown);
            verify(unknown).sendResponseHeaders(eq(404), anyLong());
        }

        @Test
        void deletingTheSessionEndsItsNotificationStream() throws Exception {
            Project project = mock(Project.class);
            AgentTabTracker tracker = mock(AgentTabTracker.class);
            when(project.getService(AgentTabTracker.class)).thenReturn(tracker);
            McpHttpServer server = new McpHttpServer(project);
            HttpExchange initialize = exchange(new Headers(), new Headers(), new ByteArrayOutputStream());
            McpHttpServer.HttpOwnerResolution owner = server.resolveHttpOwner(initialize,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}");
            assertNotNull(owner);
            assertTrue(server.completeInitialization(initialize, owner, "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}"));

            Headers streamHeaders = new Headers();
            streamHeaders.set("Accept", "text/event-stream");
            streamHeaders.set(McpHttpServer.MCP_SESSION_ID_HEADER, owner.newSessionId());
            HttpExchange stream = exchange(streamHeaders, new Headers(), new ByteArrayOutputStream());
            when(stream.getRequestMethod()).thenReturn("GET");
            java.util.concurrent.CompletableFuture<Void> served = java.util.concurrent.CompletableFuture.runAsync(() -> {
                try {
                    invokePrivate(server, "handleMcp", new Class<?>[]{HttpExchange.class}, stream);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            java.lang.reflect.Field field = McpHttpServer.class.getDeclaredField("notificationStreams");
            field.setAccessible(true);
            McpNotificationStreams streams = (McpNotificationStreams) field.get(server);
            assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), () -> {
                while (streams.size() == 0) Thread.onSpinWait();
            });
            verify(stream).sendResponseHeaders(200, 0);

            Headers deleteHeaders = new Headers();
            deleteHeaders.set(McpHttpServer.MCP_SESSION_ID_HEADER, owner.newSessionId());
            HttpExchange delete = exchange(deleteHeaders, new Headers(), new ByteArrayOutputStream());
            when(delete.getRequestMethod()).thenReturn("DELETE");
            invokePrivate(server, "handleMcp", new Class<?>[]{HttpExchange.class}, delete);

            served.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(0, streams.size());
        }

        @Test
        void deleteClosesOnlyTheSessionOwnerResources() throws Exception {
            Project project = mock(Project.class);
            AgentTabTracker tracker = mock(AgentTabTracker.class);
            when(project.getService(AgentTabTracker.class)).thenReturn(tracker);
            McpHttpServer server = new McpHttpServer(project);
            HttpExchange initialize = exchange(new Headers(), new Headers(),
                new ByteArrayOutputStream());
            McpHttpServer.HttpOwnerResolution owner = server.resolveHttpOwner(initialize,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}");
            assertNotNull(owner);
            assertTrue(server.completeInitialization(initialize, owner,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}"));

            Headers deleteHeaders = new Headers();
            deleteHeaders.set(McpHttpServer.MCP_SESSION_ID_HEADER, owner.newSessionId());
            HttpExchange delete = exchange(deleteHeaders, new Headers(),
                new ByteArrayOutputStream());
            when(delete.getRequestMethod()).thenReturn("DELETE");

            invokePrivate(server, "handleMcp", new Class<?>[]{HttpExchange.class}, delete);

            verify(tracker).closeOwnedTerminalTabs(owner.ownerKey());
            verify(delete).sendResponseHeaders(204, -1);
            verify(delete).close();
        }

        @Test
        void requestCompletionReleasesResourcesWhenSessionClosedMidCall() throws Exception {
            Project project = mock(Project.class);
            AgentTabTracker tracker = mock(AgentTabTracker.class);
            when(project.getService(AgentTabTracker.class)).thenReturn(tracker);
            McpHttpServer server = new McpHttpServer(project);
            HttpExchange initialize = exchange(new Headers(), new Headers(),
                new ByteArrayOutputStream());
            McpHttpServer.HttpOwnerResolution owner = server.resolveHttpOwner(initialize,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}");
            assertNotNull(owner);
            assertTrue(server.completeInitialization(initialize, owner,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}"));

            invokePrivate(server, "finishHttpRequest", new Class<?>[]{String.class},
                owner.ownerKey());
            verifyNoInteractions(tracker);

            Headers deleteHeaders = new Headers();
            deleteHeaders.set(McpHttpServer.MCP_SESSION_ID_HEADER, owner.newSessionId());
            HttpExchange delete = exchange(deleteHeaders, new Headers(),
                new ByteArrayOutputStream());
            invokePrivate(server, "handleSessionDelete", new Class<?>[]{HttpExchange.class},
                delete);
            clearInvocations(tracker);

            invokePrivate(server, "finishHttpRequest", new Class<?>[]{String.class},
                owner.ownerKey());
            verify(tracker).closeOwnedTerminalTabs(owner.ownerKey());

            clearInvocations(tracker);
            invokePrivate(server, "finishHttpRequest", new Class<?>[]{String.class},
                "sse:foreign");
            verifyNoInteractions(tracker);
        }

        @Test
        void cleanupExecutorStartsAndStopsWithoutLeakingAThread() throws Exception {
            McpHttpServer server = new McpHttpServer(mock(Project.class));

            invokePrivate(server, "startHttpSessionCleanup", new Class<?>[0]);
            Field field = McpHttpServer.class.getDeclaredField("sessionCleanupExecutor");
            field.setAccessible(true);
            ScheduledExecutorService executor = (ScheduledExecutorService) field.get(server);
            assertNotNull(executor);
            assertFalse(executor.isShutdown());

            invokePrivate(server, "closeExpiredHttpSessions", new Class<?>[0]);
            invokePrivate(server, "stopHttpSessionCleanup", new Class<?>[0]);

            assertTrue(executor.isShutdown());
            assertNull(field.get(server));
            invokePrivate(server, "stopHttpSessionCleanup", new Class<?>[0]);
        }

        @Test
        void serverShutdownDrainsEveryHttpSessionOwner() throws Exception {
            Project project = mock(Project.class);
            AgentTabTracker tracker = mock(AgentTabTracker.class);
            when(project.getServiceIfCreated(AgentTabTracker.class)).thenReturn(tracker);
            McpHttpServer server = new McpHttpServer(project);
            Headers requestHeaders = new Headers();
            HttpExchange exchange = exchange(requestHeaders, new Headers(),
                new ByteArrayOutputStream());
            McpHttpServer.HttpOwnerResolution first = server.resolveHttpOwner(exchange,
                "{\"method\":\"initialize\"}");
            McpHttpServer.HttpOwnerResolution second = server.resolveHttpOwner(exchange,
                "{\"method\":\"initialize\"}");
            assertNotNull(first);
            assertNotNull(second);

            invokePrivate(server, "closeAllHttpSessions", new Class<?>[0]);

            verify(tracker).closeOwnedTerminalTabs(first.ownerKey());
            verify(tracker).closeOwnedTerminalTabs(second.ownerKey());
            requestHeaders.set(McpHttpServer.MCP_SESSION_ID_HEADER, first.newSessionId());
            assertNull(server.resolveHttpOwner(exchange,
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}"));
            verify(exchange).sendResponseHeaders(eq(404), anyLong());
        }

        private HttpExchange exchange(
            Headers requestHeaders,
            Headers responseHeaders,
            ByteArrayOutputStream responseBody
        ) {
            HttpExchange exchange = mock(HttpExchange.class);
            when(exchange.getRequestHeaders()).thenReturn(requestHeaders);
            when(exchange.getResponseHeaders()).thenReturn(responseHeaders);
            when(exchange.getResponseBody()).thenReturn(responseBody);
            return exchange;
        }
    }

    private static Object invokePrivate(
        Object target,
        String name,
        Class<?>[] parameterTypes,
        Object... args
    ) throws Exception {
        Method method = target.getClass().getDeclaredMethod(name, parameterTypes);
        method.setAccessible(true);
        return method.invoke(target, args);
    }

    // ── buildHealthResponse ────────────────────────────────

    @Nested
    class BuildHealthResponseTest {

        @Test
        void runningWithSseTransport() {
            String json = McpHttpServer.buildHealthResponse(true, "SSE", "my-project");
            JsonObject parsed = JsonParser.parseString(json).getAsJsonObject();
            assertEquals("ok", parsed.get("status").getAsString());
            assertEquals("SSE", parsed.get("transport").getAsString());
            assertEquals("my-project", parsed.get("project").getAsString());
            assertEquals("agentbridge", parsed.get("server").getAsString());
            assertNotNull(parsed.get("version").getAsString());
        }

        @Test
        void stoppedWithNoneTransport() {
            String json = McpHttpServer.buildHealthResponse(false, "none", "test-project");
            JsonObject parsed = JsonParser.parseString(json).getAsJsonObject();
            assertEquals("stopped", parsed.get("status").getAsString());
            assertEquals("none", parsed.get("transport").getAsString());
            assertEquals("test-project", parsed.get("project").getAsString());
            assertEquals("agentbridge", parsed.get("server").getAsString());
        }

        @Test
        void runningWithStreamableHttpTransport() {
            String json = McpHttpServer.buildHealthResponse(true, "STREAMABLE_HTTP", "demo");
            JsonObject parsed = JsonParser.parseString(json).getAsJsonObject();
            assertEquals("ok", parsed.get("status").getAsString());
            assertEquals("STREAMABLE_HTTP", parsed.get("transport").getAsString());
        }

        @Test
        void projectNameWithQuotesIsEscaped() {
            String json = McpHttpServer.buildHealthResponse(true, "SSE", "my \"project\"");
            // Gson properly escapes double quotes; the result should be valid JSON
            JsonObject parsed = JsonParser.parseString(json).getAsJsonObject();
            assertEquals("my \"project\"", parsed.get("project").getAsString());
        }

        @Test
        void emptyProjectName() {
            String json = McpHttpServer.buildHealthResponse(true, "SSE", "");
            JsonObject parsed = JsonParser.parseString(json).getAsJsonObject();
            assertEquals("", parsed.get("project").getAsString());
        }

        @Test
        void hasFiveFields() {
            String json = McpHttpServer.buildHealthResponse(true, "SSE", "proj");
            JsonObject parsed = JsonParser.parseString(json).getAsJsonObject();
            assertEquals(5, parsed.size(), "Health response should have exactly 5 fields: status, transport, project, server, version");
        }
    }
}
