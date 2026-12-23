package com.github.catatafishen.agentbridge.launch;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The executable is always given as a path here, so these tests never depend on what is on the
 * PATH of the machine running them.
 */
class WrapperEnvironmentTest {

    @TempDir
    Path tempDir;

    private static WrapperEnvironment environment(String executable, String mcpHost, String... args) {
        return new WrapperEnvironment(WrapperDefinition.create("VM", executable, List.of(args), mcpHost));
    }

    private static LaunchRequest request(String mcpPath) {
        return new LaunchRequest(List.of("claude", "--verbose"), "claude-cli", "/work/proj", List.of(),
            Map.of(), 8642, mcpPath);
    }

    private String existingExecutable() throws IOException {
        return Files.createFile(tempDir.resolve("launcher")).toString();
    }

    private String missingExecutable() {
        return tempDir.resolve("missing").toString();
    }

    @Nested
    class Placement {

        @Test
        void theAgentRunsElsewhereAndReachesMcpOverHttpOnly() {
            WrapperEnvironment vm = environment("/x", "10.0.2.2", "{agentCommand}");

            assertFalse(vm.runsAgentOnHost());
            assertFalse(vm.supportsStdioMcp());
            assertEquals("10.0.2.2", vm.mcpHost());
        }

        @Test
        void idAndNameComeFromTheDefinition() {
            WrapperDefinition definition = WrapperDefinition.create("Cage", "/x", List.of("{agentCommand}"), "");
            WrapperEnvironment cage = new WrapperEnvironment(definition);

            assertEquals(definition.id, cage.id());
            assertEquals("Cage", cage.displayName());
            assertEquals(LaunchEnvironment.LOOPBACK_HOST, cage.mcpHost());
        }

        @Test
        void changingTheDefinitionAfterwardsDoesNotChangeTheEnvironment() {
            WrapperDefinition definition = WrapperDefinition.create("VM", "/x", List.of("{agentCommand}"), "a");
            WrapperEnvironment vm = new WrapperEnvironment(definition);

            definition.mcpHost = "b";
            vm.definition().mcpHost = "c";

            assertEquals("a", vm.mcpHost());
        }
    }

    @Nested
    class Availability {

        @Test
        void anInvalidDefinitionReportsItsFirstProblem() {
            assertEquals("Name is empty.",
                new WrapperEnvironment(WrapperDefinition.create("", "/x", List.of(), "")).unavailableReason());
        }

        @Test
        void aMissingExecutableIsReported() {
            String missing = missingExecutable();

            assertEquals("Executable not found: " + missing,
                environment(missing, "", "{agentCommand}").unavailableReason());
        }

        @Test
        void anExistingExecutableIsAvailable() throws IOException {
            assertNull(environment(existingExecutable(), "", "{agentCommand}").unavailableReason());
        }

        @Test
        void anExecutableWithAPlaceholderIsOnlyCheckedAtLaunch() {
            assertNull(environment("$PROJECT_DIR$/launcher", "", "{agentCommand}").unavailableReason());
        }
    }

    @Nested
    class Wrap {

        @Test
        void passesTheMcpUrlTheGuestUsesIncludingTheRequestsEndpointPath() throws IOException {
            String launcher = existingExecutable();
            WrapperEnvironment vm = environment(launcher, "10.0.2.2", "--mcp={mcpUrl}", "{agentCommand}");

            List<String> command = vm.wrap(request("/mcp/nested-1"));

            assertEquals(List.of(launcher, "--mcp=http://10.0.2.2:8642/mcp/nested-1", "claude", "--verbose"),
                command);
        }

        @Test
        void aMissingExecutableFailsTheLaunchInsteadOfRunningSomethingElse() {
            String missing = missingExecutable();
            WrapperEnvironment vm = environment(missing, "", "{agentCommand}");
            LaunchRequest request = request(LaunchRequest.DEFAULT_MCP_PATH);

            IOException e = assertThrows(IOException.class, () -> vm.wrap(request));

            assertTrue(e.getMessage().contains("executable not found: " + missing), e.getMessage());
        }

        @Test
        void thePreviewShowsTheCommandWithoutLookingTheExecutableUp() throws IOException {
            String missing = missingExecutable();
            WrapperEnvironment vm = environment(missing, "", "--port={mcpPort}", "{agentCommand}");

            assertEquals(List.of(missing, "--port=8642", "claude", "--verbose"),
                vm.preview(request(LaunchRequest.DEFAULT_MCP_PATH)));
        }
    }
}
