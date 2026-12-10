package com.github.catatafishen.agentbridge.client.acp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Unit tests for {@link OpenCodeClient#resolveWindowsOpenCodePath(String)}.
 */
class OpenCodeWindowsBinaryDetectionTest {

    private static final Path BIN_DIR = Path.of("node_modules", "@opencode", "cli", "bin");

    @TempDir
    Path tempDir;

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void returnsNullOnNonWindows() throws IOException {
        Path exe = Files.createDirectories(tempDir.resolve(BIN_DIR)).resolve("opencode.exe");
        Files.createFile(exe);

        assertNull(OpenCodeClient.resolveWindowsOpenCodePath(tempDir.toString()));
    }

    @Test
    void returnsNullForNullBasePath() {
        assertNull(OpenCodeClient.resolveWindowsOpenCodePath(null));
    }

    @Test
    void returnsNullForEmptyBasePath() {
        assertNull(OpenCodeClient.resolveWindowsOpenCodePath(""));
    }

    @Test
    void returnsNullWhenExeIsMissing() throws IOException {
        Files.createDirectories(tempDir.resolve(BIN_DIR));

        assertNull(OpenCodeClient.resolveWindowsOpenCodePath(tempDir.toString()));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void findsTheBinaryOfAProjectLocalOpenCode2Install() throws IOException {
        Path exe = Files.createDirectories(tempDir.resolve(BIN_DIR)).resolve("opencode.exe");
        Files.createFile(exe);

        assertEquals(exe.toString(), OpenCodeClient.resolveWindowsOpenCodePath(tempDir.toString()));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void ignoresTheOpenCode1PackageLayout() throws IOException {
        Path oldBin = Files.createDirectories(tempDir.resolve(
            Path.of("node_modules", "opencode-ai", "node_modules", "opencode-windows-x64", "bin")));
        Files.createFile(oldBin.resolve("opencode.exe"));

        assertNull(OpenCodeClient.resolveWindowsOpenCodePath(tempDir.toString()));
    }
}
