package com.github.catatafishen.agentbridge.client.acp;

import com.github.catatafishen.agentbridge.model.PromptResponse;
import com.github.catatafishen.agentbridge.model.SessionUpdate;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CopilotClientTest {

    // ── DEFAULT_EXCLUDED_BUILT_IN_TOOLS ─────────────────────────────────

    private static Set<String> defaultExcludedTools() {
        return Set.of(CopilotClient.DEFAULT_EXCLUDED_BUILT_IN_TOOLS.split(","));
    }

    @Test
    void defaultExcludedToolsCoverFileAndSearchBuiltIns() {
        assertTrue(defaultExcludedTools().containsAll(List.of(
            "view", "edit", "create", "apply_patch", "str_replace_editor", "glob", "grep", "rg",
            "grep_search", "file_search", "search_code_subagent", "lsp")));
    }

    @Test
    void defaultExcludedToolsCoverShellBuiltInsAndTheirAsyncCompanions() {
        assertTrue(defaultExcludedTools().containsAll(List.of(
            "bash", "read_bash", "write_bash", "stop_bash", "list_bash",
            "powershell", "read_powershell", "write_powershell", "stop_powershell")));
    }

    @Test
    void defaultExcludedToolsKeepWebSubAgentTodoAndDiscoveryTools() {
        Set<String> excluded = defaultExcludedTools();
        for (String kept : List.of("web_fetch", "web_search", "sql", "session_store_sql", "task", "read_agent",
            "write_agent", "list_agents", "skill", "tool_search_tool", "report_intent", "task_complete")) {
            assertFalse(excluded.contains(kept), kept + " must stay available to the model");
        }
    }

    @Test
    void defaultExcludedToolsHaveNoBlankOrDuplicateEntries() {
        String[] names = CopilotClient.DEFAULT_EXCLUDED_BUILT_IN_TOOLS.split(",");
        assertEquals(names.length, Set.of(names).size());
        for (String name : names) {
            assertEquals(name.trim(), name);
            assertFalse(name.isEmpty());
        }
    }

    // ── shouldPromptForUnknownTool ──────────────────────────────────────

    private static final String DEFAULTS = CopilotClient.DEFAULT_EXCLUDED_BUILT_IN_TOOLS;

    @Test
    void unknownToolPromptsOncePerSession() {
        CopilotClient client = allocateClient();
        assertTrue(client.shouldPromptForUnknownTool("s1", "brand_new_tool", DEFAULTS));
        assertFalse(client.shouldPromptForUnknownTool("s1", "brand_new_tool", DEFAULTS));
        assertFalse(client.shouldPromptForUnknownTool("s1", "brand_new_tool", DEFAULTS));
    }

    @Test
    void unknownToolPromptsAgainInNewSession() {
        CopilotClient client = allocateClient();
        assertTrue(client.shouldPromptForUnknownTool("s1", "brand_new_tool", DEFAULTS));
        assertTrue(client.shouldPromptForUnknownTool("s2", "brand_new_tool", DEFAULTS));
        assertFalse(client.shouldPromptForUnknownTool("s2", "brand_new_tool", DEFAULTS));
    }

    @Test
    void differentUnknownToolsPromptSeparately() {
        CopilotClient client = allocateClient();
        assertTrue(client.shouldPromptForUnknownTool("s1", "tool_a", DEFAULTS));
        assertTrue(client.shouldPromptForUnknownTool("s1", "tool_b", DEFAULTS));
    }

    @Test
    void knownAndHumanReadableToolsNeverPrompt() {
        CopilotClient client = allocateClient();
        assertFalse(client.shouldPromptForUnknownTool("s1", "bash", DEFAULTS));
        assertFalse(client.shouldPromptForUnknownTool("s1", "web_fetch", DEFAULTS));
        assertFalse(client.shouldPromptForUnknownTool("s1", "Update review todo", DEFAULTS));
        assertFalse(client.shouldPromptForUnknownTool("s1", "agentbridge-read_file", DEFAULTS));
    }

    @Test
    void toolAlreadyExcludedByUserNeverPrompts() {
        assertFalse(allocateClient().shouldPromptForUnknownTool("s1", "brand_new_tool", "brand_new_tool"));
    }

    @Test
    void declinedKnownToolDoesNotConsumeThePromptForAnUnknownOne() {
        CopilotClient client = allocateClient();
        assertFalse(client.shouldPromptForUnknownTool("s1", "bash", DEFAULTS));
        assertTrue(client.shouldPromptForUnknownTool("s1", "brand_new_tool", DEFAULTS));
    }

    @Test
    void promptWithoutSessionIdIsStillDeduplicated() {
        CopilotClient client = allocateClient();
        assertTrue(client.shouldPromptForUnknownTool(null, "brand_new_tool", DEFAULTS));
        assertFalse(client.shouldPromptForUnknownTool(null, "brand_new_tool", DEFAULTS));
    }

    // ── unknownToolToOffer (parsed processUpdate path) ──────────────────

    private static SessionUpdate.ToolCall toolCall(String title) {
        return new SessionUpdate.ToolCall("id-" + title, title, null, null, null, null, null, null, null, null);
    }

    @Test
    void parsedAgentBridgeToolIsNotOfferedForExclusion() {
        // AcpMessageParser hands processUpdate the resolved title: "agentbridge-read_file" -> "read_file".
        CopilotClient client = allocateClient();
        assertNull(client.unknownToolToOffer(toolCall("read_file"), false, "s1", DEFAULTS, "read_file"::equals));
        assertEquals("brand_new_tool",
            client.unknownToolToOffer(toolCall("brand_new_tool"), false, "s1", DEFAULTS, "read_file"::equals));
    }

    @Test
    void registeredToolDoesNotConsumeThePromptSlot() {
        CopilotClient client = allocateClient();
        assertNull(client.unknownToolToOffer(toolCall("read_file"), false, "s1", DEFAULTS, id -> true));
        assertEquals("read_file", client.unknownToolToOffer(toolCall("read_file"), false, "s1", DEFAULTS, id -> false));
    }

    @Test
    void unknownToolToOfferIgnoresReplayedAndNonToolCallUpdates() {
        CopilotClient client = allocateClient();
        assertNull(client.unknownToolToOffer(toolCall("brand_new_tool"), true, "s1", DEFAULTS, id -> false));
        assertNull(client.unknownToolToOffer(
            new SessionUpdate.ToolCallUpdate("id", SessionUpdate.ToolCallStatus.COMPLETED, null, null, null),
            false, "s1", DEFAULTS, id -> false));
    }

    @Test
    void unknownToolToOfferIsOncePerSession() {
        CopilotClient client = allocateClient();
        assertEquals("brand_new_tool",
            client.unknownToolToOffer(toolCall("brand_new_tool"), false, "s1", DEFAULTS, id -> false));
        assertNull(client.unknownToolToOffer(toolCall("brand_new_tool"), false, "s1", DEFAULTS, id -> false));
    }

    // ── nested session server name ──────────────────────────────────────

    @Test
    void theChatsOwnClientUsesTheAgentbridgeServerName() {
        assertEquals("agentbridge", CopilotClient.serverNameFor(null));
    }

    @Test
    void aNestedSessionUsesAServerNameOfItsOwn() {
        String nested = CopilotClient.serverNameFor("nested:abcdef12");

        assertEquals(CopilotClient.NESTED_MCP_SERVER_NAME, nested);
        // Copilot rejects a client server named like one from its own config (~/.copilot/mcp-config.json).
        assertNotEquals(CopilotClient.serverNameFor(null), nested);
    }

    @Test
    void theNestedServerNameIsNotReadAsAToolOfTheChatsServer() {
        // Tool titles are "<server>-<tool>". "agentbridge-" must not be a prefix of the nested server's titles.
        String nestedTitle = CopilotClient.NESTED_MCP_SERVER_NAME + "-read_file";

        assertNull(CopilotClient.toolNameOf(nestedTitle, CopilotClient.serverNameFor(null)));
        assertEquals("read_file", CopilotClient.toolNameOf(nestedTitle, CopilotClient.NESTED_MCP_SERVER_NAME));
    }

    @Test
    void aToolTitleOfTheChatsServerIsNotATitleOfTheNestedServer() {
        assertNull(CopilotClient.toolNameOf("agentbridge-read_file", CopilotClient.NESTED_MCP_SERVER_NAME));
        assertEquals("read_file", CopilotClient.toolNameOf("agentbridge-read_file", "agentbridge"));
    }

    @Test
    void aTitleOfAnotherServerOrABuiltInIsNeverATitleOfOurServer() {
        assertNull(CopilotClient.toolNameOf("github-create_issue", "agentbridge"));
        assertNull(CopilotClient.toolNameOf("bash", "agentbridge"));
        assertNull(CopilotClient.toolNameOf("agentbridge", "agentbridge"));
    }

    // ── buildAgentDefinition (private static) ───────────────────────────

    @Test
    void buildAgentDefinition_format() throws Exception {
        String result = invokeBuildAgentDefinition(
            "test-agent", "A test agent",
            List.of("agentbridge/read_file", "agentbridge/search_text"),
            "  You are a test agent.\n  Do test things."
        );
        assertTrue(result.startsWith("---\n"));
        assertTrue(result.contains("name: test-agent\n"));
        assertTrue(result.contains("description: \"A test agent\"\n"));
        assertTrue(result.contains("tools:\n"));
        assertTrue(result.contains("  - agentbridge/read_file\n"));
        assertTrue(result.contains("  - agentbridge/search_text\n"));
        assertTrue(result.contains("---\n\n"));
        assertTrue(result.contains("You are a test agent."));
    }

    @Test
    void buildAgentDefinition_stripsLeadingWhitespace() throws Exception {
        String result = invokeBuildAgentDefinition("agent", "desc", List.of(), "\n\n  Body text");
        assertTrue(result.endsWith("Body text"));
    }

    @Test
    void buildAgentDefinition_emptyTools() throws Exception {
        String result = invokeBuildAgentDefinition("agent", "desc", List.of(), "prompt");
        assertTrue(result.contains("tools:\n---\n"));
    }

    @Test
    void defaultAgentInstructionsContainNoRepositoryOnlyHookPolicy() {
        String instructions = CopilotClient.defaultAgentInstructions();
        assertTrue(instructions.contains("project's configured AgentBridge hooks"));
        for (String repositoryOnlyMarker : List.of(
            "bot identity",
            "AGENTBRIDGE_BOT_TOKEN",
            "github-app.pem",
            "agentbridge-fixer",
            "pr-creation-tip",
            "pr-description-reminder",
            "bot-identity-reminder",
            "enforce-commit-author",
            "build-project-clear-cache",
            "enforce-http-bot-identity",
            "commit-message-quality-reminder",
            "enforce-agentbridge-gh-bot-identity",
            "generate-agentbridge-github-app-token",
            ".agentbridge/hooks/scripts"
        )) {
            assertFalse(instructions.contains(repositoryOnlyMarker), repositoryOnlyMarker);
        }
    }

    // ── merge (private static) ──────────────────────────────────────────

    @Test
    void merge_addsPrefixToMcpTools() throws Exception {
        List<String> result = invokeMerge(
            List.of("read_file", "search_text"),
            List.of("bash", "view")
        );
        assertEquals(4, result.size());
        assertEquals("agentbridge/read_file", result.get(0));
        assertEquals("agentbridge/search_text", result.get(1));
        assertEquals("bash", result.get(2));
        assertEquals("view", result.get(3));
    }

    @Test
    void merge_emptyLists() throws Exception {
        assertTrue(invokeMerge(List.of(), List.of()).isEmpty());
    }

    @Test
    void merge_onlyMcpTools() throws Exception {
        List<String> result = invokeMerge(List.of("git_status"), List.of());
        assertEquals(1, result.size());
        assertEquals("agentbridge/git_status", result.getFirst());
    }

    @Test
    void merge_onlyBuiltinTools() throws Exception {
        List<String> result = invokeMerge(List.of(), List.of("bash"));
        assertEquals(1, result.size());
        assertEquals("bash", result.getFirst());
    }

    // ── resolveAcpName (protected instance — Copilot-specific override) ─────

    @Test
    void resolveAcpName_mcpTool() throws Exception {
        assertEquals("read_file", invokeResolveAcpName("agentbridge-read_file", "read"));
    }

    @Test
    void resolveAcpName_knownBuiltinTool() throws Exception {
        assertEquals("bash", invokeResolveAcpName("bash", "execute"));
    }

    @Test
    void resolveAcpName_unknownFallsBackToKind() throws Exception {
        assertEquals("read", invokeResolveAcpName("Some unknown tool", "read"));
    }

    // ── Reflection helpers (private static methods) ───────────────────

    private static String invokeBuildAgentDefinition(String name, String description,
                                                     List<String> tools, String systemPrompt) throws Exception {
        Method m = CopilotClient.class.getDeclaredMethod("buildAgentDefinition",
            String.class, String.class, List.class, String.class);
        m.setAccessible(true);
        return (String) m.invoke(null, name, description, tools, systemPrompt);
    }

    @SuppressWarnings("unchecked")
    private static List<String> invokeMerge(List<String> mcpTools, List<String> builtinTools) throws Exception {
        Method m = CopilotClient.class.getDeclaredMethod("merge", List.class, List.class);
        m.setAccessible(true);
        return (List<String>) m.invoke(null, mcpTools, builtinTools);
    }

    private static String invokeResolveAcpName(String title, String kind) throws Exception {
        Method m = CopilotClient.class.getDeclaredMethod("resolveAcpName", String.class, String.class);
        m.setAccessible(true);
        return (String) m.invoke(allocateClient(), title, kind);
    }

    // ── resolveToolId (instance override — normalizes tool names) ──

    @Test
    void resolveToolId_stripsAgentbridgePrefix() throws Exception {
        assertEquals("read_file", invokeResolveToolId("agentbridge-read_file"));
    }

    @Test
    void resolveToolId_knownBuiltinTool() throws Exception {
        assertEquals("bash", invokeResolveToolId("bash"));
    }

    @Test
    void resolveToolId_humanReadableDescriptionPassedThrough() throws Exception {
        // Unrecognized titles (e.g. sub-agent task descriptions) are returned as-is.
        // ToolCallTracker corrects the display name once MCP execution correlates.
        assertEquals("Post review comment on PR 500", invokeResolveToolId("Post review comment on PR 500"));
    }

    @Test
    void resolveToolId_knownBuiltinToolCaseInsensitive() throws Exception {
        assertEquals("grep", invokeResolveToolId("Grep"));
    }

    // ── tryRecoverPromptException (instance override — timeout recovery) ─

    @Test
    void tryRecoverPromptException_directTimeoutReturnsEndTurn() throws Exception {
        PromptResponse r = invokeTryRecover(
            new java.util.concurrent.TimeoutException("timed out"));
        assertNotNull(r);
        assertEquals("end_turn", r.stopReason());
        assertNull(r.usage());
    }

    @Test
    void tryRecoverPromptException_wrappedTimeoutReturnsEndTurn() throws Exception {
        PromptResponse r = invokeTryRecover(
            new RuntimeException("wrap",
                new java.util.concurrent.TimeoutException("root")));
        assertNotNull(r);
        assertEquals("end_turn", r.stopReason());
    }

    @Test
    void tryRecoverPromptException_nonTimeoutReturnsNull() throws Exception {
        assertNull(invokeTryRecover(new java.io.IOException("network")));
    }

    // ── parseToolCallArguments (instance override — rawInput fallback) ───

    @Test
    void parseToolCallArguments_rawInputFallback() throws Exception {
        JsonObject raw = new JsonObject();
        raw.addProperty("command", "ls");
        JsonObject params = new JsonObject();
        params.add("rawInput", raw);
        JsonObject result = invokeParseToolCallArguments(params);
        assertNotNull(result);
        assertEquals("ls", result.get("command").getAsString());
    }

    @Test
    void parseToolCallArguments_neitherReturnsNull() throws Exception {
        JsonObject params = new JsonObject();
        params.addProperty("toolCallId", "abc");
        assertNull(invokeParseToolCallArguments(params));
    }

    // ── copilotHome (package-private static) ────────────────────────────

    @Test
    void copilotHome_returnsDotCopilotUnderUserHome() {
        Path home = CopilotClient.copilotHome();
        assertEquals(Path.of(System.getProperty("user.home"), ".copilot"), home);
    }

    // ── Reflection helpers (instance methods via Mockito) ───────────────

    private static CopilotClient allocateClient() {
        // JBR 25 restricts Mockito's CALLS_REAL_METHODS — construct directly.
        // Constructor only stores the project; null is acceptable for the methods tested here.
        return new CopilotClient(null);
    }

    private static String invokeResolveToolId(String title) throws Exception {
        Method m = CopilotClient.class.getDeclaredMethod("resolveToolId", String.class);
        m.setAccessible(true);
        return (String) m.invoke(allocateClient(), title);
    }

    private static PromptResponse invokeTryRecover(Exception cause) throws Exception {
        Method m = CopilotClient.class.getDeclaredMethod("tryRecoverPromptException", Exception.class);
        m.setAccessible(true);
        return (PromptResponse) m.invoke(allocateClient(), cause);
    }

    private static JsonObject invokeParseToolCallArguments(JsonObject params) throws Exception {
        Method m = CopilotClient.class.getDeclaredMethod("parseToolCallArguments", JsonObject.class);
        m.setAccessible(true);
        return (JsonObject) m.invoke(allocateClient(), params);
    }

    @Nested
    class MergeMcpConfig {

        @Test
        void createsNewConfigWhenNoneExists(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir) throws Exception {
            CopilotClient.mergeMcpConfigStatic(tempDir, "http://localhost:9876/mcp", "agentbridge", "http");

            java.nio.file.Path configPath = tempDir.resolve("mcp-config.json");
            assertTrue(java.nio.file.Files.exists(configPath));

            JsonObject root = JsonParser.parseString(
                java.nio.file.Files.readString(configPath)).getAsJsonObject();
            assertTrue(root.has("mcpServers"));
            JsonObject servers = root.getAsJsonObject("mcpServers");
            assertTrue(servers.has("agentbridge"));
            JsonObject entry = servers.getAsJsonObject("agentbridge");
            assertEquals("http", entry.get("type").getAsString());
            assertEquals("http://localhost:9876/mcp", entry.get("url").getAsString());
        }

        @Test
        void preservesExistingServers(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir) throws Exception {
            // Pre-populate with an existing server
            JsonObject existingServer = new JsonObject();
            existingServer.addProperty("type", "stdio");
            existingServer.addProperty("command", "some-server");
            JsonObject servers = new JsonObject();
            servers.add("my-server", existingServer);
            JsonObject root = new JsonObject();
            root.add("mcpServers", servers);

            java.nio.file.Path configPath = tempDir.resolve("mcp-config.json");
            java.nio.file.Files.writeString(configPath, root.toString());

            CopilotClient.mergeMcpConfigStatic(tempDir, "http://localhost:1234/mcp", "agentbridge", "http");

            JsonObject updated = JsonParser.parseString(
                java.nio.file.Files.readString(configPath)).getAsJsonObject();
            JsonObject updatedServers = updated.getAsJsonObject("mcpServers");

            // Existing server should still be there
            assertTrue(updatedServers.has("my-server"));
            assertEquals("stdio", updatedServers.getAsJsonObject("my-server").get("type").getAsString());

            // New server should be added
            assertTrue(updatedServers.has("agentbridge"));
            assertEquals("http://localhost:1234/mcp",
                updatedServers.getAsJsonObject("agentbridge").get("url").getAsString());
        }

        @Test
        void updatesExistingAgentbridgeEntry(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir) throws Exception {
            // Pre-populate with an old agentbridge entry
            JsonObject oldEntry = new JsonObject();
            oldEntry.addProperty("type", "http");
            oldEntry.addProperty("url", "http://localhost:9999/mcp");
            JsonObject servers = new JsonObject();
            servers.add("agentbridge", oldEntry);
            JsonObject root = new JsonObject();
            root.add("mcpServers", servers);

            java.nio.file.Files.writeString(tempDir.resolve("mcp-config.json"), root.toString());

            CopilotClient.mergeMcpConfigStatic(tempDir, "http://localhost:5555/mcp", "agentbridge", "http");

            JsonObject updated = JsonParser.parseString(
                java.nio.file.Files.readString(tempDir.resolve("mcp-config.json"))).getAsJsonObject();
            assertEquals("http://localhost:5555/mcp",
                updated.getAsJsonObject("mcpServers").getAsJsonObject("agentbridge")
                    .get("url").getAsString());
        }

        @Test
        void handlesCorruptedMcpServersField(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir) throws Exception {
            // mcpServers is a string instead of object
            JsonObject root = new JsonObject();
            root.addProperty("mcpServers", "corrupted");
            java.nio.file.Files.writeString(tempDir.resolve("mcp-config.json"), root.toString());

            CopilotClient.mergeMcpConfigStatic(tempDir, "http://localhost:4321/mcp", "agentbridge", "http");

            JsonObject updated = JsonParser.parseString(
                java.nio.file.Files.readString(tempDir.resolve("mcp-config.json"))).getAsJsonObject();
            // Should have replaced the corrupted field with a proper object
            assertTrue(updated.get("mcpServers").isJsonObject());
            assertTrue(updated.getAsJsonObject("mcpServers").has("agentbridge"));
        }
    }
}
