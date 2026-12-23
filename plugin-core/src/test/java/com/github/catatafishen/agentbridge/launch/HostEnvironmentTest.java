package com.github.catatafishen.agentbridge.launch;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HostEnvironmentTest {

    @Test
    void runsTheAgentCommandUnchanged() {
        List<String> command = List.of("/usr/bin/copilot", "--acp");
        LaunchRequest request = new LaunchRequest(command, "copilot", "/p", List.of(), Map.of("K", "V"), 8642);

        assertEquals(command, HostEnvironment.INSTANCE.wrap(request));
    }

    @Test
    void isAlwaysAvailableAndKeepsEverythingOnThisMachine() {
        HostEnvironment host = HostEnvironment.INSTANCE;

        assertNull(host.unavailableReason());
        assertTrue(host.runsAgentOnHost());
        assertTrue(host.supportsStdioMcp());
        assertEquals(LaunchEnvironment.LOOPBACK_HOST, host.mcpHost());
        assertEquals(HostEnvironment.HOST_ID, host.id());
    }
}
