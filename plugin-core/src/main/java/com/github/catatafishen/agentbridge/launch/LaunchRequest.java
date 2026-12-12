package com.github.catatafishen.agentbridge.launch;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Everything a {@link LaunchEnvironment} needs to wrap one agent launch.
 *
 * @param agentCommand  the agent's own command: binary followed by its arguments
 * @param agentId       stable agent id, e.g. {@code "claude-cli"} or {@code "copilot"}
 * @param projectDir    the project's base directory, or {@code null} for a project without one
 * @param configDirs    the agent's config and auth directories (bound writable by bubblewrap)
 * @param agentEnv      environment variables AgentBridge sets for the agent on top of the inherited
 *                      shell environment (e.g. {@code OPENCODE_CONFIG_CONTENT}); wrappers that cross a
 *                      shell boundary re-export these
 * @param mcpPort       this project's MCP server port, or {@code 0} if the server is not running
 * @param mcpPath       the agent's MCP endpoint path: {@code /mcp}, or a nested session's own path
 */
public record LaunchRequest(
    @NotNull List<String> agentCommand,
    @NotNull String agentId,
    @Nullable String projectDir,
    @NotNull List<Path> configDirs,
    @NotNull Map<String, String> agentEnv,
    int mcpPort,
    @NotNull String mcpPath
) {

    /** Default MCP endpoint path of a project's own chat session. */
    public static final String DEFAULT_MCP_PATH = "/mcp";

    public LaunchRequest {
        if (agentCommand.isEmpty()) {
            throw new IllegalArgumentException("agentCommand must contain at least the agent binary");
        }
        agentCommand = List.copyOf(agentCommand);
        configDirs = List.copyOf(configDirs);
        agentEnv = Map.copyOf(agentEnv);
    }

    /** A request for the project's own {@value #DEFAULT_MCP_PATH} endpoint. */
    public LaunchRequest(@NotNull List<String> agentCommand, @NotNull String agentId, @Nullable String projectDir,
                         @NotNull List<Path> configDirs, @NotNull Map<String, String> agentEnv, int mcpPort) {
        this(agentCommand, agentId, projectDir, configDirs, agentEnv, mcpPort, DEFAULT_MCP_PATH);
    }

    /** The agent binary: the first element of {@link #agentCommand()}. */
    @NotNull
    public String agentBinary() {
        return agentCommand.getFirst();
    }
}
