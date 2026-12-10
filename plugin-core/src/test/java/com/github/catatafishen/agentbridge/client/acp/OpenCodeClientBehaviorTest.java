package com.github.catatafishen.agentbridge.client.acp;

import com.github.catatafishen.agentbridge.client.AbstractClient;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.intellij.openapi.project.Project;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OpenCodeClientBehaviorTest {

    private static final Gson GSON = new Gson();

    @TempDir
    Path tempDir;

    @Test
    void buildPermissionConfigNeverIncludesDefaultAgent() {
        // default_agent is intentionally omitted because OpenCode v1.4.10+ rejects
        // subagent slugs (like "build") as the default_agent value.
        JsonObject config = GSON.fromJson(
            OpenCodeClient.buildPermissionConfig().get("OPENCODE_CONFIG_CONTENT"),
            JsonObject.class
        );

        assertFalse(config.has("default_agent"));
    }

    @Test
    void buildEnvironmentNeverIncludesDefaultAgent() throws Exception {
        OpenCodeClient client = new OpenCodeClient(mock(Project.class));
        client.setCurrentAgentSlug("plan");

        JsonObject config = GSON.fromJson(
            invokeBuildEnvironment(client).get("OPENCODE_CONFIG_CONTENT"),
            JsonObject.class
        );

        // Even with a specific agent selected, OPENCODE_CONFIG_CONTENT should not
        // include default_agent — the plugin controls agent selection via session/create.
        assertFalse(config.has("default_agent"));
    }

    @Test
    void buildEnvironmentContainsPermissionDenyEntries() throws Exception {
        OpenCodeClient client = new OpenCodeClient(mock(Project.class));

        JsonObject config = GSON.fromJson(
            invokeBuildEnvironment(client).get("OPENCODE_CONFIG_CONTENT"),
            JsonObject.class
        );

        assertTrue(config.has("permission"));
        JsonObject permission = config.getAsJsonObject("permission");
        for (String tool : OpenCodeClient.nativeToolsToDeny()) {
            assertTrue(permission.has(tool), "Missing tool: " + tool);
            assertEquals("deny", permission.get(tool).getAsString());
        }
    }

    @Test
    void initializeAsksForChildSessionUpdatesAndKeepsTheStandardCapabilities() {
        OpenCodeClient client = new OpenCodeClient(mock(Project.class));

        JsonObject caps = GSON.toJsonTree(client.buildClientCapabilities()).getAsJsonObject();

        assertTrue(caps.getAsJsonObject("_meta").get("opencode/child-session-updates").getAsBoolean());
        assertTrue(caps.getAsJsonObject("fs").get("readTextFile").getAsBoolean());
        assertTrue(caps.get("terminal").getAsBoolean());
    }

    @Test
    void getAvailableAgentsIncludesProjectAgentsWithoutShadowingBuiltIns() throws Exception {
        Project project = mock(Project.class);
        when(project.getBasePath()).thenReturn(tempDir.toString());

        Files.createDirectories(tempDir.resolve(".opencode/agent"));
        Files.createDirectories(tempDir.resolve(".opencode/agents"));
        Files.writeString(
            tempDir.resolve(".opencode/agent/shared.md"),
            "---\nname: Shared Primary\ndescription: First\n---\n",
            StandardCharsets.UTF_8
        );
        Files.writeString(
            tempDir.resolve(".opencode/agents/shared.md"),
            "---\nname: Shared Secondary\ndescription: Second\n---\n",
            StandardCharsets.UTF_8
        );
        Files.writeString(
            tempDir.resolve(".opencode/agents/local.md"),
            "---\nname: Local Agent\ndescription: Local description\n---\n",
            StandardCharsets.UTF_8
        );
        Files.writeString(
            tempDir.resolve(".opencode/agents/build.md"),
            "---\nname: Shadow Build\n---\n",
            StandardCharsets.UTF_8
        );

        // Sandbox user.home so the global agents scan cannot pick up real user-level
        // agents from the machine running the test; a fake home also lets us cover the
        // global pickup end to end.
        Path fakeHome = tempDir.resolve("fake-home");
        Files.createDirectories(fakeHome.resolve(".opencode/agents"));
        Files.writeString(
            fakeHome.resolve(".opencode/agents/userlevel.md"),
            "---\nname: User Level\ndescription: From the global dir\n---\n",
            StandardCharsets.UTF_8
        );
        String realHome = System.getProperty("user.home");
        System.setProperty("user.home", fakeHome.toString());
        List<AbstractClient.AgentMode> agents;
        try {
            OpenCodeClient client = new OpenCodeClient(project);
            agents = client.getAvailableAgents();
        } finally {
            System.setProperty("user.home", realHome);
        }

        assertEquals(
            List.of("build", "plan", "general", "explore", "scout", "userlevel", "shared", "local"),
            agents.stream().map(AbstractClient.AgentMode::slug).toList()
        );
        assertEquals("Shared Primary", agents.get(6).name());
        assertEquals("User Level", agents.get(5).name());
        assertTrue(agents.stream().noneMatch(agent -> "Shadow Build".equals(agent.name())));
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> invokeBuildEnvironment(OpenCodeClient client) throws Exception {
        Method method = OpenCodeClient.class.getDeclaredMethod("buildEnvironment", int.class, String.class);
        method.setAccessible(true);
        return (Map<String, String>) method.invoke(client, 8123, tempDir.toString());
    }
}
