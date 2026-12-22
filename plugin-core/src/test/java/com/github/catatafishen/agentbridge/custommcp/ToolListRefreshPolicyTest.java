package com.github.catatafishen.agentbridge.custommcp;

import com.github.catatafishen.agentbridge.client.claude.ClaudeClient;
import com.github.catatafishen.agentbridge.services.AgentProfileManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("ToolListRefreshPolicy")
class ToolListRefreshPolicyTest {

    @Test
    @DisplayName("Koog lists tools every turn, so it needs no restart notice")
    void koogIsLive() {
        assertTrue(ToolListRefreshPolicy.picksUpToolChangesLive(AgentProfileManager.KOOG_PROFILE_ID));
        assertFalse(ToolListRefreshPolicy.needsRestartNotice(AgentProfileManager.KOOG_PROFILE_ID, true));
    }

    @Test
    @DisplayName("an agent not confirmed to re-list tools gets the notice while connected")
    void unconfirmedAgentGetsNotice() {
        assertFalse(ToolListRefreshPolicy.picksUpToolChangesLive(ClaudeClient.PROFILE_ID));
        assertTrue(ToolListRefreshPolicy.needsRestartNotice(ClaudeClient.PROFILE_ID, true));
    }

    @Test
    @DisplayName("no agent connected means no notice: the next session lists tools afresh")
    void disconnectedNeedsNoNotice() {
        assertFalse(ToolListRefreshPolicy.needsRestartNotice(ClaudeClient.PROFILE_ID, false));
    }

    @Test
    @DisplayName("an unknown profile is not trusted to pick up changes")
    void unknownProfile() {
        assertFalse(ToolListRefreshPolicy.picksUpToolChangesLive(null));
        assertTrue(ToolListRefreshPolicy.needsRestartNotice(null, true));
    }
}
