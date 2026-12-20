package com.github.catatafishen.agentbridge.bridge;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("AgentConfig default methods")
class AgentConfigDefaultsTest {

    private final AgentConfig config = new AgentConfig() {
    };

    @Test
    @DisplayName("getSessionInstructions() returns null by default")
    void getSessionInstructions_returnsNull() {
        assertNull(config.getSessionInstructions());
    }

    @Test
    @DisplayName("getSandboxConfigBinds() returns an empty list by default")
    void getSandboxConfigBinds_returnsEmptyList() {
        assertTrue(config.getSandboxConfigBinds().isEmpty());
    }
}
