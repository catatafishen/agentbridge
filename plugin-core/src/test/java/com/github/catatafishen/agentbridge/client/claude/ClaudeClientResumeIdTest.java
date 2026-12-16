package com.github.catatafishen.agentbridge.client.claude;

import com.github.catatafishen.agentbridge.acp.protocol.PromptRequest;
import com.github.catatafishen.agentbridge.client.ClientException;
import com.github.catatafishen.agentbridge.client.ClientPromptException;
import com.github.catatafishen.agentbridge.model.ContentBlock;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Which CLI session the next prompt resumes ({@code --resume}). The ID must survive a first turn that never reaches a
 * successful {@code result}: its prompt is already in the CLI session that {@code init} named.
 */
class ClaudeClientResumeIdTest {

    private static final String INIT_FIRST = """
        {"type":"system","subtype":"init","session_id":"first-cli-id","slash_commands":[]}
        """;
    private static final String SUCCESS_FIRST = """
        {"type":"result","subtype":"success","session_id":"first-cli-id"}
        """;
    private static final String ANSWER = INIT_FIRST + SUCCESS_FIRST;

    /** The command lines the client started, in order. */
    private final List<List<String>> commands = new ArrayList<>();
    private final AtomicReference<ClaudeClient> clientRef = new AtomicReference<>();
    private final AtomicReference<String> sessionRef = new AtomicReference<>();

    @Test
    void aFirstTurnStoppedBeforeItsResultIsResumedByTheNextPrompt() throws Exception {
        // Stop is pressed after init; Claude never sends the result event.
        ClaudeClient client = clientRunningFirst(
            midRun(INIT_FIRST, c -> c.cancelSession(sessionRef.get()), SUCCESS_FIRST), ANSWER);

        String sessionId = start(client);
        prompt(client, sessionId, "first");
        prompt(client, sessionId, "second");

        assertNull(resumeId(commands.get(0)), "the first prompt starts a new CLI session");
        assertEquals("first-cli-id", resumeId(commands.get(1)));
    }

    @Test
    void aNewChatDuringTheFirstTurnIsNotUndoneByItsLateEvents() throws Exception {
        // New Chat does not stop the running prompt; its init and result arrive after the reset.
        String initAfterReset = INIT_FIRST + SUCCESS_FIRST;
        ClaudeClient client = clientRunningFirst(
            midRun("", ClaudeClient::clearPersistedSession, initAfterReset), ANSWER);

        String sessionId = start(client);
        prompt(client, sessionId, "first");
        prompt(client, sessionId, "second");

        assertNull(resumeId(commands.get(1)), "the reset chat starts a new CLI session");
    }

    @Test
    void aFirstTurnThatEndsInAnErrorIsResumedByTheNextPrompt() throws Exception {
        String failed = INIT_FIRST + """
            {"type":"result","subtype":"error","error":"rate limited","session_id":"first-cli-id"}
            """;
        ClaudeClient client = clientRunning(failed, ANSWER);

        String sessionId = start(client);
        assertThrows(ClientPromptException.class, () -> prompt(client, sessionId, "first"));
        prompt(client, sessionId, "second");

        assertEquals("first-cli-id", resumeId(commands.get(1)));
    }

    @Test
    void aFailedResumeDoesNotFollowInitToAFreshSession() throws Exception {
        // After an invalid --resume, Claude starts a fresh session and init names it.
        String freshAfterFailedResume = """
            {"type":"system","subtype":"init","session_id":"fresh-cli-id","slash_commands":[]}
            {"type":"result","subtype":"error","error":"session invalid","session_id":"fresh-cli-id"}
            """;
        ClaudeClient client = clientRunning(ANSWER, freshAfterFailedResume, ANSWER);

        String sessionId = start(client);
        prompt(client, sessionId, "first");
        assertThrows(ClientPromptException.class, () -> prompt(client, sessionId, "second"));
        prompt(client, sessionId, "third");

        assertEquals("first-cli-id", resumeId(commands.get(1)));
        assertEquals("first-cli-id", resumeId(commands.get(2)), "the known-good ID is kept");
    }

    @Test
    void aSuccessfulResultStillDecidesTheResumeId() throws Exception {
        String resultNamesAnother = INIT_FIRST + """
            {"type":"result","subtype":"success","session_id":"result-cli-id"}
            """;
        ClaudeClient client = clientRunning(resultNamesAnother, ANSWER);

        String sessionId = start(client);
        prompt(client, sessionId, "first");
        prompt(client, sessionId, "second");

        assertEquals("result-cli-id", resumeId(commands.get(1)));
    }

    /** A client whose n-th CLI run prints {@code outputs[n]}; the last output repeats. */
    private ClaudeClient clientRunning(@NotNull String first, @NotNull String... later)
        throws ReflectiveOperationException {
        return clientRunningFirst(stdoutOf(first), later);
    }

    /** A client whose first CLI run prints {@code first}, and its n-th later run {@code later[n]}; the last repeats. */
    private ClaudeClient clientRunningFirst(@NotNull InputStream first, @NotNull String... later)
        throws ReflectiveOperationException {
        ClaudeClient client = ClaudeCliTestFixtures.startedClient((cmd, env, workDir) -> {
            int run = commands.size();
            commands.add(List.copyOf(cmd));
            InputStream out = run == 0 ? first : stdoutOf(later[Math.min(run - 1, later.length - 1)]);
            return new ClaudeCliTestFixtures.FakeProcess(
                out, new ByteArrayOutputStream(), new ByteArrayInputStream(new byte[0]));
        });
        clientRef.set(client);
        return client;
    }

    private String start(@NotNull ClaudeClient client) {
        String sessionId = client.createSession(null);
        sessionRef.set(sessionId);
        return sessionId;
    }

    /** Stdout that prints {@code before}, runs {@code action} on the client, then prints {@code after}. */
    private InputStream midRun(@NotNull String before, @NotNull Consumer<ClaudeClient> action, @NotNull String after) {
        ByteArrayInputStream head = stdoutOf(before);
        ByteArrayInputStream tail = stdoutOf(after);
        return new InputStream() {
            private boolean acted;

            @Override
            public int read() {
                int b = head.read();
                if (b >= 0) return b;
                if (!acted) {
                    acted = true;
                    action.accept(clientRef.get());
                }
                return tail.read();
            }
        };
    }

    private static ByteArrayInputStream stdoutOf(@NotNull String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    private static void prompt(@NotNull ClaudeClient client, @NotNull String sessionId, @NotNull String text)
        throws ClientException, ClientPromptException {
        client.sendPrompt(new PromptRequest(sessionId, List.of(new ContentBlock.Text(text)), null, null), u -> {
        });
    }

    private static @Nullable String resumeId(@NotNull List<String> command) {
        int i = command.indexOf("--resume");
        return i >= 0 && i + 1 < command.size() ? command.get(i + 1) : null;
    }
}
