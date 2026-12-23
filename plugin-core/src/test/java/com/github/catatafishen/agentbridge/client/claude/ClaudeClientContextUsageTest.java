package com.github.catatafishen.agentbridge.client.claude;

import com.github.catatafishen.agentbridge.acp.protocol.PromptRequest;
import com.github.catatafishen.agentbridge.model.ContentBlock;
import com.github.catatafishen.agentbridge.model.SessionUpdate;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The context gauge figures {@link ClaudeClient} reports from the CLI's stream-json events. */
class ClaudeClientContextUsageTest {

    /** A turn with a main-agent message, a bigger sub-agent message, and a result naming two models' windows. */
    private static final String TURN = """
        {"type":"system","subtype":"init","session_id":"cli-1","slash_commands":[]}
        {"type":"assistant","message":{"id":"m1","model":"claude-main","content":[{"type":"text","text":"hi"}],\
        "usage":{"input_tokens":3,"cache_creation_input_tokens":40000,"cache_read_input_tokens":0,"output_tokens":7}}}
        {"type":"assistant","parent_tool_use_id":"tool-1","message":{"id":"s1","model":"claude-helper",\
        "content":[{"type":"text","text":"sub"}],"usage":{"input_tokens":90000,"output_tokens":5}}}
        {"type":"result","subtype":"success","session_id":"cli-1","total_cost_usd":0.01,\
        "usage":{"input_tokens":3,"cache_creation_input_tokens":40000,"output_tokens":12},\
        "modelUsage":{"claude-helper":{"contextWindow":1000000},"claude-main":{"contextWindow":200000}}}
        """;

    @Test
    void aTurnReportsTheMainAgentsContextAndItsModelsWindow() throws Exception {
        ClaudeClient client = ClaudeCliTestFixtures.clientPrinting(TURN);
        String sessionId = client.createSession(null);

        List<SessionUpdate> updates = prompt(client, sessionId);

        SessionUpdate.TurnUsage usage = only(updates, SessionUpdate.TurnUsage.class);
        assertEquals(40_010L, usage.contextUsed(), "the main agent's last request, not the sub-agent's");
        assertEquals(200_000L, usage.contextSize());
        assertEquals(40_003, usage.inputTokens(), "the main agent's prompt, cached part included");
        assertTrue(updates.stream().noneMatch(SessionUpdate.SessionUsage.class::isInstance),
            "no live reading before a turn named the window");
    }

    @Test
    void theNextTurnMovesTheGaugeWhileItRuns() throws Exception {
        ClaudeClient client = ClaudeCliTestFixtures.clientPrinting(TURN);
        String sessionId = client.createSession(null);
        prompt(client, sessionId);

        List<SessionUpdate> updates = prompt(client, sessionId);

        SessionUpdate.SessionUsage live = only(updates, SessionUpdate.SessionUsage.class);
        assertEquals(new SessionUpdate.SessionUsage(40_010, 200_000, null, null), live);
    }

    private static List<SessionUpdate> prompt(@NotNull ClaudeClient client, @NotNull String sessionId)
        throws Exception {
        List<SessionUpdate> updates = new ArrayList<>();
        client.sendPrompt(new PromptRequest(sessionId, List.of(new ContentBlock.Text("hi")), null, null), updates::add);
        return updates;
    }

    private static <T extends SessionUpdate> T only(@NotNull List<SessionUpdate> updates, @NotNull Class<T> type) {
        List<T> matching = updates.stream().filter(type::isInstance).map(type::cast).toList();
        assertEquals(1, matching.size(), "updates of type " + type.getSimpleName());
        return matching.getFirst();
    }
}
