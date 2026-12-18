package com.github.catatafishen.agentbridge.client.acp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The agent file Kiro reads must name the AgentBridge MCP server as {@code @agentbridge}.
 * With {@code @agentbridge/*}, Kiro CLI 2.16 was reported to load none of its tools (#986).
 */
class KiroClientAgentDefinitionTest {

    private static List<String> strings(JsonArray array) {
        List<String> out = new ArrayList<>();
        for (JsonElement e : array) out.add(e.getAsString());
        return out;
    }

    @Test
    void toolsReferenceTheWholeAgentbridgeServer() {
        JsonObject agent = KiroClient.buildAgentDefinitionStatic();
        assertEquals(List.of("@agentbridge", "web_fetch", "web_search"),
            strings(agent.getAsJsonArray("tools")));
    }

    @Test
    void allowedToolsReferenceTheWholeAgentbridgeServer() {
        JsonObject agent = KiroClient.buildAgentDefinitionStatic();
        assertEquals(List.of("@agentbridge"), strings(agent.getAsJsonArray("allowedTools")));
    }

    @Test
    void noEntryUsesTheSlashWildcardForm() {
        JsonObject agent = KiroClient.buildAgentDefinitionStatic();
        for (String key : List.of("tools", "allowedTools")) {
            for (String entry : strings(agent.getAsJsonArray(key))) {
                assertFalse(entry.endsWith("/*"), key + " holds " + entry);
            }
        }
    }

    @Test
    void nameAndDescriptionUnchanged() {
        JsonObject agent = KiroClient.buildAgentDefinitionStatic();
        assertEquals("intellij-task", agent.get("name").getAsString());
        assertEquals("IDE-only agent", agent.get("description").getAsString());
    }
}
