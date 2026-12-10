package com.github.catatafishen.agentbridge.client.acp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code OPENCODE_CONFIG_CONTENT} launch config: the deny rules, the AgentBridge MCP server and the
 * inline {@code explore} sub-agent.
 */
class OpenCodeInlineAgentConfigTest {

    private static final int MCP_PORT = 8642;

    private static JsonObject config() {
        return config(true);
    }

    private static JsonObject config(boolean mcpCodeMode) {
        Map<String, String> env = OpenCodeClient.buildInitConfig(MCP_PORT, () -> mcpCodeMode);
        String content = env.get("OPENCODE_CONFIG_CONTENT");
        assertNotNull(content, "OPENCODE_CONFIG_CONTENT must always be set");
        return JsonParser.parseString(content).getAsJsonObject();
    }

    @Test
    void definesTheReadOnlyExploreSubAgentInline() {
        JsonObject config = config();
        assertTrue(config.has("agents"), "config must define agents inline");

        JsonObject explore = config.getAsJsonObject("agents").getAsJsonObject("explore");
        assertNotNull(explore);
        assertEquals("subagent", explore.get("mode").getAsString());
        assertTrue(explore.get("description").getAsString().contains("read-only"));
        // No model pin: the subagent inherits the session model.
        assertNull(explore.get("model"), "explore must inherit the session model");

        // Permission.Ruleset: an ordered array of {action, resource, effect} rules.
        assertTrue(explore.get("permissions").isJsonArray(),
            "permissions must be a Ruleset array, got: " + explore.get("permissions"));
        var rules = explore.getAsJsonArray("permissions");
        // Exact rule count: 1 execute + 18 read-only MCP allows + 7 mutating MCP denies
        // + 3 native denies (edit, shell, question). Pinning the exact number so a
        // dropped category fails.
        assertEquals(29, rules.size(), "expected the full rule list, got " + rules.size());

        // First rule enables execute, the only path to MCP tools in Code Mode.
        JsonObject first = rules.get(0).getAsJsonObject();
        assertEquals("execute", first.get("action").getAsString());
        assertEquals("allow", first.get("effect").getAsString());
        assertEquals("*", first.get("resource").getAsString());

        // Spot-check rules by action: read-only MCP tools allowed, mutating ones
        // and mutating native tools denied.
        assertEquals("allow", effectOf(rules, "agentbridge_read_file"));
        assertEquals("allow", effectOf(rules, "agentbridge_search_symbols"));
        // All 7 mutating plugin MCP tools must be denied, not just a sample.
        for (String mutating : List.of(
                "agentbridge_write_file", "agentbridge_edit_text", "agentbridge_delete_file",
                "agentbridge_git_commit", "agentbridge_git_stage", "agentbridge_run_command",
                "agentbridge_build_project")) {
            assertEquals("deny", effectOf(rules, mutating), mutating + " must be denied");
        }
        assertEquals("deny", effectOf(rules, "edit"));
        assertEquals("deny", effectOf(rules, "shell"));
        assertEquals("deny", effectOf(rules, "question"));
        // write/patch/bash are not actions (edit covers the write and patch tools,
        // bash is shell), so they must not appear as rules.
        assertNull(effectOf(rules, "write"));
        assertNull(effectOf(rules, "patch"));
        assertNull(effectOf(rules, "bash"));
        // Allowlist semantics: native read tools are intentionally NOT listed
        // (unlisted = not exposed to the subagent).
        assertNull(effectOf(rules, "read"));
        assertNull(effectOf(rules, "bash_mcp"));

        // ConfigAgent.Info.system is a plain string carrying the bundled
        // explore prompt, with its frontmatter stripped.
        assertTrue(explore.get("system").isJsonPrimitive(),
            "system must be a string, got: " + explore.get("system"));
        String prompt = explore.get("system").getAsString();
        assertFalse(prompt.startsWith("---"), "frontmatter must be stripped, got: "
            + prompt.substring(0, Math.min(40, prompt.length())));
        assertTrue(prompt.contains("read-only"), "bundled explore prompt expected");
        assertFalse(prompt.contains("model:"), "the file's model pin must not leak into the prompt");
    }

    /** Effect of the LAST rule matching the action (rules are an ordered list). */
    private static String effectOf(com.google.gson.JsonArray rules, String action) {
        String effect = null;
        for (var e : rules) {
            JsonObject r = e.getAsJsonObject();
            if (action.equals(r.get("action").getAsString())) {
                effect = r.get("effect").getAsString();
            }
        }
        return effect;
    }

    @Test
    void deniesOpenCodesOwnToolsThatBypassTheIde() {
        JsonObject config = config();
        assertTrue(config.get("permissions").isJsonArray(),
            "permissions must be a Ruleset array, got: " + config.get("permissions"));

        var rules = config.getAsJsonArray("permissions");
        assertEquals(OpenCodeClient.actionsToDeny().size(), rules.size());
        for (String action : OpenCodeClient.actionsToDeny()) {
            assertEquals("deny", effectOf(rules, action), action + " must be denied");
        }
        // question denied so agents ask through the plugin's prompt_user MCP tool.
        assertEquals("deny", effectOf(rules, "question"));
    }

    @Test
    void leavesTheTodoListAlone() {
        // A to-do list touches neither files nor the shell, so it does not bypass the IDE.
        assertNull(effectOf(config().getAsJsonArray("permissions"), "todowrite"));
    }

    @Test
    void sendsNoV1PermissionMap() {
        assertFalse(config().has("permission"));
    }

    @Test
    void declaresAgentBridgeMcpServerInConfig() {
        JsonObject server = config().getAsJsonObject("mcp")
            .getAsJsonObject("servers").getAsJsonObject("agentbridge");
        assertEquals("remote", server.get("type").getAsString());
        assertEquals("http://127.0.0.1:" + MCP_PORT + "/mcp", server.get("url").getAsString());
        assertFalse(server.get("oauth").getAsBoolean(), "loopback endpoint must not start OAuth");
    }

    @Test
    void leavesCodeModeToOpenCodeWhenEnabled() {
        JsonObject server = config(true).getAsJsonObject("mcp")
            .getAsJsonObject("servers").getAsJsonObject("agentbridge");
        assertFalse(server.has("codemode"), "OpenCode's own default (Code Mode on) applies");
    }

    @Test
    void disablesCodeModeForAgentBridgeWhenTurnedOff() {
        JsonObject server = config(false).getAsJsonObject("mcp")
            .getAsJsonObject("servers").getAsJsonObject("agentbridge");
        assertFalse(server.get("codemode").getAsBoolean());
    }

    @Test
    void withoutMcpPortThereIsNoMcpEvenWithCodeModeOff() {
        Map<String, String> env = OpenCodeClient.buildInitConfig(0, () -> false);
        assertFalse(JsonParser.parseString(env.get("OPENCODE_CONFIG_CONTENT")).getAsJsonObject().has("mcp"));
    }

    @Test
    void stripFrontmatterRemovesFenceAndKeepsBody() {
        String prompt = OpenCodeClient.stripFrontmatter(
            "---\nname: explore\nmodel: pinned\n---\n\nYou are a read-only explorer.\n");
        assertEquals("You are a read-only explorer.", prompt);
    }

    @Test
    void stripFrontmatterUnclosedFenceFailsSafe() {
        assertNull(OpenCodeClient.stripFrontmatter("---\nname: explore\nmodel: pinned\n"),
            "an unclosed frontmatter fence must yield no prompt (no inline agent)");
    }

    @Test
    void stripFrontmatterKeepsBodyHorizontalRules() {
        // A '---' line in the BODY (markdown horizontal rule) must survive; only a
        // line before the closing fence ends the frontmatter.
        String prompt = OpenCodeClient.stripFrontmatter(
            "---\nname: explore\n---\nIntro\n\n---\n\nAfter the rule\n");
        assertEquals("Intro\n\n---\n\nAfter the rule", prompt);
    }

    @Test
    void stripFrontmatterWithoutFrontmatterIsTrimmed() {
        assertEquals("Just a prompt", OpenCodeClient.stripFrontmatter("  Just a prompt  "));
        assertNull(OpenCodeClient.stripFrontmatter("   "), "blank content yields no prompt");
    }
}
