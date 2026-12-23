package com.github.catatafishen.agentbridge.launch;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LaunchRequestTest {

    @Test
    void anEmptyAgentCommandIsRejected() {
        List<String> noCommand = List.of();
        List<Path> noDirs = List.of();
        Map<String, String> noEnv = Map.of();
        assertThrows(IllegalArgumentException.class,
            () -> new LaunchRequest(noCommand, "copilot", null, noDirs, noEnv, 0));
    }

    @Test
    void theShortConstructorTargetsTheChatsOwnEndpoint() {
        LaunchRequest request = new LaunchRequest(List.of("copilot"), "copilot", null, List.of(), Map.of(), 8642);

        assertEquals(LaunchRequest.DEFAULT_MCP_PATH, request.mcpPath());
        assertEquals("/mcp", request.mcpPath());
    }

    @Test
    void theAgentBinaryIsTheFirstElementOfTheCommand() {
        LaunchRequest request = new LaunchRequest(
            List.of("/usr/bin/claude", "--verbose"), "claude-cli", "/p", List.of(), Map.of(), 1);

        assertEquals("/usr/bin/claude", request.agentBinary());
    }

    @Test
    void laterChangesToTheCallersCollectionsDoNotLeakIn() {
        List<String> command = new ArrayList<>(List.of("agent"));
        Path configDir = Path.of("/home/me/.agent");
        List<Path> dirs = new ArrayList<>(List.of(configDir));
        Map<String, String> env = new HashMap<>(Map.of("A", "1"));

        LaunchRequest request = new LaunchRequest(command, "agent", null, dirs, env, 1, "/mcp/x");
        command.add("--extra");
        dirs.clear();
        env.put("B", "2");

        assertEquals(List.of("agent"), request.agentCommand());
        assertEquals(List.of(configDir), request.configDirs());
        assertEquals(Map.of("A", "1"), request.agentEnv());
        assertEquals("/mcp/x", request.mcpPath());
    }
}
