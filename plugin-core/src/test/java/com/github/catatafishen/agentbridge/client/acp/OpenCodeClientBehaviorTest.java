package com.github.catatafishen.agentbridge.client.acp;

import com.github.catatafishen.agentbridge.client.AbstractClient;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.intellij.openapi.project.Project;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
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

        List<String> denied = new ArrayList<>();
        for (JsonElement rule : config.getAsJsonArray("permissions")) {
            JsonObject r = rule.getAsJsonObject();
            assertEquals("deny", r.get("effect").getAsString());
            denied.add(r.get("action").getAsString());
        }
        assertEquals(OpenCodeClient.actionsToDeny(), denied);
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
    void withoutASessionOnlyTheBuiltInModesAreListed() throws Exception {
        Project project = mock(Project.class);
        when(project.getBasePath()).thenReturn(tempDir.toString());
        Files.createDirectories(tempDir.resolve(".opencode/agents"));
        Files.writeString(tempDir.resolve(".opencode/agents/local.md"), "---\nname: Local Agent\n---\n");

        List<AbstractClient.AgentMode> agents = new OpenCodeClient(project).getAvailableAgents();

        assertEquals(List.of("build", "plan"), agents.stream().map(AbstractClient.AgentMode::slug).toList());
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> invokeBuildEnvironment(OpenCodeClient client) throws Exception {
        Method method = OpenCodeClient.class.getDeclaredMethod("buildEnvironment", int.class, String.class);
        method.setAccessible(true);
        // No MCP port: with one, the config reads the Code Mode setting, which needs the IDE application.
        return (Map<String, String>) method.invoke(client, 0, tempDir.toString());
    }
}
