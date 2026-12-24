package com.github.catatafishen.agentbridge.services.web;

import com.github.catatafishen.agentbridge.bridge.ContextFileRef;
import com.github.catatafishen.agentbridge.bridge.EntryData;
import com.github.catatafishen.agentbridge.bridge.FileRef;
import com.github.catatafishen.agentbridge.bridge.NudgeSource;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebChatSerializerTest {

    @Test
    void everyEntryHasIdTypeAndTimestamp() {
        JsonObject json = WebChatSerializer.entry(new EntryData.Text("Hi", "2026-01-01T00:00:00Z", "", "", "t1"));
        assertEquals("t1", json.get("id").getAsString());
        assertEquals("text", json.get("type").getAsString());
        assertEquals("2026-01-01T00:00:00Z", json.get("ts").getAsString());
        assertEquals("Hi", json.get("text").getAsString());
    }

    @Test
    void aPromptListsItsContextFiles() {
        JsonObject json = WebChatSerializer.entry(new EntryData.Prompt(
            "Fix it", "ts", List.of(new ContextFileRef("A.java", "/src/A.java", 12)), "p1"));
        assertEquals("prompt", json.get("type").getAsString());
        assertEquals("Fix it", json.get("text").getAsString());
        JsonObject file = json.getAsJsonArray("files").get(0).getAsJsonObject();
        assertEquals("A.java", file.get("name").getAsString());
        assertEquals("/src/A.java", file.get("path").getAsString());
        assertEquals(12, file.get("line").getAsInt());
    }

    @Test
    void aPromptWithoutContextFilesHasAnEmptyList() {
        JsonObject json = WebChatSerializer.entry(new EntryData.Prompt("Fix it"));
        assertEquals(0, json.getAsJsonArray("files").size());
    }

    @Test
    void thinkingIsItsOwnType() {
        JsonObject json = WebChatSerializer.entry(new EntryData.Thinking("hmm"));
        assertEquals("thinking", json.get("type").getAsString());
        assertEquals("hmm", json.get("text").getAsString());
    }

    @Test
    void aToolCallCarriesStatusInputAndOutput() {
        EntryData.ToolCall tool = new EntryData.ToolCall("Read file", "{\"path\":\"a\"}", "read");
        tool.setStatus("completed");
        tool.setResult("content");
        tool.setPluginTool("read_file");
        JsonObject json = WebChatSerializer.entry(tool);
        assertEquals("tool", json.get("type").getAsString());
        assertEquals("Read file", json.get("title").getAsString());
        assertEquals("read", json.get("kind").getAsString());
        assertEquals("completed", json.get("status").getAsString());
        assertEquals("{\"path\":\"a\"}", json.get("arguments").getAsString());
        assertEquals("content", json.get("result").getAsString());
        assertEquals("read_file", json.get("tool").getAsString());
        assertFalse(json.get("denied").getAsBoolean());
        assertFalse(json.has("resultTruncated"));
    }

    @Test
    void aToolCallWithoutOutputYetHasANullResult() {
        JsonObject json = WebChatSerializer.entry(new EntryData.ToolCall("Read file"));
        assertTrue(json.get("result").isJsonNull());
        assertTrue(json.get("status").isJsonNull());
    }

    @Test
    void longToolOutputIsCutAndMarked() {
        EntryData.ToolCall tool = new EntryData.ToolCall("Run");
        tool.setResult("x".repeat(WebChatSerializer.MAX_DETAIL_CHARS + 1));
        JsonObject json = WebChatSerializer.entry(tool);
        assertEquals(WebChatSerializer.MAX_DETAIL_CHARS, json.get("result").getAsString().length());
        assertTrue(json.get("resultTruncated").getAsBoolean());
    }

    @Test
    void toolOutputAtTheLimitIsSentWhole() {
        EntryData.ToolCall tool = new EntryData.ToolCall("Run");
        tool.setResult("x".repeat(WebChatSerializer.MAX_DETAIL_CHARS));
        assertFalse(WebChatSerializer.entry(tool).has("resultTruncated"));
    }

    @Test
    void aDeniedToolCallSaysWhy() {
        EntryData.ToolCall tool = new EntryData.ToolCall("Run");
        tool.setAutoDenied(true);
        tool.setDenialReason("Not allowed");
        JsonObject json = WebChatSerializer.entry(tool);
        assertTrue(json.get("denied").getAsBoolean());
        assertEquals("Not allowed", json.get("denialReason").getAsString());
    }

    @Test
    void aSubAgentCarriesItsTypeResultAndTranscript() {
        EntryData.SubAgent subAgent = new EntryData.SubAgent("Explore", "Find usages", "prompt text");
        subAgent.setStatus("completed");
        subAgent.setResult("3 usages");
        subAgent.setChildren(List.of(new EntryData.Text("inner")));
        JsonObject json = WebChatSerializer.entry(subAgent);
        assertEquals("subagent", json.get("type").getAsString());
        assertEquals("Explore", json.get("agentType").getAsString());
        assertEquals("Find usages", json.get("description").getAsString());
        assertEquals("prompt text", json.get("prompt").getAsString());
        assertEquals("3 usages", json.get("result").getAsString());
        JsonObject child = json.getAsJsonArray("children").get(0).getAsJsonObject();
        assertEquals("text", child.get("type").getAsString());
        assertEquals("inner", child.get("text").getAsString());
        assertFalse(json.has("childrenTruncated"));
    }

    @Test
    void aRunningSubAgentHasNoTranscriptYet() {
        JsonObject json = WebChatSerializer.entry(new EntryData.SubAgent("Explore", "Find usages", "p"));
        assertEquals(0, json.getAsJsonArray("children").size());
    }

    @Test
    void aLongSubAgentTranscriptKeepsItsNewestEntries() {
        EntryData.SubAgent subAgent = new EntryData.SubAgent("Explore", "Find usages", "p");
        List<EntryData> children = new ArrayList<>();
        for (int i = 0; i < WebChatSerializer.MAX_SUBAGENT_CHILDREN + 5; i++) children.add(new EntryData.Text("t" + i));
        subAgent.setChildren(children);
        JsonObject json = WebChatSerializer.entry(subAgent);
        assertEquals(WebChatSerializer.MAX_SUBAGENT_CHILDREN, json.getAsJsonArray("children").size());
        assertEquals("t5", json.getAsJsonArray("children").get(0).getAsJsonObject().get("text").getAsString());
        assertTrue(json.get("childrenTruncated").getAsBoolean());
    }

    @Test
    void turnStatsCarryTheNumbersOfTheTurn() {
        JsonObject json = WebChatSerializer.entry(
            new EntryData.TurnStats("turn-1", 4200, 1000, 200, 0.05, 3, 10, 2, "model-x"));
        assertEquals("stats", json.get("type").getAsString());
        assertEquals(4200, json.get("durationMs").getAsLong());
        assertEquals(1000, json.get("inputTokens").getAsLong());
        assertEquals(200, json.get("outputTokens").getAsLong());
        assertEquals(0.05, json.get("costUsd").getAsDouble());
        assertEquals(3, json.get("toolCalls").getAsInt());
        assertEquals(10, json.get("linesAdded").getAsInt());
        assertEquals(2, json.get("linesRemoved").getAsInt());
        assertEquals("model-x", json.get("model").getAsString());
    }

    @Test
    void contextFilesAreListed() {
        JsonObject json = WebChatSerializer.entry(
            new EntryData.ContextFiles(List.of(new FileRef("A.java", "/src/A.java"))));
        assertEquals("files", json.get("type").getAsString());
        assertEquals("/src/A.java",
            json.getAsJsonArray("files").get(0).getAsJsonObject().get("path").getAsString());
    }

    @Test
    void aStatusCarriesIconAndMessage() {
        JsonObject json = WebChatSerializer.entry(new EntryData.Status("warning", "Rate limited"));
        assertEquals("status", json.get("type").getAsString());
        assertEquals("warning", json.get("icon").getAsString());
        assertEquals("Rate limited", json.get("message").getAsString());
    }

    @Test
    void aSeparatorNamesTheAgent() {
        JsonObject json = WebChatSerializer.entry(new EntryData.SessionSeparator("ts", "Claude"));
        assertEquals("separator", json.get("type").getAsString());
        assertEquals("Claude", json.get("agent").getAsString());
        assertEquals("ts", json.get("ts").getAsString());
    }

    @Test
    void aNudgeSaysWhereItCameFrom() {
        JsonObject json = WebChatSerializer.entry(new EntryData.Nudge(
            "Use the IDE tool", "n1", true, "ts", "e1", NudgeSource.NATIVE_TOOL_REPRIMAND));
        assertEquals("nudge", json.get("type").getAsString());
        assertEquals("Use the IDE tool", json.get("text").getAsString());
        assertEquals("native_tool_reprimand", json.get("source").getAsString());
    }
}
