package com.github.catatafishen.agentbridge.client.acp;

import com.github.catatafishen.agentbridge.client.ClientPromptException;
import com.github.catatafishen.agentbridge.client.acp.transport.JsonRpcException;
import com.github.catatafishen.agentbridge.client.acp.transport.JsonRpcTransport;
import com.github.catatafishen.agentbridge.model.Model;
import com.github.catatafishen.agentbridge.model.PromptResponse;
import com.github.catatafishen.agentbridge.model.SessionUpdate;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Protocol-level tests for {@link AcpClient} using a mocked transport.
 * Tests session update handling, permission flow, and protocol logic
 * without launching a real ACP process or requiring IntelliJ platform services.
 */
class AcpClientProtocolTest {

    private static final String SESSION_PROMPT = "session/prompt";

    private JsonRpcTransport mockTransport;
    private TestAcpClient client;

    @BeforeEach
    void setUp() {
        mockTransport = mock(JsonRpcTransport.class);
        client = new TestAcpClient(mockTransport);
    }

    @Nested
    class HandleSessionUpdate {

        @Test
        void nullParamsIsIgnored() {
            client.handleSessionUpdate(null);
            assertTrue(client.getAvailableCommands().isEmpty());
        }

        @Test
        void emptyParamsProducesNullUpdate() {
            List<SessionUpdate> updates = new ArrayList<>();
            client.setUpdateConsumer(updates::add);
            client.handleSessionUpdate(new JsonObject());
            assertTrue(updates.isEmpty());
        }

        @Test
        void agentMessageChunkIsDeliveredToConsumer() {
            List<SessionUpdate> updates = new ArrayList<>();
            client.setUpdateConsumer(updates::add);

            JsonObject params = JsonParser.parseString("""
                {
                  "update": {
                    "sessionUpdate": "agent_message_chunk",
                    "content": [{"type": "text", "text": "Hello world"}]
                  }
                }""").getAsJsonObject();

            client.handleSessionUpdate(params);

            assertEquals(1, updates.size());
            assertInstanceOf(SessionUpdate.AgentMessageChunk.class, updates.get(0));
        }

        @Test
        void toolCallUpdateIsDeliveredToConsumer() {
            List<SessionUpdate> updates = new ArrayList<>();
            client.setUpdateConsumer(updates::add);

            JsonObject params = JsonParser.parseString("""
                {
                  "update": {
                    "sessionUpdate": "tool_call_update",
                    "toolCallId": "tc-1",
                    "title": "read_file"
                  }
                }""").getAsJsonObject();

            client.handleSessionUpdate(params);

            assertEquals(1, updates.size());
            assertInstanceOf(SessionUpdate.ToolCallUpdate.class, updates.get(0));
        }

        @Test
        void noConsumerRegistered_doesNotThrow() {
            JsonObject params = JsonParser.parseString("""
                {
                  "update": {
                    "sessionUpdate": "agent_message_chunk",
                    "content": [{"type": "text", "text": "No consumer"}]
                  }
                }""").getAsJsonObject();

            assertDoesNotThrow(() -> client.handleSessionUpdate(params));
        }

        @Test
        void configOptionUpdateUpdatesInternalState() {
            // config_option_update with "configOptions" array format
            JsonObject params = JsonParser.parseString("""
                {
                  "update": {
                    "sessionUpdate": "config_option_update",
                    "configOptions": [
                      {"id": "model", "label": "Model", "values": [
                        {"id": "gpt-4", "label": "GPT-4"}
                      ]}
                    ]
                  }
                }""").getAsJsonObject();

            List<SessionUpdate> updates = new ArrayList<>();
            client.setUpdateConsumer(updates::add);
            client.handleSessionUpdate(params);

            assertEquals(1, updates.size());
            assertInstanceOf(SessionUpdate.ConfigOptionsChanged.class, updates.get(0));

            // The "model" config option must be re-extracted into availableModels so the primary
            // model dropdown stays populated and the option is suppressed from the session (gear)
            // menu. Regression guard: Kiro v3 delivers models via config_option_update after
            // /session-clear; without re-extraction availableModels would be empty here.
            List<Model> models = client.getAvailableModels();
            assertEquals(1, models.size());
            assertEquals("gpt-4", models.get(0).id());

            // Because sessionModelIds now covers the model option's values, listSessionOptions()
            // suppresses it — no duplicate "model" entry leaks into the gear menu.
            assertTrue(
                client.listSessionOptions().stream().noneMatch(opt -> "model".equals(opt.key())),
                "model option should be suppressed from session options once availableModels is populated");
        }

        @Test
        void configOptionUpdateWithoutModelDoesNotClobberModels() {
            // Seed a model list, then send a config_option_update that only touches an unrelated
            // option. availableModels must survive — partial notifications never blank the list.
            JsonObject seed = JsonParser.parseString("""
                {
                  "update": {
                    "sessionUpdate": "config_option_update",
                    "configOptions": [
                      {"id": "model", "label": "Model", "values": [
                        {"id": "gpt-4", "label": "GPT-4"}
                      ]}
                    ]
                  }
                }""").getAsJsonObject();
            client.handleSessionUpdate(seed);
            assertEquals(1, client.getAvailableModels().size());

            JsonObject unrelated = JsonParser.parseString("""
                {
                  "update": {
                    "sessionUpdate": "config_option_update",
                    "configOptions": [
                      {"id": "verbosity", "label": "Verbosity", "values": [
                        {"id": "high", "label": "High"}
                      ]}
                    ]
                  }
                }""").getAsJsonObject();
            client.handleSessionUpdate(unrelated);

            assertEquals(1, client.getAvailableModels().size());
            assertEquals("gpt-4", client.getAvailableModels().get(0).id());
        }

        @Test
        void configOptionUpdateOutsideATurnTellsTheListenerWithTheNewModelsInPlace() {
            // OpenCode sends its full model list once it has loaded the user's providers, often before
            // the first prompt, when no turn consumer listens.
            JsonObject params = JsonParser.parseString("""
                {
                  "update": {
                    "sessionUpdate": "config_option_update",
                    "configOptions": [
                      {"id": "model", "label": "Model", "values": [
                        {"id": "builtin/free", "label": "Free"},
                        {"id": "custom/model", "label": "Custom"}
                      ]}
                    ]
                  }
                }""").getAsJsonObject();
            List<List<String>> modelsSeen = new ArrayList<>();
            client.setConfigOptionsListener(
                () -> modelsSeen.add(client.getAvailableModels().stream().map(Model::id).toList()));

            client.handleSessionUpdate(params);

            assertEquals(List.of(List.of("builtin/free", "custom/model")), modelsSeen);
        }

        @Test
        void otherUpdatesDoNotTellTheConfigOptionsListener() {
            JsonObject params = JsonParser.parseString("""
                {
                  "update": {
                    "sessionUpdate": "available_commands_update",
                    "availableCommands": [{"name": "help", "description": "Show help"}]
                  }
                }""").getAsJsonObject();
            List<String> told = new ArrayList<>();
            client.setConfigOptionsListener(() -> told.add("told"));

            client.handleSessionUpdate(params);

            assertEquals(List.of(), told);
        }

        @Test
        void availableCommandsChangedUpdatesInternalState() {
            JsonObject params = JsonParser.parseString("""
                {
                  "update": {
                    "sessionUpdate": "available_commands_update",
                    "availableCommands": [
                      {"name": "help", "description": "Show help"},
                      {"name": "clear", "description": "Clear chat"}
                    ]
                  }
                }""").getAsJsonObject();

            client.handleSessionUpdate(params);

            List<String> commands = client.getAvailableCommands();
            assertEquals(2, commands.size());
            assertTrue(commands.contains("/help"));
            assertTrue(commands.contains("/clear"));
        }

        @Test
        void turnUsageIsDeliveredToConsumer() {
            List<SessionUpdate> updates = new ArrayList<>();
            client.setUpdateConsumer(updates::add);

            // turn_usage puts inputTokens/outputTokens at the top level of the update
            JsonObject params = JsonParser.parseString("""
                {
                  "update": {
                    "sessionUpdate": "turn_usage",
                    "inputTokens": 100,
                    "outputTokens": 50
                  }
                }""").getAsJsonObject();

            client.handleSessionUpdate(params);

            assertEquals(1, updates.size());
            assertInstanceOf(SessionUpdate.TurnUsage.class, updates.get(0));
            SessionUpdate.TurnUsage usage = (SessionUpdate.TurnUsage) updates.get(0);
            assertEquals(100, usage.inputTokens());
            assertEquals(50, usage.outputTokens());
        }

        @Test
        void bannerUpdateIsDeliveredToConsumer() {
            List<SessionUpdate> updates = new ArrayList<>();
            client.setUpdateConsumer(updates::add);

            JsonObject params = JsonParser.parseString("""
                {
                  "update": {
                    "sessionUpdate": "banner",
                    "content": [{"type": "text", "text": "Welcome!"}],
                    "contentType": "info"
                  }
                }""").getAsJsonObject();

            client.handleSessionUpdate(params);

            assertEquals(1, updates.size());
            assertInstanceOf(SessionUpdate.Banner.class, updates.get(0));
        }

        @Test
        void usageUpdateIsDeliveredToConsumer() {
            List<SessionUpdate> updates = new ArrayList<>();
            client.setUpdateConsumer(updates::add);

            JsonObject params = JsonParser.parseString("""
                {
                  "update": {
                    "sessionUpdate": "usage_update",
                    "used": 50
                  }
                }""").getAsJsonObject();

            client.handleSessionUpdate(params);

            assertEquals(1, updates.size());
            assertInstanceOf(SessionUpdate.SessionUsage.class, updates.get(0));
            SessionUpdate.SessionUsage u = (SessionUpdate.SessionUsage) updates.get(0);
            assertEquals(50L, u.used());
        }

        @Test
        void unwrapsNestedUpdateObject() {
            List<SessionUpdate> updates = new ArrayList<>();
            client.setUpdateConsumer(updates::add);

            // Copilot/Junie wrap the payload in a nested "update" key
            JsonObject params = JsonParser.parseString("""
                {
                  "sessionId": "sess-123",
                  "update": {
                    "sessionUpdate": "agent_thought_chunk",
                    "content": [{"type": "text", "text": "thinking..."}]
                  }
                }""").getAsJsonObject();

            client.handleSessionUpdate(params);

            assertEquals(1, updates.size());
            assertInstanceOf(SessionUpdate.AgentThoughtChunk.class, updates.get(0));
        }

        @Test
        void withoutUpdateKey_parsesDirectly() {
            List<SessionUpdate> updates = new ArrayList<>();
            client.setUpdateConsumer(updates::add);

            // Direct format (no "update" wrapper)
            JsonObject params = JsonParser.parseString("""
                {
                  "sessionUpdate": "user_message_chunk",
                  "content": [{"type": "text", "text": "hello"}]
                }""").getAsJsonObject();

            client.handleSessionUpdate(params);

            assertEquals(1, updates.size());
            assertInstanceOf(SessionUpdate.UserMessageChunk.class, updates.get(0));
        }
    }

    @Nested
    class CreateSession {

        @Test
        void createsSessionAndStoresId() throws Exception {
            // Use the ACP wire format: models wrapped in container with availableModels
            String responseJson = """
                {
                  "sessionId": "session-abc-123",
                  "models": {"availableModels": [{"modelId": "gpt-4o", "name": "GPT-4o"}]},
                  "modes": {"availableModes": [{"id": "agent", "name": "Agent"}]}
                }""";
            CompletableFuture<JsonElement> future =
                CompletableFuture.completedFuture(JsonParser.parseString(responseJson));
            when(mockTransport.sendRequest(eq("session/new"), any(JsonObject.class))).thenReturn(future);

            String sessionId = client.createSession("/tmp/test");

            assertEquals("session-abc-123", sessionId);
            assertEquals("session-abc-123", client.getActiveSessionId());
        }

        @Test
        void populatesModelsFromResponse() throws Exception {
            String responseJson = """
                {
                  "sessionId": "s1",
                  "models": {
                    "availableModels": [
                      {"modelId": "gpt-4o", "name": "GPT-4o"},
                      {"modelId": "claude-3-5", "name": "Claude 3.5"}
                    ],
                    "currentModelId": "gpt-4o"
                  }
                }""";
            CompletableFuture<JsonElement> future =
                CompletableFuture.completedFuture(JsonParser.parseString(responseJson));
            when(mockTransport.sendRequest(eq("session/new"), any())).thenReturn(future);

            client.createSession("/tmp/test");

            assertEquals(2, client.getAvailableModels().size());
            assertEquals("gpt-4o", client.getCurrentModelId());
        }

        @Test
        void populatesModesFromResponse() throws Exception {
            String responseJson = """
                {
                  "sessionId": "s1",
                  "modes": {
                    "availableModes": [
                      {"id": "agent", "name": "Agent"},
                      {"id": "edit", "name": "Edit"}
                    ]
                  }
                }""";
            CompletableFuture<JsonElement> future =
                CompletableFuture.completedFuture(JsonParser.parseString(responseJson));
            when(mockTransport.sendRequest(eq("session/new"), any())).thenReturn(future);

            client.createSession("/tmp/test");

            assertEquals(2, client.getAvailableModes().size());
            assertEquals("agent", client.getAvailableModes().get(0).slug());
        }

        @Test
        void populatesCommandsFromResponse() throws Exception {
            String responseJson = """
                {
                  "sessionId": "s1",
                  "commands": [
                    {"name": "help", "description": "Show help"},
                    {"name": "clear", "description": "Clear history"}
                  ]
                }""";
            CompletableFuture<JsonElement> future =
                CompletableFuture.completedFuture(JsonParser.parseString(responseJson));
            when(mockTransport.sendRequest(eq("session/new"), any())).thenReturn(future);

            client.createSession("/tmp/test");

            assertEquals(2, client.getAvailableCommands().size());
            assertTrue(client.getAvailableCommands().contains("/help"));
            assertTrue(client.getAvailableCommands().contains("/clear"));
        }

        @Test
        void populatesConfigOptionsFromResponse() throws Exception {
            String responseJson = """
                {
                  "sessionId": "s1",
                  "configOptions": [
                    {"id": "model", "label": "Model", "values": [
                      {"id": "gpt-4o", "label": "GPT-4o"}
                    ]}
                  ]
                }""";
            CompletableFuture<JsonElement> future =
                CompletableFuture.completedFuture(JsonParser.parseString(responseJson));
            when(mockTransport.sendRequest(eq("session/new"), any())).thenReturn(future);

            client.createSession("/tmp/test");

            assertEquals(1, client.getAvailableConfigOptions().size());
            assertEquals("model", client.getAvailableConfigOptions().get(0).id());
        }

        @Test
        void getAvailableModelsReturnsSnapshotNotLiveView() throws Exception {
            // Regression: getAvailableModels() must return an immutable snapshot, NOT a
            // live unmodifiableList view. The ACP agent can be restarted between prompts
            // (e.g. Copilot --resume) which clears the underlying availableModels list.
            // If the UI cached a live view it would observe an empty list and hide the
            // model-dropdown forever. See https://github.com/catatafishen/agentbridge/issues
            String responseJson = """
                {
                  "sessionId": "s1",
                  "models": {
                    "availableModels": [
                      {"modelId": "gpt-4o", "name": "GPT-4o"},
                      {"modelId": "claude-3-5", "name": "Claude 3.5"}
                    ],
                    "currentModelId": "gpt-4o"
                  }
                }""";
            CompletableFuture<JsonElement> future =
                CompletableFuture.completedFuture(JsonParser.parseString(responseJson));
            when(mockTransport.sendRequest(eq("session/new"), any())).thenReturn(future);

            client.createSession("/tmp/test");
            List<Model> cached = client.getAvailableModels();
            assertEquals(2, cached.size());

            // Simulate the agent being restarted with a different model list — this clears
            // and re-populates the underlying availableModels list inside the client.
            String secondResponseJson = """
                {
                  "sessionId": "s2",
                  "models": {
                    "availableModels": [
                      {"modelId": "different-model", "name": "Different"}
                    ],
                    "currentModelId": "different-model"
                  }
                }""";
            when(mockTransport.sendRequest(eq("session/new"), any())).thenReturn(
                CompletableFuture.completedFuture(JsonParser.parseString(secondResponseJson)));
            client.createSession("/tmp/test");
            assertEquals(1, client.getAvailableModels().size());

            // The previously returned list must NOT have been mutated.
            assertEquals(2, cached.size(),
                "getAvailableModels() must return a snapshot — mutating the underlying " +
                    "list after the fact must not change a previously returned list");
            assertEquals("gpt-4o", cached.getFirst().id());
        }
    }

    @Nested
    class SendPrompt {

        @Test
        void failedPromptThrowsClientPromptException() throws Exception {
            // First create a session
            String responseJson = """
                {"sessionId": "s1", "models": {"availableModels": []}}""";
            CompletableFuture<JsonElement> future =
                CompletableFuture.completedFuture(JsonParser.parseString(responseJson));
            when(mockTransport.sendRequest(eq("session/new"), any())).thenReturn(future);
            client.createSession("/tmp/test");

            // Now make the prompt fail
            CompletableFuture<JsonElement> promptFuture = new CompletableFuture<>();
            promptFuture.completeExceptionally(new RuntimeException("Connection lost"));
            when(mockTransport.sendRequest(eq(SESSION_PROMPT), any())).thenReturn(promptFuture);

            var request = new com.github.catatafishen.agentbridge.acp.protocol.PromptRequest(
                "s1", List.of(new com.github.catatafishen.agentbridge.model.ContentBlock.Text("Hello!")), null, null);

            assertThrows(ClientPromptException.class,
                () -> client.sendPrompt(request, update -> {
                }));
        }

        @Test
        void aFailureWithoutAnAnswerFromTheAgentLosesTheSession() {
            CompletableFuture<JsonElement> exited = CompletableFuture.failedFuture(
                new IOException("Agent process exited unexpectedly"));
            when(mockTransport.sendRequest(eq(SESSION_PROMPT), any())).thenReturn(exited);

            var failure = assertThrows(ClientPromptException.class, () -> client.sendPrompt(prompt(), update -> {
            }));

            assertFalse(failure.isRecoverable());
        }

        @Test
        void anErrorAnswerFromTheAgentKeepsTheSession() {
            CompletableFuture<JsonElement> busy = CompletableFuture.failedFuture(
                new JsonRpcException(-32603, "Internal error: Session already has an active ACP prompt: s1"));
            when(mockTransport.sendRequest(eq(SESSION_PROMPT), any())).thenReturn(busy);

            var failure = assertThrows(ClientPromptException.class, () -> client.sendPrompt(prompt(), update -> {
            }));

            assertTrue(failure.isRecoverable());
        }

        @Test
        void anErrorAnswerCarriesTheRetryTimeTheClientReadsFromIt() {
            client.setPromptRetryAfter(Duration.ofMinutes(5));
            when(mockTransport.sendRequest(eq(SESSION_PROMPT), any())).thenReturn(CompletableFuture.failedFuture(
                new JsonRpcException(-32603, "Internal error: Free usage limit reached")));
            Instant before = Instant.now();

            var failure = assertThrows(ClientPromptException.class, () -> client.sendPrompt(prompt(), update -> {
            }));

            Instant retryAt = failure.getRetryAt();
            assertNotNull(retryAt);
            assertFalse(retryAt.isBefore(before.plus(Duration.ofMinutes(5))));
            assertTrue(retryAt.isBefore(Instant.now().plus(Duration.ofMinutes(5)).plusSeconds(1)));
        }

        @Test
        void anErrorAnswerHasNoRetryTimeByDefault() {
            when(mockTransport.sendRequest(eq(SESSION_PROMPT), any())).thenReturn(CompletableFuture.failedFuture(
                new JsonRpcException(-32603, "Internal error: Rate limit reached")));

            var failure = assertThrows(ClientPromptException.class, () -> client.sendPrompt(prompt(), update -> {
            }));

            assertNull(failure.getRetryAt());
        }

        @Test
        void aPromptSentRightAfterStopWaitsUntilTheAgentHasEndedTheStoppedTurn() throws Exception {
            CompletableFuture<JsonElement> stoppedTurn = new CompletableFuture<>();
            CompletableFuture<JsonElement> nextTurn =
                CompletableFuture.completedFuture(JsonParser.parseString("{\"stopReason\": \"end_turn\"}"));
            when(mockTransport.sendRequest(eq(SESSION_PROMPT), any())).thenReturn(stoppedTurn).thenReturn(nextTurn);
            ExecutorService promptThreads = Executors.newFixedThreadPool(2);
            try {
                CountDownLatch firstEnded = new CountDownLatch(1);
                Future<?> first = promptThreads.submit(() -> {
                    try {
                        return client.sendPrompt(prompt(), update -> {
                        });
                    } finally {
                        firstEnded.countDown();
                    }
                });
                verify(mockTransport, timeout(5_000)).sendRequest(eq(SESSION_PROMPT), any());
                // Stop interrupts the prompt thread; the agent answers the stopped prompt later.
                first.cancel(true);
                assertTrue(firstEnded.await(5, TimeUnit.SECONDS));

                Future<PromptResponse> next = promptThreads.submit(() -> client.sendPrompt(prompt(), update -> {
                }));
                verify(mockTransport, after(300).times(1)).sendRequest(eq(SESSION_PROMPT), any());

                stoppedTurn.complete(JsonParser.parseString("{\"stopReason\": \"cancelled\"}"));
                assertEquals("end_turn", next.get(5, TimeUnit.SECONDS).stopReason());
                verify(mockTransport, times(2)).sendRequest(eq(SESSION_PROMPT), any());
            } finally {
                promptThreads.shutdownNow();
            }
        }

        private com.github.catatafishen.agentbridge.acp.protocol.PromptRequest prompt() {
            return new com.github.catatafishen.agentbridge.acp.protocol.PromptRequest(
                "s1", List.of(new com.github.catatafishen.agentbridge.model.ContentBlock.Text("Hello!")), null, null);
        }

        @Test
        void tokenUsageOfThePromptAnswerIsReportedAsTheTurnsUsage() {
            List<SessionUpdate> updates = promptAnswering("""
                {"stopReason": "end_turn", "usage": {"inputTokens": 13350, "outputTokens": 147,
                 "totalTokens": 34169, "cachedReadTokens": 20672}}""");

            assertEquals(List.of(new SessionUpdate.TurnUsage(13350, 147, null)), updates);
        }

        @Test
        void promptAnswerWithoutUsageReportsNone() {
            assertEquals(List.of(), promptAnswering("""
                {"stopReason": "end_turn"}"""));
        }

        @Test
        void usageWithoutTokenCountsReportsNone() {
            assertEquals(List.of(), promptAnswering("""
                {"stopReason": "end_turn", "usage": {"cachedReadTokens": 400}}"""));
        }

        @Test
        void failureToReportTheUsageDoesNotFailThePrompt() {
            PromptResponse answer = client.gson.fromJson("""
                {"stopReason": "end_turn", "usage": {"inputTokens": 1, "outputTokens": 2}}""", PromptResponse.class);

            assertDoesNotThrow(() -> AcpClient.reportTurnUsage(answer, update -> {
                throw new IllegalStateException("chat panel gone");
            }));
        }

        @Test
        void tokenCountTheAnswerLeavesOutIsZero() {
            List<SessionUpdate> updates = promptAnswering("""
                {"stopReason": "end_turn", "usage": {"inputTokens": 12, "totalTokens": 12}}""");

            assertEquals(List.of(new SessionUpdate.TurnUsage(12, 0, null)), updates);
        }

        @Test
        void tokenCountBeyondIntRangeIsCapped() {
            List<SessionUpdate> updates = promptAnswering("""
                {"stopReason": "end_turn", "usage": {"inputTokens": 3000000000, "outputTokens": -5}}""");

            assertEquals(List.of(new SessionUpdate.TurnUsage(Integer.MAX_VALUE, 0, null)), updates);
        }

        /** The updates {@code sendPrompt} reports for a {@code session/prompt} answer, parsed as it parses one. */
        private List<SessionUpdate> promptAnswering(String answerJson) {
            PromptResponse answer = client.gson.fromJson(answerJson, PromptResponse.class);
            List<SessionUpdate> updates = new ArrayList<>();
            AcpClient.reportTurnUsage(answer, updates::add);
            return updates;
        }
    }

    @Nested
    class CancelSession {

        @Test
        void sendsCancelNotification() throws Exception {
            // Create session first
            String responseJson = """
                {"sessionId": "s1", "models": {"availableModels": []}}""";
            CompletableFuture<JsonElement> future =
                CompletableFuture.completedFuture(JsonParser.parseString(responseJson));
            when(mockTransport.sendRequest(eq("session/new"), any())).thenReturn(future);
            client.createSession("/tmp/test");

            client.cancelSession("s1");
            verify(mockTransport).sendNotification(eq("session/cancel"), any(JsonObject.class));
        }

        @Test
        void cancelPreservesCurrentSessionId() throws Exception {
            // Per ACP spec, session/cancel cancels the *current turn*, not the session.
            // The session must remain alive so the next prompt reuses it and the agent
            // keeps conversation context. Regression: cancelSession used to null
            // currentSessionId, which caused the next prompt to create a brand-new
            // session and lose all context after the user hit the Stop button.
            String responseJson = """
                {"sessionId": "s1", "models": {"availableModels": []}}""";
            CompletableFuture<JsonElement> future =
                CompletableFuture.completedFuture(JsonParser.parseString(responseJson));
            when(mockTransport.sendRequest(eq("session/new"), any())).thenReturn(future);
            client.createSession("/tmp/test");

            assertNotNull(client.getActiveSessionId());
            client.cancelSession("s1");
            assertEquals("s1", client.getActiveSessionId(),
                "cancelSession must keep the session ID — only dropCurrentSession() may clear it");
        }
    }

    @Nested
    class SetSessionOption {

        @BeforeEach
        void createSession() throws Exception {
            String responseJson = """
                {"sessionId": "s1", "models": {"availableModels": []}}""";
            CompletableFuture<JsonElement> future =
                CompletableFuture.completedFuture(JsonParser.parseString(responseJson));
            when(mockTransport.sendRequest(eq("session/new"), any())).thenReturn(future);
            client.createSession("/tmp/test");
        }

        @Test
        void sendsSetModelRequest() {
            // setModel uses sendRequest("session/set_model", ...)
            when(mockTransport.sendRequest(eq("session/set_model"), any()))
                .thenReturn(CompletableFuture.completedFuture(new JsonObject()));
            client.setModel("s1", "gpt-4o");
            verify(mockTransport).sendRequest(eq("session/set_model"), any(JsonObject.class));
        }

        @Test
        void sendsConfigOptionRequest() {
            // setConfigOption uses sendRequest("session/set_config_option", ...)
            when(mockTransport.sendRequest(eq("session/set_config_option"), any()))
                .thenReturn(CompletableFuture.completedFuture(new JsonObject()));
            client.setConfigOption("s1", "model", "gpt-4o");
            verify(mockTransport).sendRequest(eq("session/set_config_option"), any(JsonObject.class));
        }
    }

    @Nested
    class DropCurrentSession {

        @Test
        void clearsSessionId() throws Exception {
            String responseJson = """
                {"sessionId": "s1", "models": {"availableModels": []}}""";
            CompletableFuture<JsonElement> future =
                CompletableFuture.completedFuture(JsonParser.parseString(responseJson));
            when(mockTransport.sendRequest(eq("session/new"), any())).thenReturn(future);
            client.createSession("/tmp/test");

            assertNotNull(client.getActiveSessionId());
            client.dropCurrentSession();
            assertNull(client.getActiveSessionId());
        }
    }

    @Nested
    class UpdateCommandNames {

        @Test
        void updatesAvailableCommands() {
            client.updateCommandNames(List.of("help", "clear", "review"));
            assertEquals(3, client.getAvailableCommands().size());
            assertTrue(client.getAvailableCommands().contains("/review"));
        }

        @Test
        void normalizesNamesWithSlashPrefix() {
            client.updateCommandNames(List.of("help", "/already-prefixed"));
            assertEquals(List.of("/help", "/already-prefixed"), client.getAvailableCommands());
        }

        @Test
        void replacePreviousCommands() {
            client.updateCommandNames(List.of("old-cmd"));
            client.updateCommandNames(List.of("new-cmd"));
            assertEquals(1, client.getAvailableCommands().size());
            assertTrue(client.getAvailableCommands().contains("/new-cmd"));
            assertFalse(client.getAvailableCommands().contains("/old-cmd"));
        }

        @Test
        void emptyListClearsCommands() {
            client.updateCommandNames(List.of("cmd1", "cmd2"));
            client.updateCommandNames(List.of());
            assertTrue(client.getAvailableCommands().isEmpty());
        }
    }

    @Nested
    class BackgroundAgentActivity {

        @Test
        void agentMessageChunkCountsAsActivity() {
            SessionUpdate update = new SessionUpdate.AgentMessageChunk(List.of());
            assertTrue(AcpClient.isBackgroundAgentActivity(update));
        }

        @Test
        void sessionInfoUpdateIsNotActivity() {
            // Kiro v3 emits a trailing session_info_update (context-usage telemetry) after the
            // prompt response — it must NOT trip the background-agent banner / Stop button.
            SessionUpdate update = new SessionUpdate.SessionInfoChanged(null);
            assertFalse(AcpClient.isBackgroundAgentActivity(update));
        }

        @Test
        void sessionInfoUpdateWithTitleIsNotActivity() {
            SessionUpdate update = new SessionUpdate.SessionInfoChanged("New title");
            assertFalse(AcpClient.isBackgroundAgentActivity(update));
        }

        @Test
        void availableCommandsChangedIsNotActivity() {
            SessionUpdate update = new SessionUpdate.AvailableCommandsChanged(List.of());
            assertFalse(AcpClient.isBackgroundAgentActivity(update));
        }

        @Test
        void availableModesChangedIsNotActivity() {
            SessionUpdate update = new SessionUpdate.AvailableModesChanged(List.of(), null);
            assertFalse(AcpClient.isBackgroundAgentActivity(update));
        }

        @Test
        void configOptionsChangedIsNotActivity() {
            SessionUpdate update = new SessionUpdate.ConfigOptionsChanged(List.of());
            assertFalse(AcpClient.isBackgroundAgentActivity(update));
        }

        @Test
        void nullUpdateIsNotActivity() {
            assertFalse(AcpClient.isBackgroundAgentActivity(null));
        }
    }

    @Nested
    class PermissionHandling {

        @Test
        void autoApprovesAgentBridgeMcpToolWithoutPrompting() {
            AtomicReference<com.github.catatafishen.agentbridge.client.AbstractClient.PermissionPrompt> prompt =
                new AtomicReference<>();
            client.setPermissionRequestListener(prompt::set);

            JsonObject outcome = dispatchPermissionRequest("req-agentbridge",
                permissionRequest("agentbridge-read_file", "tc-agentbridge"));

            assertNull(prompt.get());
            assertEquals("selected", outcome.get("outcome").getAsString());
            assertEquals("allow-call", outcome.get("optionId").getAsString());
        }

        @Test
        void forwardsNativeToolPermissionToUser() {
            AtomicReference<com.github.catatafishen.agentbridge.client.AbstractClient.PermissionPrompt> captured =
                new AtomicReference<>();
            List<SessionUpdate> updates = new ArrayList<>();
            client.setUpdateConsumer(updates::add);
            client.setPermissionRequestListener(prompt -> {
                captured.set(prompt);
                prompt.allow("allow_session");
            });

            JsonObject outcome = dispatchPermissionRequest("req-native",
                permissionRequest("bash", "tc-native"));

            assertNotNull(captured.get());
            assertEquals("bash", captured.get().toolName());
            assertEquals(List.of("allow_once", "allow_session", "reject_once"), captured.get().options());
            assertTrue(captured.get().arguments().contains("dangerous"));
            assertEquals("allow-session", outcome.get("optionId").getAsString());
            assertEquals(1, updates.size());
            SessionUpdate.ToolCallUpdate update = (SessionUpdate.ToolCallUpdate) updates.getFirst();
            assertEquals("tc-native", update.toolCallId());
            assertEquals(SessionUpdate.ToolCallStatus.COMPLETED, update.status());
        }

        @Test
        void forwardsThirdPartyMcpPermissionToUser() {
            AtomicReference<com.github.catatafishen.agentbridge.client.AbstractClient.PermissionPrompt> captured =
                new AtomicReference<>();
            List<SessionUpdate> updates = new ArrayList<>();
            client.setUpdateConsumer(updates::add);
            client.setPermissionRequestListener(prompt -> {
                captured.set(prompt);
                prompt.deny("Denied by user");
            });

            JsonObject outcome = dispatchPermissionRequest("req-third-party",
                permissionRequest("github-create_issue", "tc-third-party"));

            assertNotNull(captured.get());
            assertEquals("github-create_issue", captured.get().toolName());
            assertEquals("reject-call", outcome.get("optionId").getAsString());
            assertTrue(updates.isEmpty(), "Third-party MCP calls must not receive synthetic completion updates");
        }

        @Test
        void cancellingTurnUnblocksPendingPermissionPrompt() throws Exception {
            CountDownLatch promptShown = new CountDownLatch(1);
            client.setPermissionRequestListener(prompt -> promptShown.countDown());
            JsonElement requestId = JsonParser.parseString("\"req-cancelled\"");

            CompletableFuture<Void> handling = CompletableFuture.runAsync(() ->
                client.handleAgentRequest(requestId,
                    new JsonRpcTransport.IncomingRequest("session/request_permission",
                        permissionRequest("bash", "tc-cancelled"))));

            assertTrue(promptShown.await(1, TimeUnit.SECONDS));
            client.cancelSession("s1");
            handling.get(1, TimeUnit.SECONDS);

            org.mockito.ArgumentCaptor<JsonObject> response = org.mockito.ArgumentCaptor.forClass(JsonObject.class);
            verify(mockTransport).sendResponse(eq(requestId), response.capture());
            assertEquals("cancelled",
                response.getValue().getAsJsonObject("outcome").get("outcome").getAsString());
            verify(mockTransport).sendNotification(eq("session/cancel"), any(JsonObject.class));
        }

        @org.junit.jupiter.params.ParameterizedTest
        @org.junit.jupiter.params.provider.ValueSource(strings = {
            "C:\\project\\src\\Main.java",
            "C:/project/src/Main.java"
        })
        void pathShapedTitlesUseTheSameUserPermissionFlow(String title) {
            AtomicReference<String> promptedTitle = new AtomicReference<>();
            client.setPermissionRequestListener(prompt -> {
                promptedTitle.set(prompt.toolName());
                prompt.deny("Denied by user");
            });

            JsonObject outcome = dispatchPermissionRequest("req-path", permissionRequest(title, "tc-path"));

            assertEquals(title, promptedTitle.get());
            assertEquals("reject-call", outcome.get("optionId").getAsString());
        }

        @Test
        void permissionWaitDoesNotBlockTheCallingReaderThread() throws Exception {
            java.util.concurrent.ExecutorService worker = java.util.concurrent.Executors.newSingleThreadExecutor();
            try {
                client.setPermissionExecutor(worker);
                CountDownLatch promptShown = new CountDownLatch(1);
                client.setPermissionRequestListener(prompt -> promptShown.countDown());
                JsonElement requestId = JsonParser.parseString("\"req-async\"");

                // Must return immediately even though nobody has answered the prompt yet.
                client.handleAgentRequest(requestId,
                    new JsonRpcTransport.IncomingRequest("session/request_permission",
                        permissionRequest("bash", "tc-async")));

                assertTrue(promptShown.await(1, TimeUnit.SECONDS));
                client.cancelSession("s1");
                verify(mockTransport, org.mockito.Mockito.timeout(1000)).sendResponse(eq(requestId), any());
            } finally {
                worker.shutdownNow();
            }
        }

        @Test
        void acceptsPascalCaseOptionKinds() {
            JsonObject params = JsonParser.parseString("""
                {
                  "toolCall": {"title": "agentbridge-read_file", "toolCallId": "tc-pascal"},
                  "options": [
                    {"optionId": "opt-allow", "kind": "AllowOnce"},
                    {"optionId": "opt-deny", "kind": "RejectOnce"}
                  ]
                }""").getAsJsonObject();

            JsonObject outcome = dispatchPermissionRequest("req-pascal", params);

            assertEquals("selected", outcome.get("outcome").getAsString());
            assertEquals("opt-allow", outcome.get("optionId").getAsString());
        }

        @Test
        void sessionApprovalNeverWidensToAlwaysWhenSessionScopeMissing() {
            client.setPermissionRequestListener(prompt -> prompt.allow("allow_session"));
            JsonObject params = JsonParser.parseString("""
                {
                  "toolCall": {"title": "bash", "toolCallId": "tc-scope"},
                  "options": [
                    {"optionId": "opt-always", "kind": "allow_always"},
                    {"optionId": "opt-once", "kind": "allow_once"},
                    {"optionId": "opt-deny", "kind": "reject_once"}
                  ]
                }""").getAsJsonObject();

            JsonObject outcome = dispatchPermissionRequest("req-scope", params);

            assertEquals("opt-once", outcome.get("optionId").getAsString());
        }

        private JsonObject dispatchPermissionRequest(String requestIdValue, JsonObject params) {
            JsonElement requestId = JsonParser.parseString("\"" + requestIdValue + "\"");
            client.handleAgentRequest(requestId,
                new JsonRpcTransport.IncomingRequest("session/request_permission", params));

            org.mockito.ArgumentCaptor<JsonObject> response = org.mockito.ArgumentCaptor.forClass(JsonObject.class);
            verify(mockTransport).sendResponse(eq(requestId), response.capture());
            return response.getValue().getAsJsonObject("outcome");
        }

        private JsonObject permissionRequest(String title, String toolCallId) {
            return JsonParser.parseString("""
                {
                  "toolCall": {
                    "title": "%s",
                    "toolCallId": "%s",
                    "arguments": {"command": "dangerous"}
                  },
                  "options": [
                    {"optionId": "allow-call", "kind": "allow_once", "name": "Allow once"},
                    {"optionId": "allow-session", "kind": "allow_session", "name": "Allow for session"},
                    {"optionId": "reject-call", "kind": "reject_once", "name": "Reject"}
                  ]
                }
                """.formatted(title.replace("\\", "\\\\"), toolCallId)).getAsJsonObject();
        }
    }

    /**
     * Agent requests arrive on the transport's single reader thread; the ones that can wait must be
     * handed off so the thread keeps reading updates, responses and further requests.
     */
    @Nested
    class BlockingAgentRequests {

        private TestAcpClient handlerClient;

        @BeforeEach
        void setUpHandlers() {
            com.intellij.openapi.project.Project project = mock(com.intellij.openapi.project.Project.class);
            handlerClient = new TestAcpClient(mockTransport,
                new AcpFileSystemHandler(project), new AcpTerminalHandler(project));
        }

        private void request(JsonElement id, String method, String paramsJson) {
            handlerClient.handleAgentRequest(id,
                new JsonRpcTransport.IncomingRequest(method, JsonParser.parseString(paramsJson).getAsJsonObject()));
        }

        @org.junit.jupiter.params.ParameterizedTest
        @org.junit.jupiter.params.provider.ValueSource(strings = {
            "terminal/wait_for_exit", "fs/read_text_file", "fs/write_text_file"
        })
        void requestsThatCanWaitAreAnsweredOffTheReaderThread(String method) {
            JsonElement id = JsonParser.parseString("\"req-blocking\"");

            // Invalid params, so the handler fails fast once it runs instead of touching the IDE.
            request(id, method, "{\"terminalId\": \"term_unknown\"}");

            assertEquals(1, handlerClient.handedOffCount());
            verify(mockTransport, org.mockito.Mockito.never())
                .sendError(any(), org.mockito.Mockito.anyInt(), any());
            verify(mockTransport, org.mockito.Mockito.never()).sendResponse(any(), any());

            handlerClient.runHandedOffTasks();

            verify(mockTransport).sendError(eq(id), org.mockito.Mockito.anyInt(), any());
        }

        @org.junit.jupiter.params.ParameterizedTest
        @org.junit.jupiter.params.provider.ValueSource(strings = {
            "terminal/output", "terminal/kill", "terminal/release"
        })
        void quickTerminalRequestsAreAnsweredInlineSoTheyStayInOrder(String method) {
            JsonElement id = JsonParser.parseString("\"req-quick\"");

            request(id, method, "{\"terminalId\": \"term_unknown\"}");

            assertEquals(0, handlerClient.handedOffCount());
            verify(mockTransport).sendError(eq(id), org.mockito.Mockito.anyInt(),
                org.mockito.Mockito.contains("Unknown terminal"));
        }
    }

    @Nested
    class IsConnected {

        @Test
        void falseWhenTransportNotAlive() {
            when(mockTransport.isAlive()).thenReturn(false);
            assertFalse(client.isConnected());
        }

        @Test
        void falseWhenNoProcess() {
            when(mockTransport.isAlive()).thenReturn(true);
            // No process was ever launched in test mode
            assertFalse(client.isConnected());
        }
    }

    @Nested
    class NormalizeSessionUpdateParams {

        @Test
        void unwrapsNestedUpdateObject() {
            JsonObject params = JsonParser.parseString("""
                {"sessionId": "s1", "update": {"sessionUpdate": "agent_message_chunk"}}
                """).getAsJsonObject();

            JsonObject normalized = client.normalizeSessionUpdateParams(params);
            assertTrue(normalized.has("sessionUpdate"));
            assertEquals("agent_message_chunk", normalized.get("sessionUpdate").getAsString());
        }

        @Test
        void returnsAsIsWhenNoUpdateKey() {
            JsonObject params = JsonParser.parseString("""
                {"sessionUpdate": "agent_message_chunk"}
                """).getAsJsonObject();

            JsonObject normalized = client.normalizeSessionUpdateParams(params);
            assertSame(params, normalized);
        }

        @Test
        void returnsAsIsWhenUpdateNotObject() {
            JsonObject params = JsonParser.parseString("""
                {"update": "not_an_object"}
                """).getAsJsonObject();

            JsonObject normalized = client.normalizeSessionUpdateParams(params);
            assertSame(params, normalized);
        }
    }

    /**
     * Testable subclass that uses a mocked transport and stubs out all
     * platform-dependent operations (process launch, file I/O, IntelliJ APIs).
     */
    private static class TestAcpClient extends AcpClient {

        TestAcpClient(JsonRpcTransport transport) {
            super(null, transport);
        }

        /** Tasks the client handed off instead of running on the calling (reader) thread. */
        private final List<Runnable> handedOff = new ArrayList<>();

        TestAcpClient(JsonRpcTransport transport, AcpFileSystemHandler fsHandler,
                      AcpTerminalHandler terminalHandler) {
            super(null, transport, fsHandler, terminalHandler);
        }

        void runHandedOffTasks() {
            List<Runnable> tasks = new ArrayList<>(handedOff);
            handedOff.clear();
            tasks.forEach(Runnable::run);
        }

        int handedOffCount() {
            return handedOff.size();
        }

        @Override
        protected java.util.concurrent.Executor fsRequestExecutor() {
            return handedOff::add;
        }

        @Override
        protected java.util.concurrent.Executor terminalWaitExecutor() {
            return handedOff::add;
        }

        @Override
        public @NotNull String agentId() {
            return "test-agent";
        }

        @Override
        public @NotNull String displayName() {
            return "Test Agent";
        }

        @Override
        public boolean isHealthy() {
            return true;
        }

        @Override
        protected boolean isMcpToolTitle(@NotNull String protocolTitle) {
            return protocolTitle.contains("-");
        }

        @Override
        protected boolean isAgentBridgeMcpToolTitle(@NotNull String protocolTitle) {
            return protocolTitle.startsWith("agentbridge-");
        }

        @Override
        protected boolean shouldSynthesizeApprovedToolCompletion() {
            return true;
        }

        private volatile java.util.concurrent.Executor permissionExecutor = Runnable::run;
        private volatile Duration promptRetryAfter;

        void setPromptRetryAfter(Duration wait) {
            this.promptRetryAfter = wait;
        }

        @Override
        protected Duration promptRetryAfter(@NotNull JsonRpcException error) {
            return promptRetryAfter;
        }

        void setPermissionExecutor(java.util.concurrent.Executor executor) {
            this.permissionExecutor = executor;
        }

        @Override
        protected java.util.concurrent.Executor permissionRequestExecutor() {
            return permissionExecutor;
        }

        @Override
        protected @NotNull List<String> buildCommand(String cwd, int mcpPort) {
            return List.of("echo", "test");
        }

        @Override
        String loadResumeSessionId() {
            return null;
        }

        @Override
        int getTurnTimeoutSeconds() {
            return 600;
        }

        @Override
        int getInactivityTimeoutSeconds() {
            return 600;
        }

        @Override
        protected int resolveMcpPort() {
            return 0;
        }

        @Override
        protected void onSessionCreated(String sessionId) {
            // no-op for tests
        }

        @Override
        protected void beforeCreateSession() {
            // no-op for tests
        }

        @Override
        protected void tryBranchSessionAtStartup() {
            // no-op for tests
        }
    }
}
