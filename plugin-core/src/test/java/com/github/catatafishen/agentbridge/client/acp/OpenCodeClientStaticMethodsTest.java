package com.github.catatafishen.agentbridge.client.acp;

import com.github.catatafishen.agentbridge.client.AbstractClient;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the package-private static helpers in {@link OpenCodeClient}.
 */
class OpenCodeClientStaticMethodsTest {

    // ── stripToolPrefix ──────────────────────────────────────────────────────

    @Nested
    @DisplayName("stripToolPrefix")
    class StripToolPrefix {

        @Test
        @DisplayName("strips agentbridge_ prefix")
        void stripsPrefix() {
            assertEquals("read_file", OpenCodeClient.stripToolPrefix("agentbridge_read_file"));
        }

        @Test
        @DisplayName("strips prefix leaving empty string")
        void stripsPrefixLeavingEmpty() {
            assertEquals("", OpenCodeClient.stripToolPrefix("agentbridge_"));
        }

        @Test
        @DisplayName("no prefix returns unchanged")
        void noPrefixUnchanged() {
            assertEquals("read_file", OpenCodeClient.stripToolPrefix("read_file"));
        }

        @Test
        @DisplayName("empty string returns empty")
        void emptyString() {
            assertEquals("", OpenCodeClient.stripToolPrefix(""));
        }
    }

    // ── hasToolPrefix ────────────────────────────────────────────────────────

    @Nested
    @DisplayName("hasToolPrefix")
    class HasToolPrefix {

        @Test
        @DisplayName("returns true for agentbridge_ prefix")
        void trueWithPrefix() {
            assertTrue(OpenCodeClient.hasToolPrefix("agentbridge_read_file"));
        }

        @Test
        @DisplayName("returns false without prefix")
        void falseWithoutPrefix() {
            assertFalse(OpenCodeClient.hasToolPrefix("read_file"));
        }

        @Test
        @DisplayName("returns true for prefix only")
        void trueForPrefixOnly() {
            assertTrue(OpenCodeClient.hasToolPrefix("agentbridge_"));
        }

        @Test
        @DisplayName("returns false for empty string")
        void falseForEmpty() {
            assertFalse(OpenCodeClient.hasToolPrefix(""));
        }
    }

    @Nested
    @DisplayName("actionsToDeny")
    class ActionsToDeny {

        @Test
        @DisplayName("uses OpenCode's action names, not the old tool names")
        void actionNames() {
            List<String> actions = OpenCodeClient.actionsToDeny();

            assertEquals(8, actions.size());
            assertTrue(actions.contains("shell"), "the bash tool is checked as shell");
            assertTrue(actions.contains("question"), "question is denied in favor of prompt_user");
            for (String oldName : List.of("bash", "write", "patch", "ls", "lsp", "codesearch", "todoread", "todowrite")) {
                assertFalse(actions.contains(oldName), oldName + " is not an action to deny");
            }
        }
    }

    @Nested
    @DisplayName("builtInAgents")
    class BuiltInAgents {

        @Test
        @DisplayName("lists only the built-in modes; general and explore are sub-agents")
        void returnsBuiltInModes() {
            var agents = OpenCodeClient.builtInAgents();

            assertEquals(List.of("build", "plan"), agents.stream().map(AbstractClient.AgentMode::slug).toList());
            assertEquals("Build", agents.get(0).name());
            assertEquals("Plan", agents.get(1).name());
        }
    }

    // ── extractTaskSubAgentType ──────────────────────────────────────────────

    @Nested
    @DisplayName("extractTaskSubAgentType")
    class ExtractTaskSubAgentType {

        @Test
        @DisplayName("returns subagent_type from rawInput")
        void returnsExplore() {
            JsonObject params = new JsonObject();
            JsonObject rawInput = new JsonObject();
            rawInput.addProperty("subagent_type", "explore");
            params.add("rawInput", rawInput);

            assertEquals("explore", OpenCodeClient.extractTaskSubAgentType(params));
        }

        @Test
        @DisplayName("returns 'task' subagent_type")
        void returnsTask() {
            JsonObject params = new JsonObject();
            JsonObject rawInput = new JsonObject();
            rawInput.addProperty("subagent_type", "task");
            params.add("rawInput", rawInput);

            assertEquals("task", OpenCodeClient.extractTaskSubAgentType(params));
        }

        @Test
        @DisplayName("returns the 'agent' of OpenCode 2.3's subagent tool")
        void returnsSubagentToolAgent() {
            JsonObject params = new JsonObject();
            JsonObject rawInput = new JsonObject();
            rawInput.addProperty("agent", "explore");
            rawInput.addProperty("description", "Find usages");
            params.add("rawInput", rawInput);

            assertEquals("explore", OpenCodeClient.extractTaskSubAgentType(params));
        }

        @Test
        @DisplayName("subagent_type takes precedence over agent")
        void subagentTypeBeforeAgent() {
            JsonObject params = new JsonObject();
            JsonObject rawInput = new JsonObject();
            rawInput.addProperty("agent", "general");
            rawInput.addProperty("subagent_type", "explore");
            params.add("rawInput", rawInput);

            assertEquals("explore", OpenCodeClient.extractTaskSubAgentType(params));
        }

        @Test
        @DisplayName("blank or non-text agent returns 'general'")
        void blankOrNonTextAgent() {
            JsonObject blank = new JsonObject();
            JsonObject blankInput = new JsonObject();
            blankInput.addProperty("agent", " ");
            blank.add("rawInput", blankInput);
            JsonObject nested = new JsonObject();
            JsonObject nestedInput = new JsonObject();
            nestedInput.add("agent", new JsonObject());
            nested.add("rawInput", nestedInput);

            assertEquals("general", OpenCodeClient.extractTaskSubAgentType(blank));
            assertEquals("general", OpenCodeClient.extractTaskSubAgentType(nested));
        }

        @Test
        @DisplayName("empty rawInput returns 'general'")
        void emptyRawInput() {
            JsonObject params = new JsonObject();
            params.add("rawInput", new JsonObject());

            assertEquals("general", OpenCodeClient.extractTaskSubAgentType(params));
        }

        @Test
        @DisplayName("no rawInput returns 'general'")
        void noRawInput() {
            JsonObject params = new JsonObject();

            assertEquals("general", OpenCodeClient.extractTaskSubAgentType(params));
        }

        @Test
        @DisplayName("rawInput as string (not object) returns 'general'")
        void rawInputAsString() {
            JsonObject params = new JsonObject();
            params.addProperty("rawInput", "string");

            assertEquals("general", OpenCodeClient.extractTaskSubAgentType(params));
        }
    }

    // ── extractRawInputArgs ──────────────────────────────────────────────────

    @Nested
    @DisplayName("extractRawInputArgs")
    class ExtractRawInputArgs {

        @Test
        @DisplayName("returns rawInput object with entries")
        void returnsRawInputWithEntries() {
            JsonObject params = new JsonObject();
            JsonObject rawInput = new JsonObject();
            rawInput.addProperty("file", "test.java");
            rawInput.addProperty("line", 5);
            params.add("rawInput", rawInput);

            JsonObject result = OpenCodeClient.extractRawInputArgs(params);

            assertNotNull(result);
            assertEquals(2, result.entrySet().size());
            assertEquals("test.java", result.get("file").getAsString());
            assertEquals(5, result.get("line").getAsInt());
        }

        @Test
        @DisplayName("empty rawInput returns null")
        void emptyRawInput() {
            JsonObject params = new JsonObject();
            params.add("rawInput", new JsonObject());

            assertNull(OpenCodeClient.extractRawInputArgs(params));
        }

        @Test
        @DisplayName("no rawInput returns null")
        void noRawInput() {
            JsonObject params = new JsonObject();

            assertNull(OpenCodeClient.extractRawInputArgs(params));
        }

        @Test
        @DisplayName("rawInput as string returns null")
        void rawInputAsString() {
            JsonObject params = new JsonObject();
            params.addProperty("rawInput", "string");

            assertNull(OpenCodeClient.extractRawInputArgs(params));
        }
    }
}
