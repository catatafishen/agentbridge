package com.github.catatafishen.agentbridge.launch;

import org.jetbrains.annotations.NotNull;

/**
 * An environment on this machine: the agent binary is resolved here, and the agent reaches the
 * MCP server on loopback.
 */
abstract class LocalEnvironment implements LaunchEnvironment {

    @Override
    public final boolean runsAgentOnHost() {
        return true;
    }

    @Override
    public final @NotNull String mcpHost() {
        return LOOPBACK_HOST;
    }
}
