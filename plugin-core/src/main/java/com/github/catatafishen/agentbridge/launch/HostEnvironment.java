package com.github.catatafishen.agentbridge.launch;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/** Runs the agent directly on this machine. The default for every agent. */
public final class HostEnvironment implements LaunchEnvironment {

    public static final String ID = "host";
    public static final HostEnvironment INSTANCE = new HostEnvironment();

    private HostEnvironment() {
    }

    @Override
    public @NotNull String id() {
        return ID;
    }

    @Override
    public @NotNull String displayName() {
        return "This machine";
    }

    @Override
    public boolean runsAgentOnHost() {
        return true;
    }

    @Override
    public boolean supportsStdioMcp() {
        return true;
    }

    @Override
    public @NotNull String mcpHost() {
        return LOOPBACK_HOST;
    }

    @Override
    public @Nullable String unavailableReason() {
        return null;
    }

    @Override
    public @NotNull List<String> wrap(@NotNull LaunchRequest request) {
        return request.agentCommand();
    }
}
