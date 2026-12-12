package com.github.catatafishen.agentbridge.launch;

import com.github.catatafishen.agentbridge.settings.BinaryDetector;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Runs the agent through a user-defined wrapper command (see {@link WrapperDefinition}). The agent
 * binary is resolved inside the wrapper, not on this machine, and the agent reaches MCP over HTTP at
 * {@link WrapperDefinition#effectiveMcpHost()}.
 *
 * @param definition the stored definition; copied in and out because {@link WrapperDefinition} is mutable
 */
public record WrapperEnvironment(@NotNull WrapperDefinition definition) implements LaunchEnvironment {

    public WrapperEnvironment {
        definition = definition.copy();
    }

    /** A copy of the definition, so callers cannot change this environment. */
    @Override
    public @NotNull WrapperDefinition definition() {
        return definition.copy();
    }

    @Override
    public @NotNull String id() {
        return definition.id;
    }

    @Override
    public @NotNull String displayName() {
        return definition.name;
    }

    @Override
    public boolean runsAgentOnHost() {
        return false;
    }

    @Override
    public boolean supportsStdioMcp() {
        return false;
    }

    @Override
    public @NotNull String mcpHost() {
        return definition.effectiveMcpHost();
    }

    /** Looks the executable up on PATH, so call it off the UI thread. */
    @Override
    public @Nullable String unavailableReason() {
        List<String> problems = WrapperCommandBuilder.validate(definition);
        if (!problems.isEmpty()) return problems.getFirst();
        String executable = definition.executable.trim();
        if (resolveExecutable(executable) == null) return "Executable not found: " + executable;
        return null;
    }

    @Override
    public @NotNull List<String> wrap(@NotNull LaunchRequest request) throws IOException {
        List<String> command = new ArrayList<>(WrapperCommandBuilder.build(definition, context(request)));
        String resolved = resolveExecutable(command.getFirst());
        if (resolved == null) {
            throw new IOException("Launch environment '" + definition.name + "': executable not found: "
                + command.getFirst() + ". Use an absolute path or install it on PATH.");
        }
        command.set(0, resolved);
        return command;
    }

    /** The wrapped command without resolving the executable on PATH, for the settings preview. */
    @NotNull
    public List<String> preview(@NotNull LaunchRequest request) throws IOException {
        return WrapperCommandBuilder.build(definition, context(request));
    }

    @NotNull
    private WrapperCommandBuilder.Context context(@NotNull LaunchRequest request) {
        return new WrapperCommandBuilder.Context(
            request.agentCommand(), request.agentEnv(), request.projectDir(), request.agentId(),
            request.mcpPort(), McpUrls.http(mcpHost(), request.mcpPort(), "/mcp"));
    }

    /**
     * Absolute path of {@code executable}: as given if it contains a path separator and exists,
     * otherwise looked up on the shell PATH (with {@code PATHEXT} on Windows, so {@code docker}
     * finds {@code docker.exe}).
     */
    @Nullable
    private static String resolveExecutable(@NotNull String executable) {
        if (executable.contains("/") || executable.contains("\\")) {
            return new File(executable).isFile() ? executable : null;
        }
        return BinaryDetector.findBinaryPath(executable);
    }
}
