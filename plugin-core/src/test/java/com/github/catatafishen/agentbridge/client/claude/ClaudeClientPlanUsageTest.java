package com.github.catatafishen.agentbridge.client.claude;

import com.github.catatafishen.agentbridge.acp.protocol.PromptRequest;
import com.github.catatafishen.agentbridge.model.ContentBlock;
import com.github.catatafishen.agentbridge.model.PlanUsage;
import com.github.catatafishen.agentbridge.services.AgentProfile;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ClaudeClientPlanUsageTest {

    private static final String PROFILE_ID = "claude-work";

    @Test
    void theRateLimitEventsOfATurnReachThePlanUsageUnderTheProfileId() throws Exception {
        String events = """
            {"type":"system","subtype":"init","session_id":"cli-sess-1"}
            {"type":"rate_limit_event","rate_limit_info":{"unifiedWindows":{"five_hour":{"utilization":0.37,"resetsAt":1797858000}}}}
            {"type":"assistant","message":{"id":"m1","role":"assistant","content":[{"type":"text","text":"Hi"}]}}
            {"type":"rate_limit_event","rate_limit_info":{"status":"rejected","errorCode":"credits_required"}}
            {"type":"rate_limit_event","rate_limit_info":{"unifiedWindows":{"five_hour":{"utilization":0.38,"resetsAt":1797858000}}}}
            {"type":"result","subtype":"success","result":"Hi","session_id":"cli-sess-1"}
            """;
        ClaudeClient client = ClaudeCliTestFixtures.clientPrinting(events);
        Field profileField = ClaudeClient.class.getDeclaredField("profile");
        profileField.setAccessible(true);
        ((AgentProfile) profileField.get(client)).setId(PROFILE_ID);
        List<Map.Entry<String, PlanUsage>> reported = new ArrayList<>();
        client.setPlanUsageSink((profileId, usage) -> reported.add(Map.entry(profileId, usage)));

        String sessionId = client.createSession(null);
        client.sendPrompt(new PromptRequest(sessionId, List.of(new ContentBlock.Text("hi")), null, null), u -> {
        });

        assertEquals(2, reported.size(), "the event without windows is skipped");
        assertEquals(PROFILE_ID, reported.getFirst().getKey());
        assertEquals(0.37, reported.get(0).getValue().windows().getFirst().utilization());
        assertEquals(0.38, reported.get(1).getValue().windows().getFirst().utilization());
    }
}
