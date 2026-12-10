package com.github.catatafishen.agentbridge.client.acp;

import com.github.catatafishen.agentbridge.acp.protocol.InitializeResponse;
import com.intellij.openapi.project.Project;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class OpenCodeClientVersionGateTest {

    @ParameterizedTest
    @ValueSource(strings = {"1.19.0", "1.99.9-nightly.3", "0.9.1", "1"})
    void opencode1IsRefused(String version) {
        assertThrows(IOException.class, () -> OpenCodeClient.requireSupportedVersion(version));
    }

    @ParameterizedTest
    @ValueSource(strings = {"2.0.0", "2.5.1", "2.0.0-beta.12", "10.0.0", "2"})
    void opencode2AndLaterAreAccepted(String version) {
        assertDoesNotThrow(() -> OpenCodeClient.requireSupportedVersion(version));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.0.0-dev-202611120832", "0.0.0-beta-7.2", "0.0.0"})
    void devAndNightlyBuildsAreLetThrough(String version) {
        assertDoesNotThrow(() -> OpenCodeClient.requireSupportedVersion(version));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "v1.2.3", "unknown"})
    void anUnknownVersionIsLetThrough(String version) {
        assertDoesNotThrow(() -> OpenCodeClient.requireSupportedVersion(version));
    }

    @Test
    void aMissingVersionIsLetThrough() {
        assertDoesNotThrow(() -> OpenCodeClient.requireSupportedVersion(null));
    }

    @Test
    void theRefusalNamesTheVersionAndTheUpgradeCommand() {
        IOException e = assertThrows(IOException.class, () -> OpenCodeClient.requireSupportedVersion("1.19.0"));

        assertTrue(e.getMessage().contains("1.19.0"), e.getMessage());
        assertTrue(e.getMessage().contains("opencode upgrade --major"), e.getMessage());
        assertTrue(e.getMessage().contains("@opencode/cli"), e.getMessage());
    }

    @Test
    void opencode1ReportedByInitializeIsRefused() {
        OpenCodeClient client = new OpenCodeClient(mock(Project.class));

        assertThrows(IOException.class, () -> client.verifyAgent(initializeReply("1.19.0")));
    }

    @Test
    void opencode2ReportedByInitializeIsAccepted() {
        OpenCodeClient client = new OpenCodeClient(mock(Project.class));

        assertDoesNotThrow(() -> client.verifyAgent(initializeReply("2.5.1")));
    }

    @Test
    void anInitializeReplyWithoutAgentInfoIsAccepted() {
        OpenCodeClient client = new OpenCodeClient(mock(Project.class));

        assertDoesNotThrow(() -> client.verifyAgent(new InitializeResponse(1, null, null, null)));
    }

    private static InitializeResponse initializeReply(String version) {
        return new InitializeResponse(1, new InitializeResponse.AgentInfo("OpenCode", null, version), null, null);
    }
}
