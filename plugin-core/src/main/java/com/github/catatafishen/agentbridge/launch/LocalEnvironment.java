package com.github.catatafishen.agentbridge.launch;

import org.jetbrains.annotations.NotNull;

/**
 * An environment on this machine: the agent binary is resolved here, it can start the stdio MCP
 * bridge, and it reaches the MCP server on loopback.
 */
abstract class LocalEnvironment implements LaunchEnvironment {

    @Override
    public final boolean runsAgentOnHost() {
        return true;
    }

    @Override
    public final boolean supportsStdioMcp() {
        return true;
    }

    @Override
    public final @NotNull String mcpHost() {
        return LOOPBACK_HOST;
    }
}
