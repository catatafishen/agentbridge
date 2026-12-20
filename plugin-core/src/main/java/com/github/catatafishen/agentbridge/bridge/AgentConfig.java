package com.github.catatafishen.agentbridge.bridge;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.util.List;

/**
 * Profile-driven settings that {@code ClaudeClient} and {@code CodexClient} read when they start.
 */
public interface AgentConfig {

    /**
     * Startup instructions to send as part of the first prompt, or {@code null} for none.
     */
    @Nullable
    default String getSessionInstructions() {
        return null;
    }

    /**
     * Returns paths to bind <b>writably</b> into the bwrap sandbox when sandbox mode is enabled.
     * These paths give the sandboxed agent access to its auth tokens and cached credentials
     * without exposing the rest of the user's home directory.
     *
     * <p>Writable (not read-only) is required so that the agent can persist freshly acquired
     * auth tokens back to the host filesystem; otherwise the user would have to re-authenticate
     * every session. Implementations must therefore not assume RO semantics.</p>
     *
     * <p>Paths that do not exist are silently skipped by bwrap. Callers that need the binds
     * to be honored on first authentication should pre-create the directories on the host
     * (see {@link com.github.catatafishen.agentbridge.sandbox.BwrapSandbox#wrap}).</p>
     *
     * @return list of absolute paths; empty list means only the agent binary and runtime are accessible
     */
    @NotNull
    default List<Path> getSandboxConfigBinds() {
        return List.of();
    }

    /**
     * Returns the conventional auth/config paths that a sandboxed agent with the given
     * {@code agentId} needs writable access to inside the bwrap sandbox.
     *
     * <p>Paths are returned unconditionally — callers are responsible for pre-creating
     * them on the host before binding (see {@link com.github.catatafishen.agentbridge.sandbox.BwrapSandbox#wrap}). This is intentional:
     * filtering out non-existent paths prevents tokens from being persisted on first
     * authentication, because the CLI would write to the ephemeral tmpfs instead of the
     * host filesystem.</p>
     *
     * <p>{@code AcpClient} and {@link ProfileBasedAgentConfig} both use this, so the mapping stays in one place.</p>
     *
     * @param agentId the agent identifier (e.g., "copilot", "claude-cli")
     * @param homeDir the user home directory to resolve paths against
     * @return list of paths to bind writably; empty list if the agent has no conventional config dirs
     */
    @NotNull
    static List<Path> sandboxConfigBindsForAgentId(String agentId, Path homeDir) {
        return switch (agentId) {
            case "copilot" -> List.of(homeDir.resolve(".copilot"),
                homeDir.resolve(".config/github-copilot"));
            case "claude-cli" -> List.of(homeDir.resolve(".claude"));
            case "codex" -> List.of(homeDir.resolve(".codex"));
            case "kiro" -> List.of(homeDir.resolve(".kiro"));
            case "hermes" -> List.of(homeDir.resolve(".hermes"));
            case "opencode" -> List.of(homeDir.resolve(".config/opencode"));
            default -> List.of();
        };
    }
}
