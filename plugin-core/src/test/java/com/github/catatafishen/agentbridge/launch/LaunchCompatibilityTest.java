package com.github.catatafishen.agentbridge.launch;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class LaunchCompatibilityTest {

    private static final LaunchEnvironment WRAPPER = new WrapperEnvironment(
        WrapperDefinition.create("VM", "launcher", List.of("{agentCommand}"), "10.0.2.2"));

    @Test
    void junieNeedsStdioMcpSoItCannotRunInAWrapper() {
        assertNotNull(LaunchCompatibility.blockingReason("junie", WRAPPER));
    }

    @Test
    void junieCanRunOnlyDirectlyOnThisMachine() {
        assertNull(LaunchCompatibility.blockingReason("junie", HostEnvironment.INSTANCE));
        // Bubblewrap hides the Java runtime and plugin jar the stdio bridge needs.
        assertNotNull(LaunchCompatibility.blockingReason("junie", BwrapEnvironment.INSTANCE));
    }

    @Test
    void onlyThisMachineSupportsTheStdioBridge() {
        assertEquals(true, HostEnvironment.INSTANCE.supportsStdioMcp());
        assertEquals(false, BwrapEnvironment.INSTANCE.supportsStdioMcp());
    }

    @Test
    void httpAgentsAreNotBlocked() {
        assertNull(LaunchCompatibility.blockingReason("claude-cli", WRAPPER));
        assertNull(LaunchCompatibility.blockingReason("codex", WRAPPER));
    }

    @Test
    void agentsThatWriteHomeDirectoryFilesWarnOnlyForWrappers() {
        assertEquals(1, LaunchCompatibility.warnings("copilot", WRAPPER).size());
        assertEquals(2, LaunchCompatibility.warnings("kiro", WRAPPER).size());
        assertEquals(List.of(), LaunchCompatibility.warnings("copilot", BwrapEnvironment.INSTANCE));
        assertEquals(List.of(), LaunchCompatibility.warnings("claude-cli", WRAPPER));
    }

    @Test
    void agentsThatFallBackToStdioWarnWhereverStdioIsUnavailable() {
        assertEquals(1, LaunchCompatibility.warnings("goose", BwrapEnvironment.INSTANCE).size());
        assertEquals(1, LaunchCompatibility.warnings("kiro", BwrapEnvironment.INSTANCE).size());
        assertEquals(List.of(), LaunchCompatibility.warnings("goose", HostEnvironment.INSTANCE));
    }

    @Test
    void wrappersReachMcpAtTheConfiguredHostAndNeverRunTheAgentHere() {
        assertEquals("10.0.2.2", WRAPPER.mcpHost());
        assertEquals(false, WRAPPER.runsAgentOnHost());
        assertEquals(false, WRAPPER.supportsStdioMcp());
    }

    @Test
    void anExecutableWithAPlaceholderIsCheckedOnlyAtLaunch() {
        WrapperEnvironment projectLauncher = new WrapperEnvironment(WrapperDefinition.create(
            "VM", "$PROJECT_DIR$/no-such-launcher", List.of("{agentCommand}"), "127.0.0.1"));
        assertNull(projectLauncher.unavailableReason());
    }

    @Test
    void mcpUrlPlaceholderUsesTheAgentsOwnEndpointPath() throws Exception {
        WrapperEnvironment wrapper = new WrapperEnvironment(WrapperDefinition.create(
            "VM", "launcher", List.of("--mcp={mcpUrl}", "{agentCommand}"), "10.0.2.2"));
        LaunchRequest nested = new LaunchRequest(List.of("opencode", "acp"), "opencode", null, List.of(),
            java.util.Map.of(), 8642, "/mcp/nested/abc");

        assertEquals("--mcp=http://10.0.2.2:8642/mcp/nested/abc", wrapper.preview(nested).get(1));
    }

    @Test
    void mcpUrlsBracketIpv6Literals() {
        assertEquals("http://127.0.0.1:8642/mcp", McpUrls.http("127.0.0.1", 8642, "/mcp"));
        assertEquals("http://[::1]:8642/mcp", McpUrls.http("::1", 8642, "/mcp"));
        assertEquals("http://[::1]:8642/mcp", McpUrls.http("[::1]", 8642, "/mcp"));
    }
}
