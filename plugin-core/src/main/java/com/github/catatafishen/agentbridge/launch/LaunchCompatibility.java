package com.github.catatafishen.agentbridge.launch;

import com.github.catatafishen.agentbridge.services.AgentProfileManager;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Which agents can run in which launch environments. Pure: the answers depend only on the agent id
 * and what the environment supports, so the settings page and the launch share them.
 */
public final class LaunchCompatibility {

    private LaunchCompatibility() {
    }

    /**
     * Why {@code agentId} cannot run in {@code environment} at all, or {@code null} if it can.
     */
    @Nullable
    public static String blockingReason(@NotNull String agentId, @NotNull LaunchEnvironment environment) {
        if (environment.supportsStdioMcp()) return null;
        if (AgentProfileManager.JUNIE_PROFILE_ID.equals(agentId)) {
            return "Junie connects to AgentBridge only over stdio, which needs this machine's Java runtime "
                + "and the plugin's files, unhidden. Run Junie directly on this machine.";
        }
        return null;
    }

    /**
     * Things the user must set up for {@code agentId} to work in {@code environment}. Empty when the
     * agent runs directly on this machine.
     */
    @NotNull
    public static List<String> warnings(@NotNull String agentId, @NotNull LaunchEnvironment environment) {
        List<String> warnings = new ArrayList<>();
        if (!environment.runsAgentOnHost()) {
            homeDirectoryWarning(agentId).ifPresent(warnings::add);
        }
        boolean httpOnlyWhenAdvertised = AgentProfileManager.KIRO_PROFILE_ID.equals(agentId)
            || AgentProfileManager.GOOSE_PROFILE_ID.equals(agentId);
        if (!environment.supportsStdioMcp() && httpOnlyWhenAdvertised) {
            warnings.add(displayName(agentId) + " can only connect from here if it supports MCP over HTTP; "
                + "older versions fail to start.");
        }
        return warnings;
    }

    /** Files AgentBridge writes to this machine's home directory before launching the agent. */
    @NotNull
    private static Optional<String> homeDirectoryWarning(@NotNull String agentId) {
        return switch (agentId) {
            case AgentProfileManager.COPILOT_PROFILE_ID -> Optional.of(
                "AgentBridge writes Copilot's agent definitions and MCP config to ~/.copilot on this machine. "
                    + "The environment must share that directory, or Copilot starts without them.");
            case AgentProfileManager.KIRO_PROFILE_ID -> Optional.of(
                "AgentBridge writes Kiro's agent definition to ~/.kiro/agents on this machine. "
                    + "The environment must share that directory, or Kiro starts without it.");
            default -> Optional.empty();
        };
    }

    @NotNull
    private static String displayName(@NotNull String agentId) {
        return AgentProfileManager.KIRO_PROFILE_ID.equals(agentId) ? "Kiro" : "Goose";
    }
}
