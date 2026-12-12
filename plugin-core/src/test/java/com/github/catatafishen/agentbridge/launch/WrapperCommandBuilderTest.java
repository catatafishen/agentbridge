package com.github.catatafishen.agentbridge.launch;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WrapperCommandBuilderTest {

    private static final String PROJECT = Path.of("/home/me/proj").toString();

    private static WrapperDefinition definition(String executable, String... args) {
        return WrapperDefinition.create("Test", executable, List.of(args), "127.0.0.1");
    }

    private static WrapperCommandBuilder.Context context(Map<String, String> env, String projectDir) {
        return new WrapperCommandBuilder.Context(
            List.of("claude", "--verbose", "--model", "opus"), env, projectDir, "claude-cli", 8642,
            "http://127.0.0.1:8642/mcp");
    }

    @Nested
    class Validate {

        @Test
        void aDefinitionWithAnAgentCommandSlotIsValid() {
            assertEquals(List.of(), WrapperCommandBuilder.validate(definition("docker", "run", "{agentCommand}")));
        }

        @Test
        void requiresASlotForTheAgentCommand() {
            List<String> problems = WrapperCommandBuilder.validate(definition("docker", "run", "image"));
            assertEquals(1, problems.size());
            assertTrue(problems.getFirst().contains("{agentCommand}"));
        }

        @Test
        void rejectsBothSlotsTogether() {
            List<String> problems = WrapperCommandBuilder.validate(
                definition("ssh", "{agentCommand}", "{agentShellCommand}"));
            assertTrue(problems.stream().anyMatch(p -> p.contains("exactly once")));
        }

        @Test
        void agentCommandMustBeOnItsOwnLineBecauseItExpandsToSeveralArguments() {
            List<String> problems = WrapperCommandBuilder.validate(definition("sh", "-c", "run {agentCommand}"));
            assertTrue(problems.stream().anyMatch(p -> p.contains("own line")));
        }

        @Test
        void agentShellCommandMayBeEmbeddedInAnArgument() {
            assertEquals(List.of(), WrapperCommandBuilder.validate(definition("sh", "-c", "set -e; {agentShellCommand}")));
        }

        @Test
        void reportsUnknownPlaceholdersOnce() {
            List<String> problems = WrapperCommandBuilder.validate(
                definition("{tool}", "{tool}", "{agentCommand}"));
            assertEquals(1, problems.size());
            assertTrue(problems.getFirst().startsWith("Unknown placeholder {tool}"));
        }

        @Test
        void requiresNameAndExecutable() {
            WrapperDefinition blank = WrapperDefinition.create(" ", " ", List.of("{agentCommand}"), "");
            List<String> problems = WrapperCommandBuilder.validate(blank);
            assertEquals(List.of("Name is empty.", "Executable is empty."), problems);
        }
    }

    @Nested
    class Build {

        @Test
        void splicesTheAgentCommandAsSeparateArgumentsAndExpandsTheRest() throws IOException {
            WrapperDefinition docker = definition("docker", "run", "-v", "$PROJECT_DIR$:$PROJECT_DIR$",
                "-e", "PORT={mcpPort}", "{agentCommand}");

            List<String> command = WrapperCommandBuilder.build(docker, context(Map.of(), PROJECT));

            assertEquals(List.of("docker", "run", "-v", PROJECT + ":" + PROJECT, "-e", "PORT=8642",
                "claude", "--verbose", "--model", "opus"), command);
        }

        @Test
        void expandsUrlAndAgentId() throws IOException {
            List<String> command = WrapperCommandBuilder.build(
                definition("launcher", "--url={mcpUrl}", "--agent={agentId}", "{agentCommand}"),
                context(Map.of(), PROJECT));

            assertEquals("--url=http://127.0.0.1:8642/mcp", command.get(1));
            assertEquals("--agent=claude-cli", command.get(2));
        }

        @Test
        void projectDirWithoutAProjectIsAnError() {
            WrapperDefinition definition = definition("launcher", "$PROJECT_DIR$", "{agentCommand}");
            IOException e = assertThrows(IOException.class,
                () -> WrapperCommandBuilder.build(definition, context(Map.of(), null)));
            assertTrue(e.getMessage().contains("no base directory"));
        }

        @Test
        void anInvalidDefinitionIsNotBuilt() {
            WrapperDefinition definition = definition("docker", "run");
            IOException e = assertThrows(IOException.class,
                () -> WrapperCommandBuilder.build(definition, context(Map.of(), PROJECT)));
            assertTrue(e.getMessage().startsWith("Launch environment 'Test' is not valid"));
        }

        @Test
        void textInsideTheShellCommandIsNotExpandedAgain() throws IOException {
            WrapperCommandBuilder.Context ctx = new WrapperCommandBuilder.Context(
                List.of("agent", "{mcpPort}"), Map.of(), null, "copilot", 1, "u");

            List<String> command = WrapperCommandBuilder.build(definition("ssh", "{agentShellCommand}"), ctx);

            assertEquals("exec agent {mcpPort}", command.get(1));
        }
    }

    @Nested
    class ShellCommand {

        @Test
        void exportsSortedVariablesChangesDirectoryAndExecsTheAgent() {
            String shell = WrapperCommandBuilder.shellCommand(
                context(Map.of("B", "two", "A", "one"), "/home/me/my proj"));

            assertEquals("export A=one; export B=two; cd '/home/me/my proj' && exec claude --verbose --model opus",
                shell);
        }

        @Test
        void quotesValuesThatAShellWouldInterpret() {
            String shell = WrapperCommandBuilder.shellCommand(new WrapperCommandBuilder.Context(
                List.of("agent", "it's", "$HOME"), Map.of("JSON", "{\"a\": 1}"), null, "x", 1, "u"));

            assertEquals("export JSON='{\"a\": 1}'; exec agent 'it'\"'\"'s' '$HOME'", shell);
        }
    }
}
