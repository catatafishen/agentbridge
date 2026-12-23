package com.github.catatafishen.agentbridge.client.acp;

import com.github.catatafishen.agentbridge.client.nested.NestedSessionPolicy;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.openapi.project.Project;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/**
 * Every ACP agent reaches the in-IDE MCP server over a URL, and a nested session's agent
 * must reach it through the endpoint that carries the session's key. Otherwise, the server cannot tell its tool
 * calls from the chat's, and the nested session would not be held to the same rules whatever agent runs it.
 * The stdio proxy command is covered by {@code McpStdioLaunchTest}.
 */
class NestedSessionEndpointWiringTest {

    private static final int PORT = 8642;
    private static final String KEY = NestedSessionPolicy.newSessionKey();
    private static final String NESTED_PATH = NestedSessionPolicy.endpointPath(KEY);

    private static String urlOf(JsonObject params) {
        return params.getAsJsonArray("mcpServers").get(0).getAsJsonObject().get("url").getAsString();
    }

    @Test
    void hermesGivesItsNestedSessionTheNestedEndpoint() {
        JsonObject params = new JsonObject();

        HermesClient.addMcpServerConfig(PORT, NESTED_PATH, params);

        assertEquals("http://127.0.0.1:" + PORT + NESTED_PATH, urlOf(params));
    }

    @Test
    void vibeGivesItsNestedSessionTheNestedEndpoint() {
        JsonObject params = new JsonObject();

        VibeClient.addMcpServerConfig(PORT, NESTED_PATH, params);

        assertEquals("http://127.0.0.1:" + PORT + NESTED_PATH, urlOf(params));
    }

    private static String openCodeLaunchConfigUrl(Map<String, String> env) {
        return JsonParser.parseString(env.get("OPENCODE_CONFIG_CONTENT")).getAsJsonObject()
            .getAsJsonObject("mcp").getAsJsonObject("servers").getAsJsonObject("agentbridge")
            .get("url").getAsString();
    }

    @Test
    void openCodeDeclaresTheNestedEndpointInTheLaunchConfig() {
        Map<String, String> env = OpenCodeClient.buildInitConfig(PORT, () -> true, NESTED_PATH);

        assertEquals("http://127.0.0.1:" + PORT + NESTED_PATH, openCodeLaunchConfigUrl(env));
    }

    @Test
    void openCodeInAnotherLaunchEnvironmentGetsTheUrlItReachesTheHostAt() {
        String guestUrl = "http://10.0.2.2:" + PORT + NESTED_PATH;

        Map<String, String> env = OpenCodeClient.buildInitConfig(PORT, guestUrl, () -> true);

        assertEquals(guestUrl, openCodeLaunchConfigUrl(env));
    }

    @Test
    void openCodeDoesNotRegisterTheServerAgainPerSession() {
        JsonObject params = new JsonObject();

        new OpenCodeClient(mock(Project.class)).customizeNewSession("/project", PORT, params);

        assertEquals(0, params.getAsJsonArray("mcpServers").size());
    }

    @Test
    void theChatsOwnEndpointStaysTheDefaultOneForEveryAgent() {
        JsonObject hermes = new JsonObject();
        JsonObject vibe = new JsonObject();

        HermesClient.addMcpServerConfig(PORT, hermes);
        VibeClient.addMcpServerConfig(PORT, vibe);

        for (JsonObject params : List.of(hermes, vibe)) {
            assertEquals("http://127.0.0.1:" + PORT + "/mcp", urlOf(params));
        }
        assertEquals("http://127.0.0.1:" + PORT + "/mcp", openCodeLaunchConfigUrl(OpenCodeClient.buildInitConfig(PORT, () -> true)));
    }
}
