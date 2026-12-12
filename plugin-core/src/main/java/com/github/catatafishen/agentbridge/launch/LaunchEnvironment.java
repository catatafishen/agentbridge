package com.github.catatafishen.agentbridge.launch;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.List;

/**
 * Where an agent process runs: directly on this machine, in the bubblewrap sandbox, or through a
 * user-defined wrapper command (a VM, a container, an ssh host). AgentBridge's MCP server, approvals
 * and IDE tools always stay on the host; only the agent CLI and its own built-in tools move.
 *
 * <p>Every agent launch path ({@code AcpClient}, {@code ClaudeClient}, {@code CodexClient}) asks the
 * environment selected for the agent to {@link #wrap} its command, and asks it which address the
 * agent must use to reach the MCP server. The settings preview calls the same {@link #wrap}, so what
 * the user sees is what runs.</p>
 */
public interface LaunchEnvironment {

    /** Loopback address the in-IDE MCP server binds to. */
    String LOOPBACK_HOST = "127.0.0.1";

    /** Stable id stored in settings. */
    @NotNull
    String id();

    /** Name shown in the "Run in" selector. */
    @NotNull
    String displayName();

    /**
     * Whether the agent binary is on this machine. When true, the binary is resolved and validated on
     * the host before launch; when false, the binary name or configured path is passed through as-is
     * and resolved inside the environment.
     */
    boolean runsAgentOnHost();

    /**
     * Whether the agent can start the stdio MCP bridge ({@code java -jar mcp-server.jar}). That bridge
     * uses the IDE's Java runtime and the plugin's jar by host path, so it only works where those
     * paths exist.
     */
    boolean supportsStdioMcp();

    /** Host name or address the agent uses to reach this project's MCP server. */
    @NotNull
    String mcpHost();

    /**
     * Why this environment cannot be used right now (for example "bwrap is not installed"), or
     * {@code null} if it can.
     */
    @Nullable
    String unavailableReason();

    /**
     * Returns the command that actually starts the agent in this environment. Pure apart from
     * filesystem lookups; never starts a process.
     *
     * @throws IOException if the command cannot be built, with a message the user can act on
     */
    @NotNull
    List<String> wrap(@NotNull LaunchRequest request) throws IOException;
}
