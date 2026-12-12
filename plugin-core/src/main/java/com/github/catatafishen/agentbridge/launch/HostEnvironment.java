package com.github.catatafishen.agentbridge.launch;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/** Runs the agent directly on this machine. The default for every agent. */
public final class HostEnvironment extends LocalEnvironment {

    public static final String HOST_ID = "host";
    public static final HostEnvironment INSTANCE = new HostEnvironment();

    private HostEnvironment() {
    }

    @Override
    public @NotNull String id() {
        return HOST_ID;
    }

    @Override
    public @NotNull String displayName() {
        return "This machine";
    }

    @Override
    public boolean supportsStdioMcp() {
        return true;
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
