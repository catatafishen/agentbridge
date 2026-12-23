package com.github.catatafishen.agentbridge.client.claude;

import com.github.catatafishen.agentbridge.acp.protocol.PromptRequest;
import com.github.catatafishen.agentbridge.bridge.SessionOption;
import com.github.catatafishen.agentbridge.client.ClientException;
import com.github.catatafishen.agentbridge.client.ClientPromptException;
import com.github.catatafishen.agentbridge.model.ContentBlock;
import com.github.catatafishen.agentbridge.model.Model;
import com.github.catatafishen.agentbridge.model.PromptResponse;
import com.github.catatafishen.agentbridge.model.SessionUpdate;
import com.github.catatafishen.agentbridge.services.AgentProfile;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link ClaudeClient} stream parsing using ProcessFactory injection.
 * Verifies that SSE events from the Claude CLI are correctly parsed into SessionUpdates.
 */
class ClaudeClientStreamTest {

    private ClaudeClient client;
    private List<SessionUpdate> updates;
    private Consumer<SessionUpdate> onUpdate;

    @BeforeEach
    void setUp() {
        updates = new ArrayList<>();
        onUpdate = updates::add;
    }

    private ClaudeClient createClient(String sseEvents) throws Exception {
        return ClaudeCliTestFixtures.clientPrinting(sseEvents);
    }

    private ClaudeClient createClient(ClaudeClient.ProcessFactory factory) throws Exception {
        return ClaudeCliTestFixtures.startedClient(factory);
    }

    /** Every CLI process prints the models answer. */
    private static ClaudeClient.ProcessFactory modelsOnly() {
        byte[] out = ClaudeCliTestFixtures.MODELS_RESPONSE.getBytes(StandardCharsets.UTF_8);
        return (cmd, env, workDir) -> new ClaudeCliTestFixtures.FakeProcess(
            new ByteArrayInputStream(out), new ByteArrayOutputStream(), new ByteArrayInputStream(new byte[0]));
    }

    private static Field findField(Class<?> clazz, String name) {
        while (clazz != null) {
            try {
                return clazz.getDeclaredField(name);
            } catch (NoSuchFieldException e) {
                clazz = clazz.getSuperclass();
            }
        }
        throw new RuntimeException("Field not found: " + name);
    }

    @Nested
    class StreamParsing {

        @Test
        void assistantTextEvent() throws Exception {
            String events = """
                {"type":"system","session_id":"cli-sess-1"}
                {"type":"assistant","message":{"content":[{"type":"text","text":"Hello world"}]}}
                {"type":"result","subtype":"success","cost_usd":0.001,"usage":{"input_tokens":10,"output_tokens":5}}
                """;

            client = createClient(events);
            String sessionId = client.createSession(null);
            PromptRequest req = new PromptRequest(
                sessionId, List.of(new ContentBlock.Text("hi")), null, null);
            PromptResponse resp = client.sendPrompt(req, onUpdate);

            assertNotNull(resp);
            // sendPrompt wraps text chunks as AgentMessageChunk updates
            assertTrue(updates.stream().anyMatch(u -> u instanceof SessionUpdate.AgentMessageChunk));
        }

        @Test
        void thinkingBlockEvent() throws Exception {
            String events = """
                {"type":"system","session_id":"cli-sess-2"}
                {"type":"assistant","message":{"content":[{"type":"thinking","thinking":"Let me analyze this..."}]}}
                {"type":"result","subtype":"success","cost_usd":0.0}
                """;

            client = createClient(events);
            String sessionId = client.createSession(null);
            PromptRequest req = new PromptRequest(
                sessionId, List.of(new ContentBlock.Text("think")), null, null);
            client.sendPrompt(req, onUpdate);

            assertTrue(updates.stream().anyMatch(u -> u instanceof SessionUpdate.AgentThoughtChunk));
        }

        @Test
        void toolUseEvent() throws Exception {
            String events = """
                {"type":"system","session_id":"cli-sess-3"}
                {"type":"tool_use","id":"tool-1","name":"read_file","input":{"path":"/test.txt"}}
                {"type":"tool_result","tool_use_id":"tool-1","content":"file contents","is_error":false}
                {"type":"result","subtype":"success","cost_usd":0.0}
                """;

            client = createClient(events);
            String sessionId = client.createSession(null);
            PromptRequest req = new PromptRequest(
                sessionId, List.of(new ContentBlock.Text("read")), null, null);
            client.sendPrompt(req, onUpdate);

            assertTrue(updates.stream().anyMatch(u -> u instanceof SessionUpdate.ToolCall));
            assertTrue(updates.stream().anyMatch(u -> u instanceof SessionUpdate.ToolCallUpdate));
        }

        @Test
        void usageStatsEmitted() throws Exception {
            String events = """
                {"type":"system","session_id":"cli-sess-4"}
                {"type":"result","subtype":"success","cost_usd":0.05,"usage":{"input_tokens":100,"output_tokens":50},"total_cost_usd":0.10}
                """;

            client = createClient(events);
            String sessionId = client.createSession(null);
            PromptRequest req = new PromptRequest(
                sessionId, List.of(new ContentBlock.Text("test")), null, null);
            client.sendPrompt(req, onUpdate);

            assertTrue(updates.stream().anyMatch(u -> u instanceof SessionUpdate.TurnUsage));
        }

        @Test
        void inputTokensIncludeTheCachedPartOfThePrompt() throws Exception {
            client = createClient("""
                {"type":"result","subtype":"success","session_id":"cli-cache","usage":{"input_tokens":4,"cache_creation_input_tokens":1877,"cache_read_input_tokens":77654,"output_tokens":249}}
                """);
            client.sendPrompt(new PromptRequest(
                client.createSession(null), List.of(new ContentBlock.Text("hi")), null, null), onUpdate);

            assertEquals(List.of(new SessionUpdate.TurnUsage(79_535, 249, 0.0)),
                updates.stream().filter(SessionUpdate.TurnUsage.class::isInstance).toList());
        }

        @Test
        void eachTurnCostsTheDifferenceFromTheCliSessionsPreviousTotal() throws Exception {
            String[] runs = {
                """
                {"type":"result","subtype":"success","session_id":"cli-cost","usage":{"input_tokens":2,"output_tokens":5},"total_cost_usd":0.0076}
                """,
                """
                {"type":"result","subtype":"success","session_id":"cli-cost","usage":{"input_tokens":2,"output_tokens":5},"total_cost_usd":0.0102}
                """
            };
            AtomicInteger run = new AtomicInteger();
            client = createClient((cmd, env, workDir) -> new ClaudeCliTestFixtures.FakeProcess(
                new ByteArrayInputStream(runs[run.getAndIncrement()].getBytes(StandardCharsets.UTF_8)),
                new ByteArrayOutputStream(), new ByteArrayInputStream(new byte[0])));
            String sessionId = client.createSession(null);
            for (int i = 0; i < runs.length; i++) {
                client.sendPrompt(new PromptRequest(
                    sessionId, List.of(new ContentBlock.Text("turn " + i)), null, null), onUpdate);
            }

            List<Double> costs = updates.stream()
                .filter(SessionUpdate.TurnUsage.class::isInstance)
                .map(u -> ((SessionUpdate.TurnUsage) u).costUsd())
                .toList();
            assertEquals(2, costs.size());
            assertEquals(0.0076, costs.get(0), 1e-9);
            assertEquals(0.0026, costs.get(1), 1e-9);
        }

        @Test
        void aFailedRunsCostIsNotChargedToTheNextTurn() throws Exception {
            String[] runs = {
                """
                {"type":"result","subtype":"success","session_id":"cli-err","usage":{"input_tokens":2,"output_tokens":5},"total_cost_usd":0.10}
                """,
                """
                {"type":"result","subtype":"error","session_id":"cli-err","error":"Something went wrong","total_cost_usd":0.15}
                """,
                """
                {"type":"result","subtype":"success","session_id":"cli-err","usage":{"input_tokens":2,"output_tokens":5},"total_cost_usd":0.17}
                """
            };
            AtomicInteger run = new AtomicInteger();
            client = createClient((cmd, env, workDir) -> new ClaudeCliTestFixtures.FakeProcess(
                new ByteArrayInputStream(runs[run.getAndIncrement()].getBytes(StandardCharsets.UTF_8)),
                new ByteArrayOutputStream(), new ByteArrayInputStream(new byte[0])));
            String sessionId = client.createSession(null);
            for (int i = 0; i < runs.length; i++) {
                PromptRequest turn = new PromptRequest(
                    sessionId, List.of(new ContentBlock.Text("turn " + i)), null, null);
                if (i == 1) {
                    assertThrows(ClientPromptException.class, () -> client.sendPrompt(turn, onUpdate));
                } else {
                    client.sendPrompt(turn, onUpdate);
                }
            }

            List<Double> costs = updates.stream()
                .filter(SessionUpdate.TurnUsage.class::isInstance)
                .map(u -> ((SessionUpdate.TurnUsage) u).costUsd())
                .toList();
            assertEquals(2, costs.size());
            assertEquals(0.10, costs.get(0), 1e-9);
            assertEquals(0.02, costs.get(1), 1e-9);
        }

        @Test
        void aFailedResultFailsThePromptWithTheCliMessage() throws Exception {
            String events = """
                {"type":"system","session_id":"cli-sess-5"}
                {"type":"result","subtype":"error","error":"Something went wrong"}
                """;

            client = createClient(events);
            String sessionId = client.createSession(null);
            PromptRequest req = new PromptRequest(
                sessionId, List.of(new ContentBlock.Text("fail")), null, null);

            ClientPromptException e = assertThrows(ClientPromptException.class, () -> client.sendPrompt(req, onUpdate));
            assertEquals("Prompt failed for " + client.displayName() + ": Something went wrong", e.getMessage());
            assertTrue(e.isRecoverable(), "the CLI session survives a failed turn");
        }

        @Test
        void aRefusedRequestFailsThePromptAndItsNoticeIsNoAnswer() throws Exception {
            String notice = "Fable 5.2 requires usage credits. Switch to another model, or manage usage credits"
                + " at https://claude.ai/settings/usage, to continue.";
            String events = """
                {"type":"rate_limit_event","rate_limit_info":{"status":"rejected","errorCode":"credits_required"}}
                {"type":"assistant","message":{"id":"m1","model":"<synthetic>","role":"assistant","content":[{"type":"text","text":"%1$s"}],"usage":{"input_tokens":0,"output_tokens":0}},"error":"rate_limit","is_api_error_message":true,"api_error_status":429}
                {"type":"result","subtype":"success","is_error":true,"terminal_reason":"api_error","api_error_status":429,"api_error_code":"credits_required","api_error":"model_requires_usage_credits","result":"%1$s","session_id":"cli-sess-6","total_cost_usd":0.0001}
                """.formatted(notice);

            client = createClient(events);
            String sessionId = client.createSession(null);
            PromptRequest req = new PromptRequest(
                sessionId, List.of(new ContentBlock.Text("hi")), null, null);

            ClientPromptException e = assertThrows(ClientPromptException.class, () -> client.sendPrompt(req, onUpdate));
            assertEquals("Prompt failed for " + client.displayName() + ": " + notice, e.getMessage());
            assertTrue(e.isRecoverable());
            assertTrue(updates.stream().noneMatch(SessionUpdate.AgentMessageChunk.class::isInstance),
                "the CLI's notice is not shown as the model's answer");
            assertTrue(updates.stream().noneMatch(SessionUpdate.TurnUsage.class::isInstance),
                "a failed turn gets no stats line");
        }

        @Test
        void aFailedResultThatAsksToSignInIsAnAuthenticationError() throws Exception {
            String events = """
                {"type":"result","subtype":"success","is_error":true,"result":"Invalid API key · Please run /login"}
                """;

            client = createClient(events);
            String sessionId = client.createSession(null);
            PromptRequest req = new PromptRequest(
                sessionId, List.of(new ContentBlock.Text("hi")), null, null);

            ClientException e = assertThrows(ClientException.class, () -> client.sendPrompt(req, onUpdate));
            assertTrue(e.getMessage().contains("not authenticated"), e.getMessage());
        }

        @Test
        void aNoticeInATurnThatDoesNotFailIsShownAfterTheAnswer() throws Exception {
            String events = """
                {"type":"assistant","message":{"id":"m1","model":"claude-haiku-5-5","role":"assistant","content":[{"type":"text","text":"Partial answer"}]}}
                {"type":"assistant","message":{"id":"m2","model":"<synthetic>","role":"assistant","content":[{"type":"text","text":"Output limit reached."}]},"error":"max_output_tokens","is_api_error_message":true}
                {"type":"result","subtype":"success","is_error":false,"session_id":"cli-sess-7"}
                """;

            client = createClient(events);
            String sessionId = client.createSession(null);
            client.sendPrompt(new PromptRequest(sessionId, List.of(new ContentBlock.Text("hi")), null, null), onUpdate);

            String text = updates.stream()
                .filter(SessionUpdate.AgentMessageChunk.class::isInstance)
                .map(u -> ((ContentBlock.Text) ((SessionUpdate.AgentMessageChunk) u).content().get(0)).text())
                .reduce("", String::concat);
            assertEquals("Partial answer\nOutput limit reached.", text);
        }

        @Test
        void aSuccessfulResultAfterAFailedOneEndsTheTurnNormally() throws Exception {
            String events = """
                {"type":"result","subtype":"success","is_error":true,"api_error_status":529,"result":"Overloaded"}
                {"type":"result","subtype":"success","is_error":false,"session_id":"cli-sess-8"}
                """;

            client = createClient(events);
            String sessionId = client.createSession(null);
            PromptResponse response = client.sendPrompt(
                new PromptRequest(sessionId, List.of(new ContentBlock.Text("hi")), null, null), onUpdate);

            assertEquals("end_turn", response.stopReason());
        }

        @Test
        void emptyStreamReturnsEndTurn() throws Exception {
            // No events at all — just an empty stream
            client = createClient("");
            String sessionId = client.createSession(null);
            PromptRequest req = new PromptRequest(
                sessionId, List.of(new ContentBlock.Text("empty")), null, null);
            PromptResponse resp = client.sendPrompt(req, onUpdate);
            assertNotNull(resp);
        }

        @Test
        void resultEventExtractsSessionId() throws Exception {
            // A successful result decides the session ID. A system event only fills an unknown ID
            // (ClaudeClientResumeIdTest), so a failed resume cannot overwrite a known-good one.
            String events = """
                {"type":"system","session_id":"system-cli-id"}
                {"type":"result","subtype":"success","cost_usd":0.0,"session_id":"result-cli-id"}
                """;

            client = createClient(events);
            String sessionId = client.createSession(null);
            PromptRequest req = new PromptRequest(
                sessionId, List.of(new ContentBlock.Text("hi")), null, null);
            client.sendPrompt(req, onUpdate);

            // cliSessionIds holds the id from the result event.
            Field cliIdsField = findField(ClaudeClient.class, "cliSessionIds");
            cliIdsField.setAccessible(true);
            @SuppressWarnings("unchecked")
            java.util.Map<String, String> cliSessionIds =
                (java.util.Map<String, String>) cliIdsField.get(client);
            assertEquals("result-cli-id", cliSessionIds.get(sessionId));
        }

        @Test
        void errorResultDoesNotUpdateSessionId() throws Exception {
            // On an error result, cliSessionIds must NOT be updated — the last known-good ID
            // is preserved so the next prompt retries --resume rather than following Claude
            // to a potentially context-less fresh session.
            String goodEvents = """
                {"type":"result","subtype":"success","cost_usd":0.0,"session_id":"good-cli-id"}
                """;
            String errorEvents = """
                {"type":"result","subtype":"error","error":"session invalid","session_id":"fresh-cli-id"}
                """;

            // Use a stateful factory that serves good events on the first invocation and
            // error events on subsequent ones, so we can drive two prompts through the same
            // client without reflectively mutating the final processFactory field.
            AtomicInteger callCount = new AtomicInteger(0);
            client = createClient((cmd, env, workDir) -> {
                String events = callCount.getAndIncrement() == 0 ? goodEvents : errorEvents;
                return new ClaudeCliTestFixtures.FakeProcess(
                    new ByteArrayInputStream(events.getBytes(StandardCharsets.UTF_8)),
                    new ByteArrayOutputStream(),
                    new ByteArrayInputStream(new byte[0])
                );
            });

            String sessionId = client.createSession(null);
            client.sendPrompt(new PromptRequest(sessionId, List.of(new ContentBlock.Text("ok")), null, null), onUpdate);
            PromptRequest retry = new PromptRequest(sessionId, List.of(new ContentBlock.Text("retry")), null, null);
            assertThrows(ClientPromptException.class, () -> client.sendPrompt(retry, onUpdate));

            Field cliIdsField = findField(ClaudeClient.class, "cliSessionIds");
            cliIdsField.setAccessible(true);
            @SuppressWarnings("unchecked")
            java.util.Map<String, String> cliSessionIds =
                (java.util.Map<String, String>) cliIdsField.get(client);
            // Must still be the last known-good ID, not the fresh one from the error result.
            assertEquals("good-cli-id", cliSessionIds.get(sessionId));
        }

        @Test
        void systemInitEventPopulatesAvailableCommands() throws Exception {
            String events = """
                {"type":"system","subtype":"init","session_id":"cli-sess-slash","slash_commands":["clear","compact","context"]}
                {"type":"result","subtype":"success","cost_usd":0.0}
                """;

            client = createClient(events);
            String sessionId = client.createSession(null);
            PromptRequest req = new PromptRequest(
                sessionId, List.of(new ContentBlock.Text("hi")), null, null);
            client.sendPrompt(req, onUpdate);

            List<String> cmds = client.getAvailableCommands();
            assertEquals(List.of("/clear", "/compact", "/context"), cmds);
        }

        @Test
        void systemEventWithoutSubtypeDoesNotPopulateCommands() throws Exception {
            // A plain system event (no subtype) must not overwrite an empty command list
            String events = """
                {"type":"system","session_id":"cli-sess-no-init"}
                {"type":"result","subtype":"success","cost_usd":0.0}
                """;

            client = createClient(events);
            String sessionId = client.createSession(null);
            PromptRequest req = new PromptRequest(
                sessionId, List.of(new ContentBlock.Text("hi")), null, null);
            client.sendPrompt(req, onUpdate);

            assertTrue(client.getAvailableCommands().isEmpty());
        }

        @Test
        void multipleTextBlocks() throws Exception {
            String events = """
                {"type":"system","session_id":"cli-sess-multi"}
                {"type":"assistant","message":{"content":[{"type":"text","text":"Hello "},{"type":"text","text":"World"}]}}
                {"type":"result","subtype":"success","cost_usd":0.0}
                """;

            client = createClient(events);
            String sessionId = client.createSession(null);
            PromptRequest req = new PromptRequest(
                sessionId, List.of(new ContentBlock.Text("multi")), null, null);
            client.sendPrompt(req, onUpdate);

            // Two text blocks → two AgentMessageChunk updates
            long textChunks = updates.stream()
                .filter(u -> u instanceof SessionUpdate.AgentMessageChunk).count();
            assertEquals(2, textChunks);
        }
    }

    @Nested
    class StaticHelpers {

        @Test
        void extractErrorText_primitive() {
            JsonElement el = new JsonPrimitive("rate limit exceeded");
            assertEquals("rate limit exceeded", ClaudeClient.extractErrorText(el));
        }

        @Test
        void extractErrorText_objectWithMessage() {
            JsonObject obj = new JsonObject();
            obj.addProperty("message", "quota exceeded");
            assertEquals("quota exceeded", ClaudeClient.extractErrorText(obj));
        }

        @Test
        void extractErrorText_objectWithoutMessage() {
            JsonObject obj = new JsonObject();
            obj.addProperty("code", 429);
            assertEquals(obj.toString(), ClaudeClient.extractErrorText(obj));
        }

        @Test
        void isClaudeAuthError_true() {
            assertTrue(ClaudeClient.isClaudeAuthError("Please authenticate: not authenticated"));
        }

        @Test
        void isClaudeAuthError_false() {
            assertFalse(ClaudeClient.isClaudeAuthError("rate limit exceeded"));
        }

        @Test
        void safeGetInt_existing() {
            JsonObject obj = new JsonObject();
            obj.addProperty("tokens", 42);
            assertEquals(42, ClaudeClient.safeGetInt(obj, "tokens"));
        }

        @Test
        void safeGetInt_missing() {
            JsonObject obj = new JsonObject();
            assertEquals(0, ClaudeClient.safeGetInt(obj, "tokens"));
        }

        @Test
        void safeGetDouble_existing() {
            JsonObject obj = new JsonObject();
            obj.addProperty("cost", 0.05);
            assertEquals(0.05, ClaudeClient.safeGetDouble(obj, "cost"), 0.001);
        }

        @Test
        void safeGetDouble_missing() {
            JsonObject obj = new JsonObject();
            assertEquals(0.0, ClaudeClient.safeGetDouble(obj, "cost"), 0.001);
        }

        @Test
        void extractToolResultContent_stringContent() {
            JsonObject event = JsonParser.parseString(
                "{\"content\":\"file data here\"}").getAsJsonObject();
            assertEquals("file data here", ClaudeClient.extractToolResultContent(event));
        }

        @Test
        void extractProfileName_found() {
            List<String> args = List.of("--verbose", "--profile", "my-profile", "--model", "opus");
            assertEquals("my-profile", ClaudeClient.extractProfileName(args));
        }

        @Test
        void extractProfileName_notFound() {
            List<String> args = List.of("--verbose", "--model", "opus");
            assertEquals(null, ClaudeClient.extractProfileName(args));
        }

        @Test
        void extractImageBlocks_empty() {
            List<ContentBlock> blocks = List.of(new ContentBlock.Text("hello"));
            assertTrue(ClaudeClient.extractImageBlocks(blocks).isEmpty());
        }

        @Test
        void extractPromptText_concatenates() {
            List<ContentBlock> blocks = List.of(
                new ContentBlock.Text("Hello "),
                new ContentBlock.Text("World"));
            assertEquals("Hello World", ClaudeClient.extractPromptText(blocks));
        }
    }

    /**
     * Issue #1150: the CLI emits events (SessionStart hook output) before it reads stdin. The fake CLI
     * below only accepts stdin once its stdout is being read, so a client that writes the prompt before it
     * starts draining stdout deadlocks, as the real pipes do once ~30 KB of hook events fill them.
     */
    @Nested
    class PromptWrite {

        private static final String RESULT = """
            {"type":"system","session_id":"cli-sess-1"}
            {"type":"assistant","message":{"content":[{"type":"text","text":"done"}]}}
            {"type":"result","subtype":"success","cost_usd":0.0}
            """;

        /** stdout that reports when it is first read. */
        private static final class WatchedStdout extends ByteArrayInputStream {
            final CountDownLatch firstRead = new CountDownLatch(1);
            private final Runnable onFirstRead;

            WatchedStdout(String content, Runnable onFirstRead) {
                super(content.getBytes(StandardCharsets.UTF_8));
                this.onFirstRead = onFirstRead;
            }

            @Override
            public synchronized int read() {
                signal();
                return super.read();
            }

            @Override
            public synchronized int read(byte[] b, int off, int len) {
                signal();
                return super.read(b, off, len);
            }

            private void signal() {
                if (firstRead.getCount() > 0) {
                    firstRead.countDown();
                    onFirstRead.run();
                }
            }
        }

        /** stdin that blocks until stdout is being read, or fails, like a full pipe nobody drains. */
        private static final class StdinNeedingDrainedStdout extends OutputStream {
            final ByteArrayOutputStream received = new ByteArrayOutputStream();
            private final CountDownLatch stdoutDrained;

            StdinNeedingDrainedStdout(CountDownLatch stdoutDrained) {
                this.stdoutDrained = stdoutDrained;
            }

            @Override
            public void write(int b) throws IOException {
                awaitDrained();
                received.write(b);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                awaitDrained();
                received.write(b, off, len);
            }

            private void awaitDrained() throws IOException {
                try {
                    if (!stdoutDrained.await(5, TimeUnit.SECONDS)) {
                        throw new IOException("stdin is blocked while nobody reads the CLI output (pipe deadlock)");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
            }
        }

        private PromptRequest request(String sessionId) {
            return new PromptRequest(sessionId, List.of(new ContentBlock.Text("hello")), null, null);
        }

        @Test
        void promptIsWrittenWhileTheCliOutputIsAlreadyBeingRead() throws Exception {
            WatchedStdout stdout = new WatchedStdout(RESULT, () -> {
            });
            StdinNeedingDrainedStdout stdin = new StdinNeedingDrainedStdout(stdout.firstRead);
            client = createClient((cmd, env, workDir) -> new ClaudeCliTestFixtures.FakeProcess(
                stdout, stdin, new ByteArrayInputStream(new byte[0])));
            String sessionId = client.createSession(null);

            PromptResponse response = client.sendPrompt(request(sessionId), onUpdate);

            assertNotNull(response);
            assertTrue(updates.stream().anyMatch(u -> u instanceof SessionUpdate.AgentMessageChunk));
            String sent = stdin.received.toString(StandardCharsets.UTF_8);
            assertTrue(sent.contains("\"type\":\"user\"") && sent.contains("hello"), sent);
        }

        @Test
        void aPromptThatCouldNotBeWrittenFailsTheTurn() throws Exception {
            OutputStream brokenStdin = new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    throw new IOException("Pipe terminata");
                }
            };
            client = createClient((cmd, env, workDir) -> new ClaudeCliTestFixtures.FakeProcess(
                new ByteArrayInputStream(new byte[0]), brokenStdin, new ByteArrayInputStream(new byte[0])));
            String sessionId = client.createSession(null);

            ClientException e = assertThrows(ClientException.class, () -> client.sendPrompt(request(sessionId), onUpdate));

            assertTrue(e.getMessage().contains("Failed to write prompt to claude process"), e.getMessage());
            assertTrue(e.getMessage().contains("Pipe terminata"), e.getMessage());
        }

        @Test
        void aWriteThatFailsBecauseTheUserPressedStopIsNotAnError() throws Exception {
            // Stop kills the process, which breaks the pipe; the turn must end as cancelled, not as a write error.
            AtomicReference<String> session = new AtomicReference<>();
            OutputStream brokenStdin = new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    throw new IOException("Pipe terminata");
                }
            };
            WatchedStdout stdout = new WatchedStdout("", () -> client.cancelSession(session.get()));
            client = createClient((cmd, env, workDir) -> new ClaudeCliTestFixtures.FakeProcess(
                stdout, brokenStdin, new ByteArrayInputStream(new byte[0])));
            session.set(client.createSession(null));

            PromptResponse response = client.sendPrompt(request(session.get()), onUpdate);

            assertEquals("cancelled", response.stopReason());
        }

        /** Gives other threads a chance to write between the pieces of one logical message. */
        private static final class YieldingStream extends ByteArrayOutputStream {
            @Override
            public synchronized void write(byte[] b, int off, int len) {
                super.write(b, off, len);
                Thread.yield();
            }

            @Override
            public synchronized void write(int b) {
                super.write(b);
                Thread.yield();
            }
        }

        @Test
        void controlResponsesAndThePromptAreNeverInterleaved() throws Exception {
            // The prompt writer and the control-response writer share one CliStdin. It writes a whole
            // line under its own lock, so a line is never torn by the other writer.
            YieldingStream shared = new YieldingStream();
            ClaudeClient.CliStdin stdin = new ClaudeClient.CliStdin(shared);
            JsonObject controlRequest = JsonParser.parseString("""
                {"type":"control_request","subtype":"can_use_tool","requestId":"r"}
                """).getAsJsonObject();
            int perWriter = 300;
            CountDownLatch go = new CountDownLatch(1);
            Runnable prompts = () -> {
                try {
                    go.await();
                    for (int n = 0; n < perWriter; n++) {
                        ClaudeClient.writeJsonPromptToStdin(stdin, "prompt " + n, List.of());
                    }
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            };
            Runnable controls = () -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                for (int n = 0; n < perWriter; n++) {
                    ClaudeClient.respondToControlRequest(controlRequest, stdin);
                }
            };
            Thread[] threads = {new Thread(prompts), new Thread(prompts), new Thread(controls), new Thread(controls)};
            for (Thread t : threads) t.start();
            go.countDown();
            for (Thread t : threads) t.join();

            String[] lines = shared.toString(StandardCharsets.UTF_8).split("\n");
            assertEquals(4 * perWriter, lines.length);
            int userLines = 0;
            int controlLines = 0;
            for (String line : lines) {
                String type = JsonParser.parseString(line).getAsJsonObject().get("type").getAsString();
                if ("user".equals(type)) userLines++;
                else if ("control_response".equals(type)) controlLines++;
            }
            assertEquals(2 * perWriter, userLines);
            assertEquals(2 * perWriter, controlLines);
        }
    }

    @Nested
    class ControlResponse {

        @Test
        void respondToControlRequest_writesApproval() throws Exception {
            JsonObject event = JsonParser.parseString("""
                {"type":"control_request","requestId":"req-1","tool":"bash","command":"ls"}
                """).getAsJsonObject();

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ClaudeClient.respondToControlRequest(event, out);

            String written = out.toString(StandardCharsets.UTF_8);
            assertFalse(written.isEmpty());
            JsonObject response = JsonParser.parseString(written.trim()).getAsJsonObject();
            assertEquals("control_response", response.get("type").getAsString());
        }
    }

    @Nested
    class SessionOptions {

        @Test
        void withoutASessionModelTheDefaultEffortLevelsAreOffered() throws Exception {
            client = createClient("");
            List<SessionOption> options = client.listSessionOptions();
            assertEquals(1, options.size());
            assertEquals(List.of("", "low", "medium", "high", "max"), options.getFirst().values());
        }

        @Test
        void beforeASessionTheEffortLevelsAreThoseOfTheSavedModel() throws Exception {
            assertEquals(List.of("", "low", "medium", "high", "xhigh", "max"), effortValuesBeforeASession("haiku"));
            assertEquals(List.of(), effortValuesBeforeASession("claude-haiku-4-5-20251001"));
        }

        @Test
        void theSessionsModelWinsOverTheSavedModel() throws Exception {
            client = ClaudeCliTestFixtures.startedClient(modelsOnly(), () -> "claude-haiku-4-5-20251001");
            client.getAvailableModels();
            client.setModel(client.createSession(null), "claude-opus-4-6");
            assertEquals(List.of("", "low", "medium", "high", "max"), client.listSessionOptions().getFirst().values());
        }

        private List<String> effortValuesBeforeASession(String savedModel) throws Exception {
            client = ClaudeCliTestFixtures.startedClient(modelsOnly(), () -> savedModel);
            client.getAvailableModels();
            return client.listSessionOptions().stream().findFirst().map(SessionOption::values).orElse(List.of());
        }

        @Test
        void theEffortLevelsAreThoseOfTheSessionsModel() throws Exception {
            assertEquals(List.of("", "low", "medium", "high", "max"), effortValuesFor("claude-opus-4-6"));
            assertEquals(List.of("", "low", "medium", "high", "xhigh", "max"), effortValuesFor("haiku"));
        }

        @Test
        void aModelThatTakesNoEffortHasNoEffortOption() throws Exception {
            assertEquals(List.of(), effortValuesFor("claude-haiku-4-5-20251001"));
        }

        @Test
        void aModelTheCliDoesNotListGetsTheDefaultEffortLevels() throws Exception {
            assertEquals(List.of("", "low", "medium", "high", "max"), effortValuesFor("my-own-model"));
        }

        @Test
        void aLevelTheModelDoesNotTakeIsNotPassed() throws Exception {
            assertFalse(effortArgsFor("claude-opus-4-6", "xhigh").contains("--effort"));
            assertFalse(effortArgsFor("claude-haiku-4-5-20251001", "high").contains("--effort"));
        }

        @Test
        void aLevelTheModelTakesIsPassed() throws Exception {
            List<String> args = effortArgsFor("claude-opus-4-6", "max");
            assertEquals("max", args.get(args.indexOf("--effort") + 1));
            assertTrue(effortArgsFor("my-own-model", "xhigh").contains("--effort"));
        }

        private List<String> effortArgsFor(String modelId, String level) throws Exception {
            String result = """
                {"type":"result","subtype":"success","session_id":"cli-1"}
                """;
            AtomicReference<List<String>> promptCmd = new AtomicReference<>();
            client = createClient((cmd, env, workDir) -> {
                boolean prompt = cmd.contains("--model");
                if (prompt) promptCmd.set(List.copyOf(cmd));
                String out = prompt ? result : ClaudeCliTestFixtures.MODELS_RESPONSE;
                return new ClaudeCliTestFixtures.FakeProcess(
                    new ByteArrayInputStream(out.getBytes(StandardCharsets.UTF_8)),
                    new ByteArrayOutputStream(), new ByteArrayInputStream(new byte[0]));
            });
            client.getAvailableModels();
            String sessionId = client.createSession(null);
            client.setModel(sessionId, modelId);
            client.setSessionOption(sessionId, "effort", level);
            client.sendPrompt(new PromptRequest(sessionId, List.of(new ContentBlock.Text("hi")), null, null), onUpdate);
            return promptCmd.get();
        }

        @Test
        void theEffortOptionIsSavedPerModel() throws Exception {
            client = createClient(ClaudeCliTestFixtures.MODELS_RESPONSE);
            client.getAvailableModels();
            String sessionId = client.createSession(null);
            client.setModel(sessionId, "haiku");
            assertTrue(client.listSessionOptions().getFirst().dependsOnModel());
        }

        private List<String> effortValuesFor(String modelId) throws Exception {
            client = createClient(ClaudeCliTestFixtures.MODELS_RESPONSE);
            client.getAvailableModels();
            String sessionId = client.createSession(null);
            client.setModel(sessionId, modelId);
            return client.listSessionOptions().stream()
                .filter(o -> "effort".equals(o.key()))
                .findFirst()
                .map(SessionOption::values)
                .orElse(List.of());
        }
    }

    @Nested
    class AvailableModels {

        @Test
        void areTheModelsTheCliLists() throws Exception {
            client = createClient(ClaudeCliTestFixtures.MODELS_RESPONSE);
            assertEquals(List.of("default", "haiku", "claude-haiku-4-5-20251001", "claude-opus-4-6"),
                client.getAvailableModels().stream().map(Model::id).toList());
        }

        @Test
        void areTheCliAliasesWhenTheCliGivesNoList() throws Exception {
            client = createClient("");
            assertEquals(List.of("default", "opus", "sonnet", "fable", "haiku"),
                client.getAvailableModels().stream().map(Model::id).toList());
        }

        @Test
        void customModelsTheCliDoesNotListComeLastOnce() throws Exception {
            client = createClient(ClaudeCliTestFixtures.MODELS_RESPONSE);
            Field profileField = findField(ClaudeClient.class, "profile");
            profileField.setAccessible(true);
            ((AgentProfile) profileField.get(client)).setCustomCliModels(List.of(" my-model ", "haiku", "my-model", " "));
            List<String> ids = client.getAvailableModels().stream().map(Model::id).toList();
            assertEquals(List.of("default", "haiku", "claude-haiku-4-5-20251001", "claude-opus-4-6", "my-model"), ids);
        }

        @Test
        void aSavedModelTheCliDoesNotListIsKept() throws Exception {
            assertEquals(List.of("default", "haiku", "claude-haiku-4-5-20251001", "claude-opus-4-6", "opusplan"),
                idsWithSavedModel("opusplan"));
            assertEquals(List.of("default", "haiku", "claude-haiku-4-5-20251001", "claude-opus-4-6"),
                idsWithSavedModel("haiku"));
        }

        private List<String> idsWithSavedModel(String saved) throws Exception {
            client = ClaudeCliTestFixtures.startedClient(modelsOnly(), () -> saved);
            return client.getAvailableModels().stream().map(Model::id).toList();
        }

        @Test
        void areGroupedInThePicker() throws Exception {
            client = createClient("");
            assertTrue(client.supportsModelGrouping());
        }
    }
}
