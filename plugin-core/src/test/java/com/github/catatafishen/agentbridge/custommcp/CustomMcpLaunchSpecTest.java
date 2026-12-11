package com.github.catatafishen.agentbridge.custommcp;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link CustomMcpLaunchSpec}. Paths are POSIX-style, so the tests that compare them
 * against expanded values are skipped on Windows.
 */
@DisabledOnOs(OS.WINDOWS)
class CustomMcpLaunchSpecTest {

    private static final String PROJECT = "/work/app";

    private static CustomMcpServerConfig stdio(String command, String... args) {
        CustomMcpServerConfig config = new CustomMcpServerConfig();
        config.setName("srv");
        config.setType(CustomMcpServerConfig.TYPE_STDIO);
        List<String> parts = new ArrayList<>();
        parts.add(command);
        parts.addAll(Arrays.asList(args));
        config.setCommandParts(parts);
        return config;
    }

    @Test
    @DisplayName("placeholder in args is replaced with the project dir")
    void expandsPlaceholderInArgs() throws IOException {
        CustomMcpServerConfig config = stdio("npx", "--output-dir", "$PROJECT_DIR$/out");

        CustomMcpLaunchSpec spec = CustomMcpLaunchSpec.resolve(config, PROJECT);

        assertEquals(List.of("--output-dir", "/work/app/out"), spec.args());
    }

    @Test
    @DisplayName("placeholder is replaced in the command and in env values, not in env names")
    void expandsPlaceholderInCommandAndEnvironment() throws IOException {
        CustomMcpServerConfig config = stdio("$PROJECT_DIR$/bin/server");
        config.setEnvironment(List.of(new CustomMcpServerConfig.McpEnvVar("$PROJECT_DIR$", "$PROJECT_DIR$/cache")));

        CustomMcpLaunchSpec spec = CustomMcpLaunchSpec.resolve(config, PROJECT);

        assertEquals("/work/app/bin/server", spec.command());
        assertEquals("/work/app/cache", spec.environment().get("$PROJECT_DIR$"));
    }

    @Test
    @DisplayName("every occurrence in one value is replaced")
    void expandsRepeatedPlaceholder() throws IOException {
        assertEquals("/work/app:/work/app/lib", CustomMcpLaunchSpec.expand("$PROJECT_DIR$:$PROJECT_DIR$/lib", PROJECT));
    }

    @Test
    @DisplayName("unknown $...$ tokens and plain values are left untouched")
    void leavesOtherTextAlone() throws IOException {
        assertEquals("$USER_HOME$/x", CustomMcpLaunchSpec.expand("$USER_HOME$/x", PROJECT));
        assertEquals("plain", CustomMcpLaunchSpec.expand("plain", null));
    }

    @Test
    @DisplayName("placeholder without a project base dir fails instead of launching with a literal token")
    void placeholderWithoutProjectDirFails() {
        CustomMcpServerConfig config = stdio("npx", "$PROJECT_DIR$/out");

        IOException e = assertThrows(IOException.class, () -> CustomMcpLaunchSpec.resolve(config, null));

        assertTrue(e.getMessage().startsWith("Error: "), e.getMessage());
    }

    @Test
    @DisplayName("working directory defaults to inheriting the IDE's")
    void defaultWorkingDirectoryIsInherited() throws IOException {
        assertNull(CustomMcpLaunchSpec.resolve(stdio("npx"), PROJECT).workingDirectory());
    }

    @Test
    @DisplayName("project-root option sets the working directory to the project dir")
    void projectRootWorkingDirectory() throws IOException {
        CustomMcpServerConfig config = stdio("npx");
        config.setProjectRootWorkingDirectory(true);

        assertEquals(Path.of(PROJECT), CustomMcpLaunchSpec.resolve(config, PROJECT).workingDirectory());
    }

    @Test
    @DisplayName("project-root option without a project base dir fails")
    void projectRootWithoutProjectDirFails() {
        CustomMcpServerConfig config = stdio("npx");
        config.setProjectRootWorkingDirectory(true);

        IOException e = assertThrows(IOException.class, () -> CustomMcpLaunchSpec.resolve(config, null));

        assertTrue(e.getMessage().startsWith("Error: "), e.getMessage());
    }

    @Test
    @DisplayName("resolving does not modify the stored config")
    void storedConfigKeepsPlaceholder() throws IOException {
        CustomMcpServerConfig config = stdio("npx", "$PROJECT_DIR$/out");

        CustomMcpLaunchSpec.resolve(config, PROJECT);

        assertEquals(List.of("$PROJECT_DIR$/out"), config.getEffectiveArgs());
    }

    @Test
    @DisplayName("describe shows the expanded command and the working directory")
    void describeShowsResolvedCommand() {
        CustomMcpServerConfig config = stdio("npx", "--output-dir", "$PROJECT_DIR$/out");
        config.setProjectRootWorkingDirectory(true);

        assertEquals("npx --output-dir /work/app/out  (in /work/app)", CustomMcpLaunchSpec.describe(config, PROJECT));
    }

    @Test
    @DisplayName("describe returns the error text instead of throwing")
    void describeReturnsErrorText() {
        String text = CustomMcpLaunchSpec.describe(stdio("npx", "$PROJECT_DIR$/out"), null);

        assertTrue(text.startsWith("Error: "), text);
    }
}
